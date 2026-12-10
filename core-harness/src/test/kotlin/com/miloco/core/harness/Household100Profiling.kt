package com.miloco.core.harness

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import kotlinx.serialization.Serializable

internal fun elapsedMs(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000L

/** Requests (including media) are observable in RAM only for the current scenario's assertions. */
internal data class ObservedCall(val request: ChatCompletionRequest, val beforeHardware: NativeHardwareProfile, val hardware: NativeHardwareProfile?)

/** Stage times come from JNI. wallMs includes prompt formatting, JNI and result parsing. */
@Serializable
internal data class CallProfile(
    val path: String,
    val wallMs: Long,
    val model: String,
    val ok: Boolean,
    val promptTokens: Int = 0,
    val cachedPromptTokens: Int = 0,
    val completionTokens: Int = 0,
    val prefillMs: Long = 0,
    val decodeMs: Long = 0,
    val fastQaMs: Long = 0,
    val prefixAudio: Int = 0,
    val reusedMedia: Int = 0,
    val seq0WasChat: Boolean? = null,
    val cachedFromSeq: Int? = null,
    val imageCount: Int = 0,
    val audioCount: Int = 0,
    val diagnostic: Boolean = false,
    val error: String? = null,
)

internal class ScenarioProfiler(private val native: UnifiedNativeInferenceEngine, val modelName: String) {
    val calls = mutableListOf<ObservedCall>()
    val timings = mutableListOf<CallProfile>()
    val rawOutputs = mutableListOf<String>()

    fun reset() {
        calls.clear()
        timings.clear()
        rawOutputs.clear()
    }

    /** Keep explicit test probes distinguishable from decisions made by the live harness. */
    suspend fun <T> diagnostic(block: suspend () -> T): T {
        val first = timings.size
        try {
            return block()
        } finally {
            for (index in first until timings.size) timings[index] = timings[index].copy(diagnostic = true)
        }
    }

    suspend fun chat(path: String, request: ChatCompletionRequest, block: suspend () -> ChatCompletionResponse?): ChatCompletionResponse? {
        val before = native.hardwareProfile()
        val start = System.nanoTime()
        var response: ChatCompletionResponse? = null
        var error: String? = null
        try {
            response = block()
            return response
        } catch (e: Exception) {
            error = "${e.javaClass.simpleName}: ${e.message}"
            throw e
        } finally {
            val wall = elapsedMs(start)
            val hw = response?.let { native.hardwareProfile() }
            val success = response?.modelUsed == "local:$modelName" && response.fallbackTriggered == false &&
                response.finishReason != "error" && response.rawOutput != null
            calls += ObservedCall(request, before, hw)
            response?.rawOutput?.let(rawOutputs::add)
            val counters = hw?.lastChatDecodeMs != null && hw.lastChatGeneratedTokens != null && hw.lastChatPrefillMs != null &&
                hw.lastChatPromptTokens != null && hw.lastChatCachedTokens != null &&
                (hw.lastChatCachedTokens == 0 || hw.lastChatCacheSourceSeq in setOf(0, 1))
            timings += CallProfile(path, wall, response?.modelUsed ?: modelName, success && counters,
                promptTokens = hw?.lastChatPromptTokens ?: 0, cachedPromptTokens = hw?.lastChatCachedTokens ?: 0,
                completionTokens = hw?.lastChatGeneratedTokens ?: 0, prefillMs = hw?.lastChatPrefillMs ?: 0,
                decodeMs = hw?.lastChatDecodeMs ?: 0, prefixAudio = hw?.lastChatPrefixAudio ?: 0,
                reusedMedia = hw?.lastChatReusedMedia ?: 0, seq0WasChat = before.chatSeq0IsChat, cachedFromSeq = hw?.lastChatCacheSourceSeq,
                imageCount = request.messages.sumOf { it.images.size },
                audioCount = request.messages.count { it.audio != null },
                error = error ?: when {
                    !success -> "Missing real local completion / raw output"
                    !counters -> "Native chat counters unavailable. Rebuild host JNI for Slice 5."
                    else -> null
                })
        }
    }
}

internal class ProfilingInferenceBackend(private val backend: InferenceBackend, private val profile: ScenarioProfiler) :
    InferenceBackend by backend {
    override suspend fun complete(request: ChatCompletionRequest) =
        requireNotNull(profile.chat("CHAT", request) { backend.complete(request) })
}

/** Observe both decision passes, standalone local camera captions and warm-KV generation.
 * The harness trace contains overlapping projections of these calls and must not be added again. */
internal class ProfilingFastQaExecutor(private val delegate: FastQaExecutor, private val profile: ScenarioProfiler) :
    FastQaExecutor by delegate {
    override suspend fun evaluateFastQa(systemPrompt: String, contextText: String, imageJpegs: List<ByteArray>,
                                       audioPcm16k: ByteArray?, questions: List<FastQaQuestionSpec>): FastQaEvaluationResult? {
        val start = System.nanoTime()
        var result: FastQaEvaluationResult? = null
        try {
            result = delegate.evaluateFastQa(systemPrompt, contextText, imageJpegs, audioPcm16k, questions)
            return result
        } finally {
            profile.timings += CallProfile("FASTQA", elapsedMs(start), profile.modelName,
                result?.ok == true && result.kvRollbackOk, promptTokens = result?.basePos ?: 0,
                prefillMs = result?.prefillMs ?: 0L, fastQaMs = result?.fastQaMs ?: 0L,
                imageCount = imageJpegs.size, audioCount = if (audioPcm16k == null) 0 else 1,
                error = result?.error ?: if (result?.ok != true || !result.kvRollbackOk) "FastQA or KV rollback failed" else null)
        }
    }

    override suspend fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<com.miloco.core.inference.OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? {
        val start = System.nanoTime()
        var result: FastQaEvaluationResult? = null
        try {
            result = delegate.evaluateFastQaOrdered(systemPrompt, contextText, mediaItems, questions)
            return result
        } finally {
            val imgCount = mediaItems.count { it.type == com.miloco.core.inference.OrderedMediaItem.IMAGE }
            val audCount = mediaItems.count { it.type == com.miloco.core.inference.OrderedMediaItem.AUDIO }
            profile.timings += CallProfile("FASTQA", elapsedMs(start), profile.modelName,
                result?.ok == true && result.kvRollbackOk, promptTokens = result?.basePos ?: 0,
                prefillMs = result?.prefillMs ?: 0L, fastQaMs = result?.fastQaMs ?: 0L,
                imageCount = imgCount, audioCount = audCount,
                error = result?.error ?: if (result?.ok != true || !result.kvRollbackOk) "FastQA or KV rollback failed" else null)
        }
    }

    override suspend fun completeFromCached(expectedCacheEpochId: Long, continuationPrompt: String,
                                            maxTokens: Int, useMtp: Boolean): CachedCompletionResult? {
        val start = System.nanoTime()
        var result: CachedCompletionResult? = null
        try {
            result = delegate.completeFromCached(expectedCacheEpochId, continuationPrompt, maxTokens, useMtp)
            return result
        } finally {
            if (result?.ok == true) profile.rawOutputs += result.text
            val counters = result?.promptTokens != null && result.cachedPromptTokens != null && result.prefillMs != null
            profile.timings += CallProfile("CACHED_GENERATION", elapsedMs(start), profile.modelName, result?.ok == true && counters,
                promptTokens = result?.promptTokens ?: 0, cachedPromptTokens = result?.cachedPromptTokens ?: 0,
                completionTokens = result?.generatedTokens ?: 0, prefillMs = result?.prefillMs ?: 0L, decodeMs = result?.decodeMs ?: 0L,
                error = result?.error ?: if (!counters) "Missing native cached continuation or counters" else null)
        }
    }

    override suspend fun completeLocal(request: ChatCompletionRequest) =
        profile.chat("LOCAL_VISION", request) { delegate.completeLocal(request) }
}
