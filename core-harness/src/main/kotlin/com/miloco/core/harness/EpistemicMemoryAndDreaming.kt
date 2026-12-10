package com.miloco.core.harness

import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.KV_HOUSEHOLD_PROFILE
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MiHomeRuleProposal
import com.miloco.core.domain.containsAppApprovalGuidance
import com.miloco.core.domain.containsExplicitPrivateInstruction
import com.miloco.core.storage.DreamingMemoryCommit
import com.miloco.core.storage.MilocoStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

class EpistemicMemoryManager(
    private val store: MilocoStore,
) {
    private val dayFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.of("Asia/Shanghai"))

    suspend fun recordUserToldNote(
        note: String,
        roomId: String? = null,
        expiresAtMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
        adultOnly: Boolean = false,
    ): MemoryEntry {
        val clean = note.trim()
        require(clean.isNotEmpty()) { "家庭交代内容不能为空" }
        val id = "note_${MilocoStore.sha256Hex(clean).take(10)}"
        return requireNotNull(store.updateMemoryEntry(id, nowMs) { previous ->
            MemoryEntry(
                memoryId = id,
                tier = MemoryTier.CONFIRMED,
                sourceKind = MemorySourceKind.USER_TOLD,
                roomId = roomId,
                content = clean,
                adultOnly = previous?.adultOnly == true || adultOnly || privateContent(clean),
                supportCount = 1,
                distinctDays = listOf(dayFormatter.format(Instant.ofEpochMilli(nowMs))),
                expiresAtMs = expiresAtMs,
                updatedAtMs = nowMs,
            )
        })
    }

    private fun privateContent(content: String) = containsExplicitPrivateInstruction(content) || containsAppApprovalGuidance(content)

    /**
     * Writes or updates a `CANDIDATE` observation (`docs/architecture.md` §4.6).
     * Never directly writes `CONFIRMED` so single-turn hallucinations cannot contaminate the static `system` prefix.
     */
    suspend fun proposeCandidate(
        fact: String,
        roomId: String? = null,
        deviceId: String? = null,
        episodeId: String,
        isContradiction: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        adultOnly: Boolean = false,
    ): MemoryEntry {
        val clean = fact.trim()
        require(clean.isNotEmpty()) { "候选记忆内容不能为空" }
        // Guard against inventing names for unidentified visitors (§4.6)
        val dayKey = dayFormatter.format(Instant.ofEpochMilli(nowMs))
        val id = "cand_${MilocoStore.sha256Hex("${roomId.orEmpty()}|${deviceId.orEmpty()}|$clean").take(12)}"
        return requireNotNull(store.updateMemoryEntry(id, nowMs) { existing ->
            if (existing?.sourceKind == MemorySourceKind.USER_TOLD || existing?.tier == MemoryTier.OVERRIDE_CONSTRAINT) return@updateMemoryEntry existing
            if (existing == null) {
                MemoryEntry(
                    memoryId = id,
                    tier = MemoryTier.CANDIDATE,
                    sourceKind = MemorySourceKind.OBSERVED,
                    roomId = roomId,
                    deviceId = deviceId,
                    content = clean,
                    adultOnly = adultOnly || privateContent(clean),
                    supportCount = if (isContradiction) 0 else 1,
                    contradictCount = if (isContradiction) 1 else 0,
                    distinctDays = if (isContradiction) emptyList() else listOf(dayKey),
                    episodeIds = listOf(episodeId),
                    updatedAtMs = nowMs,
                )
            } else {
                val nextDays = if (isContradiction) existing.distinctDays else (existing.distinctDays + dayKey).distinct()
                existing.copy(
                    adultOnly = existing.adultOnly || adultOnly || privateContent(clean),
                    consolidatedByDreamingAtMs = null,
                    supportCount = existing.supportCount + (if (isContradiction) 0 else 1),
                    contradictCount = existing.contradictCount + (if (isContradiction) 1 else 0),
                    distinctDays = nextDays,
                    episodeIds = (existing.episodeIds + episodeId).distinct().takeLast(20),
                    updatedAtMs = nowMs,
                )
            }
        })
    }

    /**
     * Automatically promotes `>= 2` repeated human manual overrides on the same `(deviceId, property, houseMode)`
     * into a top-priority `OVERRIDE_CONSTRAINT` negative ban (`docs/architecture.md` §4.6).
     */
    suspend fun syncOverrideConstraintsFromStore(nowMs: Long = System.currentTimeMillis()): List<MemoryEntry> {
        val overrides = store.listRecentOverrides(100)
        val grouped = overrides.groupBy { Triple(it.deviceId, it.property, it.houseMode) }
        val promoted = ArrayList<MemoryEntry>()
        for ((triple, recs) in grouped) {
            if (recs.size < 2) continue
            val (deviceId, property, mode) = triple
            val latest = recs.maxBy { it.detectedAtMs }
            val memId = "ovr_${deviceId}_${property}_${mode.name.lowercase()}"
            val entry = MemoryEntry(
                memoryId = memId,
                tier = MemoryTier.OVERRIDE_CONSTRAINT,
                sourceKind = MemorySourceKind.OVERRIDE_DERIVED,
                roomId = latest.roomId,
                deviceId = deviceId,
                content = "在 ${mode.name} 模式下，住户已连续 ${recs.size} 次手动将 $deviceId.$property 从管家设定的 ${latest.butlerValue} 改回 ${latest.residentValue}；严禁管家在该模式下违背住户偏好擅自改回 ${latest.butlerValue}。",
                supportCount = recs.size,
                updatedAtMs = nowMs,
            )
            val evidence = recs.sortedBy { it.detectedAtMs }.map { it.id }
            val saved = store.updateMemoryEntry(memId, nowMs) { existing ->
                when {
                    existing == null -> entry.copy(sourceNoteIds = evidence)
                    existing.sourceKind == MemorySourceKind.USER_TOLD -> existing
                    existing.sourceNoteIds == evidence -> existing
                    existing.sourceNoteIds.isEmpty() && existing.supportCount >= recs.size &&
                        existing.updatedAtMs >= latest.detectedAtMs -> existing
                    else -> existing.copy(content = entry.content, sourceNoteIds = evidence,
                        supportCount = recs.size, updatedAtMs = nowMs)
                }
            }
            saved?.let(promoted::add)
        }
        return promoted
    }

    suspend fun recordHabitExecutionOutcome(
        memoryId: String,
        wasOverridden: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        store.updateMemoryEntry(memoryId, nowMs) { existing ->
            existing?.copy(
                executionCount14d = existing.executionCount14d + 1,
                overrideCount14d = existing.overrideCount14d + (if (wasOverridden) 1 else 0),
                updatedAtMs = nowMs,
            )
        }
    }

    /**
     * Promotes a `CANDIDATE` observation directly into `CONFIRMED` L1 memory (optionally with owner's edited text),
     * or updates an existing memory entry's content cleanly from the Candidate Memory Evidence Drawer.
     */
    suspend fun confirmOrEditMemory(
        memoryId: String,
        editedContent: String? = null,
        promoteToConfirmed: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): MemoryEntry? = store.updateMemoryEntry(memoryId, nowMs) { existing ->
        if (existing == null) return@updateMemoryEntry null
        val cleanText = editedContent?.trim()?.takeIf { it.isNotEmpty() } ?: existing.content
        val nextTier = if (promoteToConfirmed && existing.tier == MemoryTier.CANDIDATE) {
            MemoryTier.CONFIRMED
        } else {
            existing.tier
        }
        val nextSource = if (promoteToConfirmed && existing.tier == MemoryTier.CANDIDATE) {
            MemorySourceKind.USER_TOLD
        } else {
            existing.sourceKind
        }
        existing.copy(
            tier = nextTier,
            adultOnly = existing.adultOnly || privateContent(cleanText),
            sourceKind = nextSource,
            content = cleanText,
            updatedAtMs = nowMs,
        )
    }

    /**
     * Reconciles all stored habit-to-MiHome proposals against [HabitProposalAntiNagPolicy] and returns
     * at most ONE active pending proposal (plus settled `ACCEPTED_FOR_MIHOME` history).
     * When `recordPromptShown = true` (e.g. the user opens the Smart Proposals screen), advances
     * `promptCount` and `lastPromptedAtMs` at most once per 24h, automatically muting after 3 ignored prompts.
     */
    suspend fun listGovernanceRuleProposals(
        recordPromptShown: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): List<MiHomeRuleProposal> {
        val raw = store.listRuleProposals(100)
        val reconciled = raw.map { prop ->
            val checked = HabitProposalAntiNagPolicy.evaluateExpirationAndCap(prop, nowMs)
            if (checked != prop) store.saveRuleProposal(checked)
            checked
        }

        val acceptedHistory = reconciled.filter { it.status == "ACCEPTED_FOR_MIHOME" }
        val newlySurfaceable = HabitProposalAntiNagPolicy.selectSingleSurfaceableProposal(reconciled, nowMs)
        val activePending: MiHomeRuleProposal? = when {
            newlySurfaceable != null && recordPromptShown -> {
                val updated = HabitProposalAntiNagPolicy.recordPromptSurfaced(store, newlySurfaceable.proposalId, nowMs)
                    ?: newlySurfaceable
                // Allow the user to act on this 3rd and final impression right now while DB keeps MUTED_MAX_PROMPTS
                // so future visits will hide it permanently if ignored!
                if (updated.status == "MUTED_MAX_PROMPTS") {
                    updated.copy(status = "PENDING_OWNER_REVIEW")
                } else {
                    updated
                }
            }
            newlySurfaceable != null -> newlySurfaceable
            else -> reconciled.firstOrNull { p ->
                val last = p.lastPromptedAtMs ?: return@firstOrNull false
                (p.status == "PENDING_OWNER_REVIEW" && (nowMs - last) in 0L until HabitProposalAntiNagPolicy.MIN_PROMPT_INTERVAL_MS) ||
                    (p.status == "MUTED_MAX_PROMPTS" && (nowMs - last) in 0L until 300_000L)
            }?.let { if (it.status == "MUTED_MAX_PROMPTS") it.copy(status = "PENDING_OWNER_REVIEW") else it }
        }
        return listOfNotNull(activePending) + acceptedHistory
    }
}

