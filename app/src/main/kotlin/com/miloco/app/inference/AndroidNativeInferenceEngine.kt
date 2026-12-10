package com.miloco.app.inference

import com.miloco.core.domain.ThermalStage
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.OrderedMediaItem
import com.miloco.core.inference.NativeInferenceEngineHook
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.inference.VerifiedModelPackStatus

/**
 * Isolated `:inference` process JNI bridge for Android Snapdragon (`arm64-v8a`),
 * delegating directly to the shared cross-platform [UnifiedNativeInferenceEngine]
 * (`llama.cpp` + `libmtmd` + shared-KV `Gemma 4 MTP`).
 */
class AndroidNativeInferenceEngine(
    nativeLibraryDir: String,
) : NativeInferenceEngineHook {
    private val delegate = UnifiedNativeInferenceEngine(nativeLibraryDir = nativeLibraryDir)

    override val engineLabel: String
        get() = delegate.engineLabel

    override fun hardwareProfile(): NativeHardwareProfile = delegate.hardwareProfile()

    override fun reloadVerifiedModels(
        packs: List<VerifiedModelPackStatus>,
        thermalStage: ThermalStage,
        acceleratorPreference: NativeAcceleratorPreference,
        preferredLocalPackId: String?,
    ): NativeHardwareProfile = delegate.reloadVerifiedModels(
        packs = packs,
        thermalStage = thermalStage,
        acceleratorPreference = acceleratorPreference,
        preferredLocalPackId = preferredLocalPackId,
    )

    override fun evaluateJevLogit(
        summaryText: String,
        hasVisualDiff: Boolean,
        thermalStage: ThermalStage,
    ): Float? = delegate.evaluateJevLogit(summaryText, hasVisualDiff, thermalStage)

    override fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray>,
        audioPcm16k: ByteArray?,
        questions: List<FastQaQuestionSpec>,
        thermalStage: ThermalStage,
    ): FastQaEvaluationResult? = delegate.evaluateFastQa(
        systemPrompt = systemPrompt,
        contextText = contextText,
        imageJpegs = imageJpegs,
        audioPcm16k = audioPcm16k,
        questions = questions,
        thermalStage = thermalStage,
    )

    override fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<com.miloco.core.inference.OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
        thermalStage: ThermalStage,
    ): FastQaEvaluationResult? = delegate.evaluateFastQaOrdered(
        systemPrompt = systemPrompt,
        contextText = contextText,
        mediaItems = mediaItems,
        questions = questions,
        thermalStage = thermalStage,
    )

    override fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int,
        useMtp: Boolean,
        thermalStage: ThermalStage,
    ): CachedCompletionResult? = delegate.completeFromCached(
        expectedCacheEpochId = expectedCacheEpochId,
        continuationPrompt = continuationPrompt,
        maxTokens = maxTokens,
        useMtp = useMtp,
        thermalStage = thermalStage,
    )

    override fun transcribePcm16k(pcm16LeBytes: ByteArray, thermalStage: ThermalStage): String? =
        delegate.transcribePcm16k(pcm16LeBytes, thermalStage)

    override fun completeLocal(prompt: String, thermalStage: ThermalStage): String? =
        delegate.completeLocal(prompt, thermalStage)

    override fun completeLocalMultimodal(
        prompt: String,
        imageJpegs: List<ByteArray>,
        audioPcm16k: ByteArray?,
        thermalStage: ThermalStage,
    ): String? = delegate.completeLocalMultimodal(
        prompt = prompt,
        imageJpegs = imageJpegs,
        audioPcm16k = audioPcm16k,
        thermalStage = thermalStage,
    )

    override fun requestBackgroundCancel(cancel: Boolean) = delegate.requestBackgroundCancel(cancel)

    override fun completeLocalMultimodalOrdered(
        prompt: String,
        mediaItems: List<OrderedMediaItem>,
        pinPrefixUtf8Bytes: Int,
        thermalStage: ThermalStage,
        maxTokens: Int,
        isBackground: Boolean,
    ): String? = delegate.completeLocalMultimodalOrdered(prompt, mediaItems, pinPrefixUtf8Bytes, thermalStage, maxTokens, isBackground)

    override fun clearChatKvCache() = delegate.clearChatKvCache()

    override fun close() = delegate.close()
}
