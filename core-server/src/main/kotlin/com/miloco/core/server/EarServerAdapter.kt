package com.miloco.core.server

import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DecisionVector
import com.miloco.core.domain.DreamingReport
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.TokenUsage
import com.miloco.core.domain.TurnDecision
import com.miloco.core.ear.EarDreamingReport
import com.miloco.core.ear.EarGateDecision
import com.miloco.core.ear.EarInterventionMode
import com.miloco.core.ear.EarRoute
import com.miloco.core.ear.EarTurnResult
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
data class EarModeUpdateRequest(
    val mode: EarInterventionMode,
)

@Serializable
data class EarFlushRequest(
    val compactNow: Boolean = false,
)

/** Thin mapping bridge between `:core-ear` and the shared `:core-server` HTTP/UI DTOs across all 4 platforms. */
object EarServerAdapter {
    fun toDecisionTrace(decision: EarGateDecision, accelerator: String = ""): DecisionTrace {
        val mappedRoute = when (decision.route) {
            EarRoute.DROP -> DecisionRoute.SILENT_NO_OP
            EarRoute.LISTEN -> DecisionRoute.SILENT_MEMORIZE
            EarRoute.REPLY -> DecisionRoute.LOCAL_SHARED_KV
        }
        return DecisionTrace(
            traceId = decision.id,
            timestampMs = decision.timestampMs,
            roomId = decision.roomId,
            sourceChannel = "EAR_${decision.mode.name}",
            accelerator = accelerator,
            route = mappedRoute,
            vector = DecisionVector(
                pNeedReact = maxOf(decision.pWakeWord, decision.pProactiveHelp),
                pMemorize = decision.pWorthNote,
                pWakeWord = decision.pWakeWord,
            ),
            mediaCount = 1,
            hasAudio = true,
            prefillMs = decision.prefillMs,
            fastQaMs = decision.fastQaMs,
            waves = decision.waves,
            totalSuffixTokens = decision.totalSuffixTokens,
            parallelProbesMax = 7,
            serialFallbackReason = decision.serialFallbackReason,
            kvRollbackOk = true,
            note = buildString {
                append("[${decision.route.name}/${decision.mode.name}] ${decision.reason}")
                if (decision.contextNeeds.isNotEmpty()) {
                    append(" | ctx=${decision.contextNeeds.joinToString(",") { it.name }}")
                }
            },
        )
    }

    fun toEpisodeRecord(
        result: EarTurnResult,
        userPrompt: String,
        nowMs: Long = System.currentTimeMillis(),
        accelerator: String = "",
    ): EpisodeRecord {
        val epId = "ep_ear_${nowMs}_${UUID.randomUUID().toString().take(6)}"
        val decision = when (result.route) {
            EarRoute.REPLY -> TurnDecision.NO_OP
            EarRoute.LISTEN, EarRoute.DROP -> TurnDecision.IGNORED
        }
        return EpisodeRecord(
            episodeId = epId,
            roomId = result.roomId,
            state = EpisodeState.CLOSED,
            decision = decision,
            auditSummary = result.replyText.ifBlank { "[${result.route.name}]" },
            actionsTaken = buildList {
                result.commandHandled?.let { add("ear_cmd:$it") }
                result.injectedContextNeeds.forEach { add("ear_ctx:${it.name}") }
            },
            modelUsed = result.modelUsed.ifBlank { "ear:local" },
            usage = TokenUsage(
                promptTokens = result.promptTokens,
                cachedPromptTokens = result.cachedPromptTokens,
                completionTokens = result.completionTokens,
                totalTokens = result.promptTokens + result.completionTokens,
            ),
            stepsUsed = 1,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            userPrompt = userPrompt,
            latencyMs = result.totalMs.takeIf { it > 0L } ?: result.inferenceMs,
            reasoningEffortUsed = "low",
            decisionTrace = result.gateDecision?.let { toDecisionTrace(it, accelerator) },
        )
    }

    fun toDreamingReport(report: EarDreamingReport): DreamingReport = DreamingReport(
        ran = true,
        ranAtMs = report.runAtMs,
        triggerSource = report.triggerSource,
        usedLlm = true,
        consumedWorkingCount = report.compactsProcessed,
        mergedCount = report.updatedItems.size,
        promotedConfirmedIds = report.addedItems,
        demotedOrSupersededIds = report.supersededItems,
        summaryNarrative = report.narrative,
    )
}