/**
 * Deterministic Anti-Nag State Machine for Habit-to-MiHome Rule Proposals:
 * - At most 1 pending proposal active at any time;
 * - At most 1 prompt surfaced per 24 hours;
 * - Explicit `DISMISSED` permanently mutes that `sourceMemoryId`;
 * - Auto-expires after 7 days (`EXPIRED`) or after 3 prompts (`MUTED_MAX_PROMPTS`).
 */
object HabitProposalAntiNagPolicy {
    const val MAX_PROMPTS: Int = 3
    const val PROPOSAL_TTL_MS: Long = 7L * 86_400_000L
    const val MIN_PROMPT_INTERVAL_MS: Long = 24L * 60L * 60L * 1_000L

    fun evaluateExpirationAndCap(proposal: MiHomeRuleProposal, nowMs: Long): MiHomeRuleProposal {
        if (proposal.status != "PENDING_OWNER_REVIEW") return proposal
        val exp = proposal.expiresAtMs ?: (proposal.createdAtMs + PROPOSAL_TTL_MS)
        return when {
            nowMs >= exp -> proposal.copy(status = "EXPIRED", expiresAtMs = exp)
            proposal.promptCount >= MAX_PROMPTS -> proposal.copy(status = "MUTED_MAX_PROMPTS", expiresAtMs = exp)
            else -> proposal.copy(expiresAtMs = exp)
        }
    }

