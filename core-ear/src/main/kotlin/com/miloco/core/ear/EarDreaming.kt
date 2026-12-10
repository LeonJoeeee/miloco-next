package com.miloco.core.ear

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.storage.MilocoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Offline Dreaming consolidator (`L2 archived compacts -> L3 long-term memory`).
 *
 * Sole responsibility: temporal denoising and safe promotion.
 * - Transient one-off decisions ("eat noodles tonight", "meeting at 3pm today") stay in daily archive
 *   and NEVER pollute L3 long-term memory.
 * - Explicit enduring self-statements ("I hate shrimp", "I like spicy food", "I don't eat sweets")
 *   and cross-day repeated habits/preferences promote cleanly into L3, with explicit superseding when
 *   preferences evolve.
 */
class EarDreaming(
    private val memoryStore: EarMemoryStore,
    private val primaryBackendProvider: () -> InferenceBackend?,
    private val fallbackBackendProvider: () -> InferenceBackend? = { null },
    private val isLiveTurnActive: () -> Boolean = { false },
) {
    @Serializable
    internal data class DreamingPlan(
        val upserts: List<UpsertSpec> = emptyList(),
        val ignoredTransientEvents: List<String> = emptyList(),
        val narrative: String = "",
    ) {
        @Serializable
        data class UpsertSpec(
            val targetId: String? = null,
            val supersedesId: String? = null,
            val category: String = "PREFERENCE",
            val subject: String? = null,
            val content: String = "",
            val evidenceDays: List<String> = emptyList(),
            val explicitUserStatement: Boolean = false,
        )
    }

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun runDreaming(
        triggerSource: String = "MANUAL",
        nowMs: Long = System.currentTimeMillis(),
        preemptible: Boolean = false,
        includeActiveCompacts: Boolean = true,
    ): EarDreamingReport = mutex.withLock {
        val archivedUndreamed = memoryStore.listUndreamedArchivedCompacts()
        val candidates = if (includeActiveCompacts) {
            val byId = LinkedHashMap<String, EarCompactBlock>()
            archivedUndreamed.forEach { byId[it.compactId] = it }
            memoryStore.listActiveCompacts().filter { it.dreamedAtMs == null }.forEach { byId[it.compactId] = it }
            byId.values.sortedBy { it.startedAtMs }
        } else {
            archivedUndreamed.sortedBy { it.startedAtMs }
        }

        if (candidates.isEmpty()) {
            val emptyReport = EarDreamingReport(
                runAtMs = nowMs,
                triggerSource = triggerSource,
                narrative = "没有待整理的新增中期摘要。",
            )
            memoryStore.applyDreamingOutcome(
                processedCompactIds = emptySet(),
                updatedLongTermItems = memoryStore.listLongTermItems(),
                report = emptyReport,
            )
            return@withLock emptyReport
        }

        if (preemptible && isLiveTurnActive()) {
            return@withLock EarDreamingReport(
                runAtMs = nowMs,
                triggerSource = triggerSource,
                narrative = "实时对话进行中，已让位延后整理。",
            )
        }

        val existingLongTerm = memoryStore.listLongTermItems()
        val daysCovered = candidates.map { it.dayKey }.distinct().sorted()
        val userPayload = buildDreamingInput(candidates, existingLongTerm, nowMs)

        val primary = primaryBackendProvider()
        val fallback = fallbackBackendProvider()
        val (rawReply, usedCloud) = invokeDreamingBackend(
            userPayload = userPayload,
            primary = primary,
            fallback = fallback,
            preemptible = preemptible,
        )

        val plan = rawReply?.let { parseDreamingPlan(it) }
        if (plan == null) {
            return@withLock EarDreamingReport(
                runAtMs = nowMs,
                triggerSource = triggerSource,
                compactsProcessed = 0,
                daysCovered = daysCovered,
                narrative = "整理被抢占或模型未返回有效 JSON，未改动长期记忆（下次重试）。",
                usedCloudBackend = usedCloud,
            )
        }

        val validDaySet = daysCovered.toSet()
        val nextItemsById = LinkedHashMap<String, EarLongTermItem>()
        existingLongTerm.forEach { nextItemsById[it.id] = it }

        val added = ArrayList<String>()
        val updated = ArrayList<String>()
        val superseded = ArrayList<String>()
        var ignoredCount = plan.ignoredTransientEvents.size

        for (spec in plan.upserts) {
            val cleanContent = spec.content.trim().take(160)
            if (cleanContent.isBlank()) continue
            val normalizedDays = spec.evidenceDays
                .map { it.trim() }
                .filter { it.matches(DAY_KEY_REGEX) }
                .distinct()
                .ifEmpty { daysCovered.takeLast(1) }

            val existingTarget = spec.targetId?.trim()?.takeIf { it.isNotEmpty() }?.let { nextItemsById[it] }
            val mergedDays = if (existingTarget != null) {
                (existingTarget.evidenceDays + normalizedDays).distinct().sorted()
            } else {
                normalizedDays.sorted()
            }

            val category = runCatching {
                EarLongTermCategory.valueOf(spec.category.trim().uppercase())
            }.getOrDefault(EarLongTermCategory.PREFERENCE)

            // Guardrail: reject single-day non-explicit transient facts (and single-day HABIT guesses) from entering L3.
            val isUpdateOrSupersede = existingTarget != null ||
                (spec.supersedesId != null && nextItemsById.containsKey(spec.supersedesId))
            val meetsPromotionBar = when {
                isUpdateOrSupersede -> true
                category == EarLongTermCategory.HABIT -> mergedDays.size >= 2
                else -> spec.explicitUserStatement || mergedDays.size >= 2
            }
            if (!meetsPromotionBar && validDaySet.size >= 1) {
                ignoredCount += 1
                continue
            }
            val cleanSubject = spec.subject?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

            val supId = spec.supersedesId?.trim()?.takeIf { it.isNotEmpty() }
            if (supId != null) {
                val removed = nextItemsById.remove(supId)
                if (removed != null) {
                    superseded.add("${removed.content} -> $cleanContent")
                }
            }

            if (existingTarget != null && supId == null) {
                val merged = existingTarget.copy(
                    category = category,
                    subject = cleanSubject ?: existingTarget.subject,
                    content = cleanContent,
                    evidenceDays = mergedDays,
                    explicitUserStatement = existingTarget.explicitUserStatement || spec.explicitUserStatement,
                    confidence = (existingTarget.confidence + 0.1f).coerceAtMost(0.99f),
                    updatedAtMs = nowMs,
                )
                nextItemsById[merged.id] = merged
                updated.add(cleanContent)
            } else {
                val newId = "lt_${MilocoStore.sha256Hex("${cleanSubject.orEmpty()}|${category.name}|$cleanContent").take(10)}"
                val existingSameHash = nextItemsById[newId]
                val item = EarLongTermItem(
                    id = newId,
                    category = category,
                    subject = cleanSubject,
                    content = cleanContent,
                    evidenceDays = if (existingSameHash != null) {
                        (existingSameHash.evidenceDays + mergedDays).distinct().sorted()
                    } else {
                        mergedDays
                    },
                    explicitUserStatement = spec.explicitUserStatement || (existingSameHash?.explicitUserStatement == true),
                    confidence = if (spec.explicitUserStatement) 0.92f else 0.85f,
                    createdAtMs = existingSameHash?.createdAtMs ?: nowMs,
                    updatedAtMs = nowMs,
                )
                nextItemsById[newId] = item
                if (existingSameHash != null) updated.add(cleanContent) else added.add(cleanContent)
            }
        }

        val report = EarDreamingReport(
            runAtMs = nowMs,
            triggerSource = triggerSource,
            compactsProcessed = candidates.size,
            daysCovered = daysCovered,
            addedItems = added,
            updatedItems = updated,
            supersededItems = superseded,
            ignoredTransientCount = ignoredCount,
            narrative = plan.narrative.trim().ifBlank {
                "已整理 ${candidates.size} 段摘要（覆盖 ${daysCovered.size} 天）：新增 ${added.size} 条、更新 ${updated.size} 条、替代 ${superseded.size} 条，忽略 ${ignoredCount} 条一次性事件。"
            },
            usedCloudBackend = usedCloud,
        )

        memoryStore.applyDreamingOutcome(
            processedCompactIds = candidates.mapTo(LinkedHashSet()) { it.compactId },
            updatedLongTermItems = nextItemsById.values.toList(),
            report = report,
        )
        report
    }

    private suspend fun invokeDreamingBackend(
        userPayload: String,
        primary: InferenceBackend?,
        fallback: InferenceBackend?,
        preemptible: Boolean,
    ): Pair<String?, Boolean> {
        suspend fun tryBackend(backend: InferenceBackend): String? {
            val req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(ChatRole.SYSTEM, DREAMING_SYSTEM_PROMPT),
                    ChatMessage(ChatRole.USER, userPayload),
                ),
                tools = emptyList(),
                reasoningEffort = "low",
                maxTokens = 1_200,
                profile = InferenceCallProfile.DREAMING_BATCH,
                egressPolicy = EgressPolicy(zeroEgress = backend.isLocalOnDevice),
                persistentPrefixEndMessageIndex = -1,
                isBackgroundPreemptible = preemptible && backend.isLocalOnDevice,
            )
            return try {
                backend.complete(req).content
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

        if (primary != null) {
            val out = tryBackend(primary)
            if (!out.isNullOrBlank()) return out to !primary.isLocalOnDevice
        }
        if (fallback != null && fallback !== primary) {
            val out = tryBackend(fallback)
            if (!out.isNullOrBlank()) return out to !fallback.isLocalOnDevice
        }
        return null to false
    }

    private fun buildDreamingInput(
        compacts: List<EarCompactBlock>,
        existing: List<EarLongTermItem>,
        nowMs: Long,
    ): String = buildString {
        appendLine("整理日期: ${memoryStore.dayKey(nowMs)}")
        appendLine("\n【既有长期记忆 (L3)】")
        if (existing.isEmpty()) {
            appendLine("无")
        } else {
            existing.forEach { item ->
                appendLine(
                    buildJsonObject {
                        put("id", item.id)
                        put("category", item.category.name)
                        put("subject", item.subject)
                        put("content", item.content)
                        put("evidenceDays", JsonArray(item.evidenceDays.map(::JsonPrimitive)))
                    },
                )
            }
        }
        appendLine("\n【待整理的中期摘要 (L2)】")
        compacts.forEach { block ->
            val range = "${block.dayKey} ${memoryStore.timeLabel(block.startedAtMs)}-${memoryStore.timeLabel(block.endedAtMs)}"
            appendLine("- [$range] ${block.summaryText}")
        }
        append("\n请严格按约定 JSON 输出长期记忆整理结果。")
    }

    internal fun parseDreamingPlan(raw: String): DreamingPlan? {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val slice = trimmed.substring(start, end + 1)
        return runCatching {
            json.decodeFromString(DreamingPlan.serializer(), slice)
        }.getOrNull()
    }

    companion object {
        private val DAY_KEY_REGEX = Regex("""\d{4}-\d{2}-\d{2}""")

        val DREAMING_SYSTEM_PROMPT: String = """
            你是家庭长期记忆整理员（Dreaming）。你的职责是从多段带日期的中期摘要里，严格区分「一次性临时事件」与「值得长期保留的稳定特征」。
            规则：
            1. 一次性安排与当天临时决定（例如“某晚决定吃面条”“今天下午开会”“明天取快递”）绝对不要写入 upserts，放入 ignoredTransientEvents；若同一条摘要同时包含一次性安排和个人长期好恶/忌口，请拆开处理：一次性安排忽略，个人好恶/忌口提取进 upserts；
            2. 只有两类信息可以写入 upserts 晋升为长期记忆：
               a) 明确的长期自我陈述或稳定禁忌（如“喜欢吃辣”“不喜欢吃甜食”“不吃虾”“海鲜过敏”“从事某行业工作”），设 explicitUserStatement=true；
               b) 在 2 个及以上不同日期反复印证的稳定习惯、偏好或长期背景，在 evidenceDays 中列出对应日期；
            3. 若新信息补充既有长期记忆，填入其 targetId；若新证据明确推翻了旧偏好（如过去喜欢甜食现在戒糖），targetId 写 null 并把旧条目 id 填入 supersedesId；
            4. category 仅选：PREFERENCE、DISLIKE_OR_TABOO、HABIT、BACKGROUND、RELATIONSHIP、RULE。
            5. 仅输出一个有效 JSON 对象：
            {"upserts":[{"targetId":null,"supersedesId":null,"category":"PREFERENCE","subject":null,"content":"简明客观中文表述","evidenceDays":["2026-12-10"],"explicitUserStatement":true}],"ignoredTransientEvents":["一次性事件简述"],"narrative":"一两句中文整理小结"}
        """.trimIndent()
    }
}
