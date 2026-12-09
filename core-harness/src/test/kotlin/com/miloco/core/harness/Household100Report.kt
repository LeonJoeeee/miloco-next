package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.ToolCallTrace
import com.miloco.core.inference.NativeHardwareProfile
import kotlinx.serialization.Serializable

@Serializable
internal data class TurnTelemetry(
    val userInput: String,
    val inputChannel: ButlerInputChannel,
    val callerRole: MemberRole,
    val sourceRoomId: String?,
    val stepCount: Int,
    val toolsUsed: List<ToolCallTrace>,
    val actionsTaken: List<String>,
    val spokenEvents: List<String>,
    val fullReply: String,
    val episodeId: String?,
    val decisionTrace: DecisionTrace?,
    val modelHistoryTurnCount: Int?,
)

internal fun CapturedTurn.telemetry() = TurnTelemetry(input, channel, role, room,
    episode?.stepTraces?.size ?: 0, episode?.calls.orEmpty(), episode?.actionsTaken.orEmpty(),
    spoken, episode?.auditSummary.orEmpty(), episode?.episodeId, trace, episode?.contextBreakdown?.historyTurnCount)

@Serializable
internal data class SampleResult(
    val id: String,
    val category: String,
    val title: String,
    val mode: String,
    val expectedMode: String,
    val executionPath: String,
    val userInput: String,
    val inputChannel: ButlerInputChannel?,
    val callerRole: MemberRole?,
    val sourceRoomId: String?,
    val passed: Boolean,
    val latencyMs: Long,
    val stepCount: Int,
    val toolsUsed: List<ToolCallTrace>,
    val actionsTaken: List<String>,
    val spokenEvents: List<String>,
    val fullReply: String,
    val priorTurns: List<TurnTelemetry>,
    val turns: List<TurnTelemetry>,
    val visualCaption: String?,
    val failureReason: String?,
    val reasoningEffortUsed: String?,
    val pNeedThink: Float?,
    val evidence: List<String>,
    val driverCommands: List<DeviceCommand>,
    val triggeredScenes: List<String>,
    val cameraAttempts: List<String>,
    val notifications: List<String>,
    val callProfiles: List<CallProfile>,
    val rawModelOutputs: List<String> = emptyList(),
    val prefillMs: Long = 0L,
    val decodeMs: Long = 0L,
    val fastQaMs: Long = 0L,
    val llmCallsCount: Int = 0,
    /** Number of chat completions with a nonzero native cached prompt (seq 0 or seq 1). */
    val cachedPrefixHits: Int = 0,
    val promptTokensMax: Int = 0,
)

@Serializable
internal data class CategoryProfileSummary(
    val total: Int, val passed: Int, val failed: Int, val sumScenarioLatencyMs: Long,
    val meanLatencyMs: Double, val medianLatencyMs: Long, val p95LatencyMs: Long,
    val minLatencyMs: Long, val maxLatencyMs: Long, val totalLlmCalls: Int,
    val totalPrefillMs: Long, val totalDecodeMs: Long, val totalFastQaMs: Long, val cachedPrefixHits: Int,
) {
    companion object {
        fun of(rows: List<SampleResult>): CategoryProfileSummary {
            val times = rows.map { it.latencyMs }.sorted()
            val n = times.size
            val sum = times.sum()
            val passed = rows.count { it.passed }
            val median = if (n == 0) 0 else (times[(n - 1) / 2] + times[n / 2]) / 2
            val p95 = if (n == 0) 0 else times[(95 * n + 99) / 100 - 1]
            return CategoryProfileSummary(
                total = n, passed = passed, failed = n - passed, sumScenarioLatencyMs = sum,
                meanLatencyMs = if (n == 0) 0.0 else sum.toDouble() / n, medianLatencyMs = median, p95LatencyMs = p95,
                minLatencyMs = times.firstOrNull() ?: 0, maxLatencyMs = times.lastOrNull() ?: 0,
                totalLlmCalls = rows.sumOf { it.llmCallsCount }, totalPrefillMs = rows.sumOf { it.prefillMs },
                totalDecodeMs = rows.sumOf { it.decodeMs }, totalFastQaMs = rows.sumOf { it.fastQaMs },
                cachedPrefixHits = rows.sumOf { it.cachedPrefixHits },
            )
        }
    }
}

@Serializable
internal data class E2e100Report(
    val mode: String, val shardIndex: Int, val shardCount: Int,
    val total: Int, val passed: Int, val failed: Int, val realLlmTotal: Int, val realLlmPassed: Int,
    val modelName: String, val accelerator: String, val hardware: NativeHardwareProfile, val generatedAtMs: Long,
    val modelLoadMs: Long, val totalWallMs: Long, val sumScenarioLatencyMs: Long,
    val meanLatencyMs: Double, val medianLatencyMs: Long, val p95LatencyMs: Long, val minLatencyMs: Long, val maxLatencyMs: Long,
    val totalLlmCalls: Int, val totalPrefillMs: Long, val totalDecodeMs: Long, val totalFastQaMs: Long, val cachedPrefixHits: Int,
    val categorySummaries: Map<String, CategoryProfileSummary>,
    val executionPathCounts: Map<String, Int>,
    val fixtureSha256: Map<String, String>,
    val executionOrder: List<String>, val outcomes: List<SampleResult>,
) {
    companion object {
        fun create(mode: RunMode, shard: Shard, hardware: NativeHardwareProfile, load: Long, wall: Long,
                   fixtureSha256: Map<String, String>, rows: List<SampleResult>): E2e100Report {
            val totals = CategoryProfileSummary.of(rows)
            val real = rows.filter { row -> row.callProfiles.any { it.path != "FASTQA" && !it.diagnostic && it.ok } }
            val ordered = rows.sortedBy { it.id.substring(1).toInt() }
            return E2e100Report(
                mode = mode.name.lowercase(), shardIndex = shard.index, shardCount = shard.count,
                total = totals.total, passed = totals.passed, failed = totals.failed,
                realLlmTotal = real.size, realLlmPassed = real.count { it.passed },
                modelName = requireNotNull(hardware.loadedButlerModelFile), accelerator = hardware.activeAccelerator,
                hardware = hardware, generatedAtMs = System.currentTimeMillis(), modelLoadMs = load, totalWallMs = wall,
                sumScenarioLatencyMs = totals.sumScenarioLatencyMs, meanLatencyMs = totals.meanLatencyMs,
                medianLatencyMs = totals.medianLatencyMs, p95LatencyMs = totals.p95LatencyMs,
                minLatencyMs = totals.minLatencyMs, maxLatencyMs = totals.maxLatencyMs,
                totalLlmCalls = totals.totalLlmCalls, totalPrefillMs = totals.totalPrefillMs,
                totalDecodeMs = totals.totalDecodeMs, totalFastQaMs = totals.totalFastQaMs, cachedPrefixHits = totals.cachedPrefixHits,
                categorySummaries = ordered.groupBy { it.category }.mapValues { CategoryProfileSummary.of(it.value) },
                executionPathCounts = rows.groupingBy { it.executionPath }.eachCount(), fixtureSha256 = fixtureSha256,
                executionOrder = rows.map { it.id }, outcomes = ordered,
            )
        }
    }
}