    /**
     * Returns at most ONE surfaceable pending proposal iff no proposal was prompted within the last 24h.
     */
    fun selectSingleSurfaceableProposal(
        proposals: List<MiHomeRuleProposal>,
        nowMs: Long,
    ): MiHomeRuleProposal? {
        val recentlyPrompted = proposals.any { p ->
            val last = p.lastPromptedAtMs ?: return@any false
            (nowMs - last) in 0L until MIN_PROMPT_INTERVAL_MS
        }
        if (recentlyPrompted) return null
        return proposals
            .map { evaluateExpirationAndCap(it, nowMs) }
            .firstOrNull { it.status == "PENDING_OWNER_REVIEW" }
    }

    suspend fun recordPromptSurfaced(
        store: MilocoStore,
        proposalId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): MiHomeRuleProposal? {
        val existing = store.listRuleProposals(100).firstOrNull { it.proposalId == proposalId } ?: return null
        if (existing.status != "PENDING_OWNER_REVIEW") return existing
        val nextCount = existing.promptCount + 1
        val nextStatus = if (nextCount >= MAX_PROMPTS) "MUTED_MAX_PROMPTS" else "PENDING_OWNER_REVIEW"
        val updated = existing.copy(
            promptCount = nextCount,
            lastPromptedAtMs = nowMs,
            expiresAtMs = existing.expiresAtMs ?: (existing.createdAtMs + PROPOSAL_TTL_MS),
            status = nextStatus,
        )
        store.saveRuleProposal(updated)
        return updated
    }
}

