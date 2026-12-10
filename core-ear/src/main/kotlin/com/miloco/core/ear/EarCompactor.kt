package com.miloco.core.ear

import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.storage.AmbientAudioRingBuffer
import com.miloco.core.storage.MilocoStore
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Handles the two background memory-distillation jobs for the ambient audio agent:
 *
 * 1. **Ambient Audio -> L1 Working Note**: distills silent room audio batches from [AmbientAudioRingBuffer]
 *    into faithful, concise Chinese working notes (preserving rejections vs final decisions across any topic).
 * 2. **L1 Working -> L2 Rolling Compacts (strictly 1–2 active slots)**: compacts older working entries into
 *    topic-level state-evolution summaries; when a 3rd compact arrives, merges Compact-1 + Compact-2 into a
 *    new Compact-1 so active context stays lean (~2K–4K tokens) even after hours of chatter.
 *
 * Background runs always set `isBackgroundPreemptible = true` and `persistentPrefixEndMessageIndex = -1`,
 * letting live audio wakes abort them atomically in <500ms without ever touching `seq_id=1`.
 */
class EarCompactor(
    private val memoryStore: EarMemoryStore,
    private val audioBackendProvider: () -> InferenceBackend?,
    private val textBackendProvider: () -> InferenceBackend? = audioBackendProvider,
    private val roomNameResolver: suspend (String) -> String = { it },
    private val isLiveTurnActive: () -> Boolean = { false },
    private val config: Config = Config(),
) {
    data class Config(
        /** Soft token budget on L1 working entries before background auto-compact fires. */
        val autoCompactWorkingTokens: Int = 1_400,
        /** Soft entry count threshold on L1 working entries before background auto-compact fires. */
        val autoCompactWorkingEntries: Int = 10,
        /** Number of most-recent L1 entries kept hot after auto-compaction. */
        val keepTailWorkingEntries: Int = 3,
    )

    @Serializable
    internal data class AmbientDigestPayload(
        val discard: Boolean = false,
        val summary: String = "",
    )

    data class DigestFlushOutcome(
        val batchesEvaluated: Int = 0,
        val entriesAdded: List<EarWorkingEntry> = emptyList(),
        val discardedBatches: Int = 0,
        val preemptedOrSkipped: Int = 0,
    )

    data class CompactOutcome(
        val compactedEntryCount: Int,
        val remainingEntryCount: Int,
        val mergedPriorCompacts: Boolean,
        val activeCompacts: List<EarCompactBlock>,
        val usedFallback: Boolean = false,
    )

    private val digestMutex = Mutex()
    private val transcriptMutex = Mutex()
    private val compactMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Idle, atomically preemptible background voice transcription for spoken L1 `USER_TURN` entries.
     *
     * Runs only after the conversation has been quiet for [quietDelayMs], uses
     * `isBackgroundPreemptible = true` and `persistentPrefixEndMessageIndex = -1` (so C++ `ScopedLiveWaiter`
     * aborts it immediately if the user speaks, and `seq_id=1` is never touched), and backfills `entry.text`
     * while leaving `audioRefId` intact during the active L1 window so hot multi-turn audio KV never busts.
     */
    suspend fun backfillPendingVoiceTranscripts(
        nowMs: Long = System.currentTimeMillis(),
        quietDelayMs: Long = 8_000L,
        preemptible: Boolean = true,
        onTranscribed: (suspend (EarWorkingEntry) -> Unit)? = null,
    ): Int = transcriptMutex.withLock {
        if (preemptible && isLiveTurnActive()) return@withLock 0
        val backend = audioBackendProvider()?.takeIf { it.supportsAudio } ?: return@withLock 0
        val pending = memoryStore.listWorkingEntries().filter { e ->
            e.kind == EarWorkingKind.USER_TURN &&
                e.needsTranscriptBackfill &&
                (nowMs - e.timestampMs) >= quietDelayMs
        }
        if (pending.isEmpty()) return@withLock 0

        var backfilled = 0
        for (entry in pending) {
            if (preemptible && isLiveTurnActive()) break
            val genBefore = memoryStore.currentAudioGeneration()
            val pcm = memoryStore.readTurnAudioPcm(entry.audioRefId, nowMs)
            if (pcm == null || pcm.size < 320) {
                memoryStore.clearTranscriptBackfillFlag(entry.id)
                continue
            }
            val att = ChatAudioAttachment(
                format = "pcm16k",
                base64Data = Base64.getEncoder().encodeToString(pcm),
                durationMs = entry.audioDurationMs.takeIf { it > 0L }
                    ?: ((pcm.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L),
                localOnly = true,
            )
            val req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(ChatRole.SYSTEM, VOICE_TRANSCRIBE_SYSTEM_PROMPT),
                    ChatMessage(
                        role = ChatRole.USER,
                        content = "请逐字转写上方语音。",
                        audio = att,
                        orderedAudios = listOf(att),
                    ),
                ),
                tools = emptyList(),
                reasoningEffort = "low",
                maxTokens = 96,
                profile = InferenceCallProfile.DREAMING_BATCH,
                egressPolicy = EgressPolicy(zeroEgress = true),
                persistentPrefixEndMessageIndex = -1,
                isBackgroundPreemptible = preemptible,
            )
            val raw = try {
                backend.complete(req).content
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Preempted by live speech or transient error — keep flag true so next idle cycle retries.
                break
            }
            if (genBefore != memoryStore.currentAudioGeneration()) break
            val clean = sanitizeTranscript(raw)
            if (clean.isBlank()) {
                if (preemptible && isLiveTurnActive()) break
                continue
            }
            val updated = memoryStore.updateWorkingEntryTranscript(entry.id, clean, nowMs) ?: continue
            backfilled += 1
            runCatching { onTranscribed?.invoke(updated) }
        }
        backfilled
    }

    private fun sanitizeTranscript(raw: String): String = raw
        .trim()
        .removePrefix("「").removeSuffix("」")
        .removePrefix("“").removeSuffix("”")
        .removePrefix("\"").removeSuffix("\"")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .take(240)

    suspend fun flushReadyAmbientDigests(
        nowMs: Long = System.currentTimeMillis(),
        roomIdFilter: String? = null,
        silenceTriggerMs: Long = 20_000L,
        activeDurationTriggerMs: Long = 45_000L,
        forceFlush: Boolean = false,
        preemptible: Boolean = true,
    ): DigestFlushOutcome = digestMutex.withLock {
        val backend = audioBackendProvider()?.takeIf { it.supportsAudio }
            ?: return@withLock DigestFlushOutcome(preemptedOrSkipped = 1)
        val batches = memoryStore.ringBuffer.peekReadyDigestBatches(
            nowMs = nowMs,
            roomIdFilter = roomIdFilter,
            silenceTriggerMs = silenceTriggerMs,
            activeDurationTriggerMs = activeDurationTriggerMs,
            forceFlush = forceFlush,
            dayKeyOf = { ts -> memoryStore.dayKey(ts) },
        )
        if (batches.isEmpty()) return@withLock DigestFlushOutcome()

        val added = ArrayList<EarWorkingEntry>()
        var discarded = 0
        var skipped = 0

        for (batch in batches) {
            if (batch.generation != memoryStore.currentAudioGeneration()) {
                skipped += 1
                continue
            }
            if (preemptible && isLiveTurnActive()) {
                skipped += 1
                continue
            }
            val roomLabel = roomNameResolver(batch.roomId)
            val timeRange = "${memoryStore.timeLabel(batch.startedAtMs)}-${memoryStore.timeLabel(batch.throughCapturedAtMs)}"
            val orderedAudios = batch.chunks.map { chunk ->
                ChatAudioAttachment(
                    format = "pcm16k",
                    base64Data = Base64.getEncoder().encodeToString(chunk.pcm16LeBytes),
                    durationMs = chunk.durationMs,
                    localOnly = true,
                )
            }
            val userText = "【$roomLabel 房间背景对话（$timeRange，共 ${orderedAudios.size} 段按时间顺序）】\n" +
                "请忠实听清全部人声，按 JSON 格式输出客观纪要。"
            val req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(ChatRole.SYSTEM, AMBIENT_DISTILL_SYSTEM_PROMPT),
                    ChatMessage(
                        role = ChatRole.USER,
                        content = userText,
                        audio = orderedAudios.lastOrNull(),
                        orderedAudios = orderedAudios,
                    ),
                ),
                tools = emptyList(),
                reasoningEffort = "low",
                maxTokens = 280,
                profile = InferenceCallProfile.DREAMING_BATCH,
                egressPolicy = EgressPolicy(zeroEgress = true),
                persistentPrefixEndMessageIndex = -1,
                isBackgroundPreemptible = preemptible,
            )
            val raw = try {
                backend.complete(req).content
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                skipped += 1
                continue
            }
            if (batch.generation != memoryStore.currentAudioGeneration()) {
                skipped += 1
                continue
            }
            val parsed = parseAmbientDigest(raw)
            if (parsed == null) {
                skipped += 1
                continue
            }
            if (parsed.discard || parsed.summary.isBlank()) {
                memoryStore.ringBuffer.markDigested(batch.roomId, batch.throughCapturedAtMs, batch.generation)
                discarded += 1
                continue
            }
            val clean = parsed.summary.trim().take(320)
            val entry = EarWorkingEntry(
                id = "wk_amb_${batch.throughCapturedAtMs}_${MilocoStore.sha256Hex(clean).take(6)}",
                timestampMs = batch.throughCapturedAtMs,
                dayKey = memoryStore.dayKey(batch.throughCapturedAtMs),
                roomId = batch.roomId,
                kind = EarWorkingKind.AMBIENT_NOTE,
                text = "[$roomLabel $timeRange 旁听] $clean",
            )
            memoryStore.appendWorkingEntry(entry)
            memoryStore.ringBuffer.markDigested(batch.roomId, batch.throughCapturedAtMs, batch.generation)
            added.add(entry)
        }

        DigestFlushOutcome(
            batchesEvaluated = batches.size,
            entriesAdded = added,
            discardedBatches = discarded,
            preemptedOrSkipped = skipped,
        )
    }

    /**
     * Checks L1 working memory budget and compacts the older prefix into L2 when over budget.
     * Intended to run on a background idle coroutine with [preemptible] = true.
     */
    suspend fun compactIfOverBudget(
        nowMs: Long = System.currentTimeMillis(),
        preemptible: Boolean = true,
    ): CompactOutcome? {
        val working = memoryStore.listWorkingEntries()
        val totalTokens = working.sumOf { it.estimatedTokens }
        if (working.size < config.autoCompactWorkingEntries && totalTokens < config.autoCompactWorkingTokens) {
            return null
        }
        val keepTail = config.keepTailWorkingEntries.coerceAtMost((working.size - 1).coerceAtLeast(0))
        return compactWorkingNow(
            keepTailEntries = keepTail,
            nowMs = nowMs,
            preemptible = preemptible,
        )
    }

    /**
     * Compacts the oldest prefix of L1 working memory (leaving [keepTailEntries] most recent entries hot)
     * into L2. Keeps strictly at most 2 active compacts by merging prior `Compact-1` + `Compact-2` when full.
     */
    suspend fun compactWorkingNow(
        keepTailEntries: Int = 2,
        nowMs: Long = System.currentTimeMillis(),
        preemptible: Boolean = false,
    ): CompactOutcome? = compactMutex.withLock {
        if (preemptible && isLiveTurnActive()) return@withLock null
        val working = memoryStore.listWorkingEntries()
        val targetTail = keepTailEntries.coerceIn(0, working.size)
        val prefixCount = working.size - targetTail
        if (prefixCount <= 0) return@withLock null

        val prefix = working.take(prefixCount)
        val activeBefore = memoryStore.listActiveCompacts()
        val hasUntranscribedAudio = prefix.any {
            it.needsTranscriptBackfill && it.audioRefId != null && memoryStore.readTurnAudioPcm(it.audioRefId, nowMs) != null
        }
        val textBackend = textBackendProvider()
        val compactBackend = if (hasUntranscribedAudio) {
            audioBackendProvider()?.takeIf { it.supportsAudio } ?: textBackend
        } else {
            textBackend
        }

        val (summaryText, fallbackNew) = summarizeEntries(prefix, compactBackend, preemptible, nowMs)
        if (summaryText.isBlank()) return@withLock null

        val startMs = prefix.first().timestampMs
        val endMs = prefix.last().timestampMs
        val dayKey = memoryStore.dayKey(endMs)
        val rooms = prefix.map { it.roomId }.distinct()
        val newBlock = EarCompactBlock(
            compactId = "cmp_${dayKey.replace("-", "")}_${nowMs}_${MilocoStore.sha256Hex(summaryText).take(6)}",
            dayKey = dayKey,
            startedAtMs = startMs,
            endedAtMs = endMs,
            roomIds = rooms,
            sourceEntryCount = prefix.size,
            summaryText = summaryText,
            createdAtMs = nowMs,
        )

        var mergedEarlier: EarCompactBlock? = null
        var fallbackMerge = false
        if (activeBefore.size >= EarMemoryStore.MAX_ACTIVE_COMPACTS) {
            val (mergedText, usedFallback) = mergeCompacts(activeBefore, textBackend, preemptible)
            fallbackMerge = usedFallback
            if (mergedText.isNotBlank()) {
                val mergedStart = activeBefore.minOf { it.startedAtMs }
                val mergedEnd = activeBefore.maxOf { it.endedAtMs }
                mergedEarlier = EarCompactBlock(
                    compactId = "cmp_merged_${memoryStore.dayKey(mergedEnd).replace("-", "")}_${nowMs}_${MilocoStore.sha256Hex(mergedText).take(6)}",
                    dayKey = memoryStore.dayKey(mergedEnd),
                    startedAtMs = mergedStart,
                    endedAtMs = mergedEnd,
                    roomIds = activeBefore.flatMap { it.roomIds }.distinct(),
                    sourceEntryCount = activeBefore.sumOf { it.sourceEntryCount },
                    summaryText = mergedText,
                    createdAtMs = nowMs,
                )
            }
        }

        val retiredIds = prefix.mapTo(LinkedHashSet()) { it.id }
        val updatedActive = memoryStore.commitCompact(
            retiredEntryIds = retiredIds,
            newRecentCompact = newBlock,
            mergedEarlierCompact = mergedEarlier,
        )
        CompactOutcome(
            compactedEntryCount = prefix.size,
            remainingEntryCount = (working.size - prefix.size).coerceAtLeast(0),
            mergedPriorCompacts = mergedEarlier != null,
            activeCompacts = updatedActive,
            usedFallback = fallbackNew || fallbackMerge,
        )
    }

    private suspend fun summarizeEntries(
        entries: List<EarWorkingEntry>,
        backend: InferenceBackend?,
        preemptible: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<String, Boolean> {
        val orderedAudios = ArrayList<ChatAudioAttachment>()
        val allowAudio = backend?.supportsAudio == true
        val timeline = buildString {
            entries.forEachIndexed { idx, e ->
                if (idx > 0) append('\n')
                val time = memoryStore.dateTimeLabel(e.timestampMs)
                val tag = when (e.kind) {
                    EarWorkingKind.USER_TURN -> "住户"
                    EarWorkingKind.ASSISTANT_REPLY -> "管家"
                    EarWorkingKind.AMBIENT_NOTE -> "房间"
                }
                val pcm = if (allowAudio && e.kind == EarWorkingKind.USER_TURN && e.needsTranscriptBackfill && orderedAudios.size < 8) {
                    memoryStore.readTurnAudioPcm(e.audioRefId, nowMs)
                } else {
                    null
                }
                val contentText = if (pcm != null) {
                    orderedAudios.add(
                        ChatAudioAttachment(
                            format = "pcm16k",
                            base64Data = Base64.getEncoder().encodeToString(pcm),
                            durationMs = e.audioDurationMs.takeIf { it > 0L }
                                ?: ((pcm.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L),
                            localOnly = true,
                        ),
                    )
                    "（住户原声见上方第 ${orderedAudios.size} 段音频）"
                } else {
                    e.text
                }
                append("- [$time][${roomNameResolver(e.roomId)}][$tag] $contentText")
            }
        }
        if (backend != null) {
            val userMsg = ChatMessage(
                role = ChatRole.USER,
                content = "以下为房间近期记录，请按主题整理状态演进摘要：\n$timeline",
                audio = orderedAudios.lastOrNull(),
                orderedAudios = orderedAudios,
            )
            val req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(ChatRole.SYSTEM, COMPACT_ENTRIES_SYSTEM_PROMPT),
                    userMsg,
                ),
                tools = emptyList(),
                reasoningEffort = "low",
                maxTokens = 420,
                profile = InferenceCallProfile.DREAMING_BATCH,
                egressPolicy = EgressPolicy(zeroEgress = backend.isLocalOnDevice),
                persistentPrefixEndMessageIndex = -1,
                isBackgroundPreemptible = preemptible,
            )
            val generated = try {
                backend.complete(req).content.trim()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ""
            }
            if (generated.isNotBlank()) {
                return generated.take(900) to false
            }
        }
        // Deterministic lossless fallback when no backend is configured or background was preempted.
        if (preemptible) return "" to true
        val fallback = entries.takeLast(8).joinToString("；") { it.text.take(80) }.take(700)
        return fallback to true
    }

    private suspend fun mergeCompacts(
        compacts: List<EarCompactBlock>,
        backend: InferenceBackend?,
        preemptible: Boolean,
    ): Pair<String, Boolean> {
        val input = compacts.mapIndexed { idx, block ->
            val range = "${block.dayKey} ${memoryStore.timeLabel(block.startedAtMs)}-${memoryStore.timeLabel(block.endedAtMs)}"
            "【片段${idx + 1} ($range)】\n${block.summaryText}"
        }.joinToString("\n\n")
        if (backend != null) {
            val req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(ChatRole.SYSTEM, COMPACT_MERGE_SYSTEM_PROMPT),
                    ChatMessage(ChatRole.USER, "请把以下两段早期摘要合并为一份精炼的状态演进摘要：\n$input"),
                ),
                tools = emptyList(),
                reasoningEffort = "low",
                maxTokens = 480,
                profile = InferenceCallProfile.DREAMING_BATCH,
                egressPolicy = EgressPolicy(zeroEgress = backend.isLocalOnDevice),
                persistentPrefixEndMessageIndex = -1,
                isBackgroundPreemptible = preemptible,
            )
            val generated = try {
                backend.complete(req).content.trim()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ""
            }
            if (generated.isNotBlank()) {
                return generated.take(1_000) to false
            }
        }
        val fallback = compacts.joinToString("\n") { it.summaryText.take(420) }.take(900)
        return fallback to true
    }

    internal fun parseAmbientDigest(raw: String): AmbientDigestPayload? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) {
            val slice = trimmed.substring(start, end + 1)
            runCatching {
                val obj = json.parseToJsonElement(slice) as? JsonObject ?: return@runCatching null
                val discard = obj["discard"]?.jsonPrimitive?.booleanOrNull ?: false
                val summary = obj["summary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                return AmbientDigestPayload(discard = discard, summary = summary)
            }
        }
        val clean = trimmed.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        if (clean.isBlank() || clean.equals("discard", ignoreCase = true) || clean == "无") {
            return AmbientDigestPayload(discard = true, summary = "")
        }
        return AmbientDigestPayload(discard = false, summary = clean)
    }

    companion object {
        val VOICE_TRANSCRIBE_SYSTEM_PROMPT: String = """
            你是精确的中文语音转写器。只把音频里真人说的话原原本本转写成一行纯文本中文。
            不要回答问题、不要解释、不要补充说明，也不要加引号或标签。如果全是杂音或听不清人声，只输出空字符串。
        """.trimIndent()

        val AMBIENT_DISTILL_SYSTEM_PROMPT: String = """
            你是房间静默听觉速记员。你会按时间顺序听到房间里的一组背景人声片段（可能是家人讨论、工作沟通、个人想法或安排）。
            请用 1-3 句客观、忠实的中文记录核心信息：
            1. 忠实保留讨论中的否定、排除项与最终决定（例如谁排除了什么、改了什么主意、最后定了什么或仍待定），绝不把“不要/不吃/放弃”记反；
            2. 若片段中包含个人长期偏好、禁忌或习惯（如喜欢吃辣、不吃甜食、不吃虾等），与当天临时安排分开写清楚，保留具体食物或事物原名；
            3. 仅当整段全是环境杂音、静音、电视电影台词或无信息语气词时设 discard=true。
            严格只输出一行 JSON：{"discard":false,"summary":"客观简洁中文纪要"}
        """.trimIndent()

        val COMPACT_ENTRIES_SYSTEM_PROMPT: String = """
            你是房间中期记忆整理员。请把一段房间对话与旁听记录压缩成紧凑、高保真的纯文本「状态演进摘要」。
            要求：
            1. 不要使用 Markdown 标题、加粗星号或空行；每个话题一行，格式为：[话题] 当前结论或最终决定（已排除：...）；
            2. 同一话题有多轮拉扯或改主意时，以后面的结果为准，明确保留排除了什么、最终定了什么；
            3. 保留具体人物、时间、约束与明确的个人好恶（喜欢/讨厌/忌口）；
            4. 省略寒暄与重复过程，总字数严格控制在 180 字以内。
        """.trimIndent()

        val COMPACT_MERGE_SYSTEM_PROMPT: String = """
            你是房间中期记忆合并员。请把两段连续时间窗口的状态摘要合并为一份紧凑纯文本摘要。
            要求：
            1. 不要使用 Markdown 标题、星号或空行；每个话题一行，格式为：[话题] 已排除/变更 -> 当前结论；
            2. 同一话题合并为一条，用较晚片段的新进展覆盖旧状态，保留关键排除项、最终结论、有效安排与个人偏好/禁忌；
            3. 删除过时过程与重复内容，总字数控制在 260 字以内。
        """.trimIndent()
    }
}