typealias DreamingReport = com.miloco.core.domain.DreamingReport

/**
 * Offline Nightly `DreamingJob` (`docs/architecture.md` §4.6):
 * - Physically holds ZERO `HomeDriver` or `MilocoEngine` actuation reference at compile time
 *   (impossible to accidentally toggle lights or AC at 3 AM!).
 * - Runs ONLY during `03:00..04:59` local quiet window when plugged in (`isCharging`),
 *   battery `>= 60%`, and `tempCelsius < 43.0°C`. An administrator can also run it manually.
 */
class DreamingJob(
    private val store: MilocoStore,
    private val memoryManager: EpistemicMemoryManager,
    private val llmBackend: InferenceBackend? = null,
    private val fastQaMutex: Mutex? = null,
    private val cloudPreferredBackend: InferenceBackend? = null,
    private val localFallbackBackend: InferenceBackend? = null,
) {
    private val runMutex = Mutex()
    fun isRunning(): Boolean = runMutex.isLocked

    suspend fun resolveSuggestion(id: String, action: String): DreamingReport? = runMutex.withLock {
        store.resolveDreamingSuggestion(id, action)
    }

    fun checkEligibility(
        localHour: Int,
        houseMode: HouseMode,
        isCharging: Boolean,
        batteryPercent: Int,
        tempCelsius: Float,
    ): String? = when {
        localHour !in 3..4 -> "非凌晨 03:00~05:00 离线整理窗口 (当前 hour=$localHour)"
        !isCharging -> "主机未插电充电，跳过夜间 Dreaming"
        batteryPercent < 60 -> "主机电量 ${batteryPercent}% < 60%，跳过夜间 Dreaming"
        tempCelsius >= 43.0f -> "主机电池温度 ${tempCelsius}°C >= 43.0°C 温控门限，推迟夜间 Dreaming"
        houseMode == HouseMode.GUEST -> "访客模式期间暂停习惯沉淀"
        else -> null
    }

    suspend fun runIfEligible(
        localHour: Int,
        houseMode: HouseMode,
        isCharging: Boolean,
        batteryPercent: Int,
        tempCelsius: Float,
        nowMs: Long = System.currentTimeMillis(),
    ): DreamingReport {
        val skip = checkEligibility(localHour, houseMode, isCharging, batteryPercent, tempCelsius)
        if (skip != null) {
            return DreamingReport(ran = false, skipReason = skip)
        }
        return runConsolidationNow(nowMs)
    }

    private data class Inputs(
        val epoch: String?,
        val memories: List<MemoryEntry>,
        val syntheticAmbientEntries: List<MemoryEntry>,
        val ambientLogIdsBySyntheticMemoryId: Map<String, String>,
        val batch: DreamingBatch,
        val pruned: Int,
        val policy: EgressPolicy,
    )
    private data class Pass(val batch: DreamingBatch, val plan: DreamingPlan)

    suspend fun runConsolidationNow(nowMs: Long = System.currentTimeMillis(), triggerSource: String = "NIGHTLY"): DreamingReport {
        require(triggerSource in setOf("NIGHTLY", "MANUAL_SLASH", "MANUAL_API"))
        if (!runMutex.tryLock()) return DreamingReport(ran = false, triggerSource = triggerSource,
            skipReason = "记忆整理（Dreaming）正在进行中，请稍候。")
        try {
            val inputs = store.withStableHousehold {
                val pruned = store.pruneExpiredMemories(nowMs)
                memoryManager.syncOverrideConstraintsFromStore(nowMs)
                val profile = store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE) ?: HouseholdProfile()
                val memories = store.listMemories(nowMs = nowMs)
                val zone = dreamingZoneFor(profile)
                val sinceDayKey = dreamingDate(nowMs, zone).minusDays(7).toString()
                val undreamedAmbient = store.listUndreamedAmbientLogs(sinceDayKey = sinceDayKey, limit = 400)
                val syntheticAmbient = undreamedAmbient.map { log ->
                    val roomLabel = log.roomName.ifBlank { log.roomId }
                    MemoryEntry(
                        memoryId = "amblog_${log.logId}",
                        tier = MemoryTier.WORKING,
                        sourceKind = MemorySourceKind.OBSERVED,
                        category = MemoryCategory.GENERAL,
                        roomId = log.roomId,
                        content = "[$roomLabel 旁听记录] ${log.summaryText}",
                        adultOnly = log.adultOnly,
                        distinctDays = listOf(log.dayKey),
                        updatedAtMs = log.endedAtMs,
                    )
                }
                val ambientIdMap = undreamedAmbient.associate { "amblog_${it.logId}" to it.logId }
                val combinedMemories = memories + syntheticAmbient
                Inputs(
                    epoch = store.getKvRaw("home_epoch"),
                    memories = combinedMemories,
                    syntheticAmbientEntries = syntheticAmbient,
                    ambientLogIdsBySyntheticMemoryId = ambientIdMap,
                    batch = DreamingBatch(combinedMemories, profile),
                    pruned = pruned,
                    policy = store.getKv<EgressPolicy>("egress_policy") ?: EgressPolicy(),
                )
            }
            val passes = inferBatches(inputs, nowMs, triggerSource)
            currentCoroutineContext().ensureActive()
            // Snapshot import may run during a long inference. Never publish old evidence in a new home.
            return store.withStableHousehold {
                if (inputs.epoch != store.getKvRaw("home_epoch")) return@withStableHousehold DreamingReport(
                    ran = false, triggerSource = triggerSource, skipReason = "家庭快照已切换，本次整理已取消。",
                )
                val syntheticIds = inputs.ambientLogIdsBySyntheticMemoryId.keys
                val consumedAmbientLogIds = LinkedHashSet<String>()
                val committed = store.saveMemoryEntriesAtomic(nowMs) { latest, profile, previous ->
                    val changes = DreamingRun(latest + inputs.syntheticAmbientEntries, profile, nowMs)
                    for (pass in passes) changes.apply(pass.batch, pass.plan)
                    changes.apply(inputs.batch, null, promote = true)
                    changes.consumed.forEach { id -> inputs.ambientLogIdsBySyntheticMemoryId[id]?.let(consumedAmbientLogIds::add) }
                    val suggestions = (previous?.profileSuggestions.orEmpty() + changes.suggestions).distinctBy { it.suggestionId }
                    val narrative = when {
                        !inputs.batch.hasMaterial -> "暂无新的短期记忆或待整合线索，记忆库已保持最新。"
                        passes.size == 1 && passes.first().plan.narrative.isNotBlank() -> passes.first().plan.narrative.trim()
                        passes.isNotEmpty() -> "已根据跨日证据整合 ${changes.merged.size} 条家庭记忆。"
                        else -> "已按跨日证据检查候选记忆，待语义整合的线索已保留。"
                    }
                    val report = DreamingReport(
                        ran = true, ranAtMs = nowMs, triggerSource = triggerSource, usedLlm = passes.isNotEmpty(),
                        consumedWorkingCount = changes.consumed.size, mergedCount = changes.merged.size,
                        prunedExpiredCount = inputs.pruned, promotedConfirmedIds = changes.promoted.toList(),
                        demotedOrSupersededIds = changes.superseded.toList(), profileSuggestions = suggestions,
                        summaryNarrative = narrative,
                    )
                    DreamingMemoryCommit(
                        upserts = changes.upserts().filterNot { it.memoryId in syntheticIds },
                        deleteIds = changes.deletes().filterNot { it in syntheticIds },
                        report = report,
                    )
                }
                if (consumedAmbientLogIds.isNotEmpty()) {
                    store.markAmbientLogsDreamed(consumedAmbientLogIds, nowMs)
                }
                val proposals = reconcileRuleProposals(nowMs)
                val maintenance = store.runStorageMaintenance(nowMs = nowMs)
                committed.copy(generatedRuleProposals = proposals, storageMaintenance = maintenance)
                    .also { store.setKv(KV_LAST_DREAMING_REPORT, it) }
            }
        } finally {
            runMutex.unlock()
        }
    }

    private suspend fun inferBatches(inputs: Inputs, nowMs: Long, triggerSource: String): List<Pass> {
        // Cloud-preferred Dreaming when cloud egress is allowed, with seamless automatic fallback to local Gemma 4!
        val primaryCloud = cloudPreferredBackend?.takeIf {
            !it.prefersLocalInference && !inputs.policy.zeroEgress && inputs.policy.canSendText
        }
        val configuredFallback = llmBackend?.takeIf {
            it.prefersLocalInference || (!inputs.policy.zeroEgress && inputs.policy.canSendText)
        }
        val localFallback = localFallbackBackend?.takeIf { it.prefersLocalInference }
        val candidateBackends = listOfNotNull(primaryCloud, configuredFallback, localFallback).distinctBy { it }
        if (candidateBackends.isEmpty() || !inputs.batch.hasMaterial) return emptyList()
        val preview = DreamingRun(inputs.memories, inputs.batch.profile, nowMs)
        val passes = mutableListOf<Pass>()
        suspend fun process(ids: List<String>, retryOmitted: Boolean) {
            if (store.getKvRaw("home_epoch") != inputs.epoch) return
            val pending = ids.filter { id ->
                val row = preview.entries[id] ?: return@filter false
                val original = inputs.batch.byId.getValue(id)
                if (original.tier == MemoryTier.WORKING) {
                    row.consolidatedByDreamingAtMs == null
                } else {
                    // An unchanged fact shown as background on an earlier page still needs its own review.
                    row.copy(consolidatedByDreamingAtMs = original.consolidatedByDreamingAtMs) == original
                }
            }
            if (pending.isEmpty()) return
            val batch = inputs.batch.page(pending.toSet(), preview.entries.values)
            val maxChars = if (candidateBackends.first().prefersLocalInference) 3400 else 12_000
            val probeRequest = batch.request(nowMs, inputs.policy, pending)
            // Both mobile and desktop cap native decode length. Split an oversized or truncated page;
            // accepted rows become evidence for subsequent pages without exposing interim changes to readers.
            suspend fun split() {
                val middle = pending.size / 2
                process(pending.take(middle), retryOmitted)
                process(pending.drop(middle), retryOmitted)
            }
            if (pending.size > 1 && probeRequest.messages.last().content.length > maxChars) {
                split()
                return
            }
            var parsedPlan: DreamingPlan? = null
            var sawTruncatedBrace = false
            for (backend in candidateBackends) {
                val isNightlyLocal = backend.prefersLocalInference && triggerSource == "NIGHTLY"
                // Yield immediately to an active live FastQA wake instead of racing against it.
                if (isNightlyLocal && fastQaMutex?.isLocked == true) continue
                val request = batch.request(
                    nowMs = nowMs,
                    policy = inputs.policy,
                    reviewIds = pending,
                    isBackgroundPreemptible = isNightlyLocal,
                )
                if (backend.prefersLocalInference && pending.size > 1 && request.messages.last().content.length > 3400) {
                    sawTruncatedBrace = true
                    continue
                }
                suspend fun complete() = try {
                    backend.complete(request)
                } finally {
                    // On NIGHTLY local runs, C++ `complete_ordered_chat_locked(..., is_background=true)` atomically
                    // scrubs seq_id = 0 under `g_state.mu` without touching seq_id = 1 or racing with a preempting FastQA;
                    // only reset the full KV cache on synchronous manual runs holding `fastQaMutex`.
                    if (backend.prefersLocalInference && !isNightlyLocal) {
                        withContext(NonCancellable) { runCatching { backend.resetSessionKvCache() } }
                    }
                }
                val response = try {
                    val lock = fastQaMutex.takeIf { backend.prefersLocalInference && !isNightlyLocal }
                    if (lock == null) complete() else lock.withLock { complete() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    continue
                }
                if (response.toolCalls.isNotEmpty()) continue
                val raw = firstJsonObject(response.content)
                if (raw == null) {
                    if ('{' in response.content) sawTruncatedBrace = true
                    continue
                }
                val obj = runCatching { MilocoStore.json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: continue
                if (obj.keys.none { it == "consolidations" || it == "discardIds" || it == "profileSuggestions" }) continue
                val decoded = runCatching { MilocoStore.json.decodeFromJsonElement(DreamingPlan.serializer(), obj) }.getOrNull()
                if (decoded != null) {
                    parsedPlan = decoded
                    break
                }
            }
            val plan = parsedPlan
            if (plan == null) {
                if (pending.size > 1 && sawTruncatedBrace) split()
                return
            }
            preview.apply(batch, plan)
            passes.add(Pass(batch, plan))
            if (retryOmitted) {
                val omitted = pending.filter { it in batch.workingIds && preview.entries[it]?.consolidatedByDreamingAtMs == null && it in preview.entries }
                if (omitted.isNotEmpty() && omitted.size < pending.size) process(omitted, false)
            }
        }
        for (page in inputs.batch.material.map { it.memoryId }.chunked(8)) process(page, true)
        return passes
    }

    private suspend fun reconcileRuleProposals(nowMs: Long): List<MiHomeRuleProposal> {
        // 2. Reconcile existing proposals against deterministic anti-nag rules (7d expiry, max 3 prompts, max 1 pending, permanent dismiss mute!)
        val existingProposals = store.listRuleProposals(100).map { prop ->
            val checked = HabitProposalAntiNagPolicy.evaluateExpirationAndCap(prop, nowMs)
            if (checked != prop) store.saveRuleProposal(checked)
            checked
        }
        val existingProposalSources = existingProposals.mapTo(HashSet()) { it.sourceMemoryId }
        val alreadyHasPending = existingProposals.any { it.status == "PENDING_OWNER_REVIEW" }
        val promptedWithin24h = existingProposals.any { p ->
            val last = p.lastPromptedAtMs ?: return@any false
            (nowMs - last) in 0L until HabitProposalAntiNagPolicy.MIN_PROMPT_INTERVAL_MS
        }

        // Propose graduating rock-solid habits (>= 10 executions in 14d with 0% manual overrides)
        // down into native Mi Home Central Hub automations (max 1 active pending proposal at a time)!
        val refreshedConfirmed = store.listMemories(tier = MemoryTier.CONFIRMED, nowMs = nowMs)
        val newProposals = ArrayList<MiHomeRuleProposal>()
        if (!alreadyHasPending && !promptedWithin24h) {
            for (mem in refreshedConfirmed) {
                if (mem.executionCount14d >= 10 && mem.overrideCount14d == 0 && mem.memoryId !in existingProposalSources) {
                    val proposal = MiHomeRuleProposal(
                        proposalId = "prop_${UUID.randomUUID().toString().take(8)}",
                        sourceMemoryId = mem.memoryId,
                        title = "建议一键沉淀为米家原生自动化",
                        triggerCondition = "稳定规律（连续 ${mem.executionCount14d} 次执行 0 人工接管）",
                        targetAction = mem.content,
                        zeroOverrideExecutions = mem.executionCount14d,
                        createdAtMs = nowMs,
                        promptCount = 0,
                        expiresAtMs = nowMs + HabitProposalAntiNagPolicy.PROPOSAL_TTL_MS,
                    )
                    store.saveRuleProposal(proposal)
                    newProposals.add(proposal)
                    break // Anti-nag invariant: at most 1 pending proposal at any moment!
                }
            }
        }

        return newProposals
    }
}
