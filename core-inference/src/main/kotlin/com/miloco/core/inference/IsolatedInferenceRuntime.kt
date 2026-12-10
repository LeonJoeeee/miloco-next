package com.miloco.core.inference

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.GateDecision
import com.miloco.core.domain.GateModel
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.SpeechTranscriber
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TokenUsage
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.exp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
enum class LocalModelPackKind {
    JEV_GATE_GGUF,
    LOCAL_BUTLER_GGUF,
    SHERPA_OFFLINE_ASR_ONNX,
}

@Serializable
data class CompanionModelFileSpec(
    val fileName: String,
    val expectedSha256Hex: String,
    val downloadHttpsUrl: String,
    val fallbackHttpsUrls: List<String> = emptyList(),
)

@Serializable
data class LocalModelPackSpec(
    val packId: String,
    val kind: LocalModelPackKind,
    val fileName: String,
    val expectedSha256Hex: String,
    val downloadHttpsUrl: String? = null,
    val fallbackHttpsUrls: List<String> = emptyList(),
    val displayTitle: String = packId,
    val description: String = "",
    val approximateSizeBytes: Long = 0L,
    val companionFiles: List<CompanionModelFileSpec> = emptyList(),
)

@Serializable
data class ModelDownloadProgress(
    val packId: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val stageLabel: String,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

@Serializable
data class VerifiedModelPackStatus(
    val packId: String,
    val kind: LocalModelPackKind,
    val filePath: String,
    val sizeBytes: Long,
    val sha256Hex: String,
    val verifiedAtMs: Long,
    val companionFilePaths: Map<String, String> = emptyMap(),
)

@Serializable
enum class NativeAcceleratorPreference {
    AUTO_BEST,
    HEXAGON_NPU,
    ADRENO_GPU,
    CPU_ONLY,
    CUDA_GPU,
}

@Serializable
data class NativeHardwareProfile(
    val nativeLibraryLoaded: Boolean = false,
    val engineLabel: String = "calibrated-logistic-fallback",
    val socVendor: String = "",
    val socModel: String = "",
    val activeIsaVariant: String = "jvm-scalar",
    val activeAccelerator: String = "CPU",
    val hasArmDotProd: Boolean = false,
    val hasArmI8mm: Boolean = false,
    val hasArmFp16: Boolean = false,
    val hasArmSve2: Boolean = false,
    val hasArmSme: Boolean = false,
    val kleidiAiEnabled: Boolean = false,
    val hexagonNpuAvailable: Boolean = false,
    val hexagonNpuName: String = "",
    val hexagonNpuStatus: String = "unprobed",
    val openclGpuAvailable: Boolean = false,
    val openclGpuName: String = "",
    val vulkanGpuAvailable: Boolean = false,
    val vulkanGpuName: String = "",
    val cudaGpuAvailable: Boolean = false,
    val cudaGpuName: String = "",
    val activeGpuLayers: Int = 0,
    val mtmdAudioReady: Boolean = false,
    val mtmdVisionReady: Boolean = false,
    val mtpSpeculativeReady: Boolean = false,
    val asrUsingNnapi: Boolean = false,
    val totalCpuCores: Int = Runtime.getRuntime().availableProcessors(),
    val gatePinnedCores: List<Int> = emptyList(),
    val computePinnedCores: List<Int> = emptyList(),
    val loadedJevModelFile: String? = null,
    val loadedButlerModelFile: String? = null,
    val loadedMmprojModelFile: String? = null,
    val loadedMtpModelFile: String? = null,
    val loadedOfflineAsrModelFile: String? = null,
    val lastJevForwardMs: Long? = null,
    val lastDecodeTokensPerSec: Double? = null,
    val loadedContextTokens: Int = 0,
    val kvCacheType: String = "f16",
    val lastChatPromptTokens: Int? = null,
    val lastChatCachedTokens: Int? = null,
    val lastChatPrefillMs: Long? = null,
    val lastChatPrefixAudio: Int = 0,
    val lastChatReusedMedia: Int = 0,
    val chatPinnedAudio: Int = 0,
    val chatPinnedThink: Boolean = false,
    val chatSeq0IsChat: Boolean = false,
    val lastChatDecodeMs: Long? = null,
    val lastChatGeneratedTokens: Int? = null,
    /** Source of a positive native prefix hit. 0 is the live chat and 1 is the pinned prefix. */
    val lastChatCacheSourceSeq: Int? = null,
)

/**
 * Curated <3-month-old (Sep–Oct 2026) local System 1, Local Butler LLM & Offline ASR catalog
 * tuned for Redmi K90 Pro Max (Snapdragon 8 Elite Gen 5: Hexagon HTP NPU + Adreno 840 OpenCL/Vulkan +
 * Oryon 6+2 CPU) & flagship Xiaomi/Redmi Snapdragon phones, using Mainland China `hf-mirror.com` HTTPS.
 * All selected GGUF quantizations (`Q4_0` / `Q4_K_M`) have native Hexagon HTP tiled-HMX & Adreno OpenCL kernels.
 */
object BuiltInModelCatalog {
    val GEMMA4_E4B_OMNI_Q4_0 = LocalModelPackSpec(
        packId = "gemma4_e4b_omni_q4_0",
        kind = LocalModelPackKind.LOCAL_BUTLER_GGUF,
        fileName = "gemma-4-E4B-it-Q4_0.gguf",
        expectedSha256Hex = "a555b900214b477d8880e7832e0b8925e139b0159640036b09fe472b6f2097f2",
        downloadHttpsUrl = "https://hf-mirror.com/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q4_0.gguf",
        fallbackHttpsUrls = listOf(
            "https://huggingface.co/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q4_0.gguf",
        ),
        displayTitle = "统一全模态旗舰首推 · Google Gemma 4 E4B (Q4_0 + 音视投影 + MTP)",
        description = "5.21 GB · 一模通吃原生中文语音+视觉+FastQA快问快答+MTP端侧推理，骁龙 Hexagon NPU / Linux CUDA / x86 CPU 全适配",
        approximateSizeBytes = 5_210_360_480L,
        companionFiles = listOf(
            CompanionModelFileSpec(
                fileName = "mmproj-gemma-4-E4B-it-Q8_0.gguf",
                expectedSha256Hex = "9257f21a0f5358204b4a612cff83fad2e56412f4f607f0049331ce60c0cf9d34",
                downloadHttpsUrl = "https://hf-mirror.com/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/mmproj-gemma-4-E4B-it-Q8_0.gguf",
                fallbackHttpsUrls = listOf(
                    "https://huggingface.co/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/mmproj-gemma-4-E4B-it-Q8_0.gguf",
                ),
            ),
            CompanionModelFileSpec(
                fileName = "mtp-gemma-4-E4B-it-Q4_0.gguf",
                expectedSha256Hex = "d19a11e4fd5019967d9296f77f4d3e139c8903909f70c3a9cf009c9af4b9b88d",
                downloadHttpsUrl = "https://hf-mirror.com/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/mtp-gemma-4-E4B-it-Q4_0.gguf",
                fallbackHttpsUrls = listOf(
                    "https://huggingface.co/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/mtp-gemma-4-E4B-it-Q4_0.gguf",
                ),
            ),
        ),
    )

    val MINICPM_V_47_1B_JEV_Q4_0 = LocalModelPackSpec(
        packId = "minicpm_v4.7_1b_q4_0",
        kind = LocalModelPackKind.JEV_GATE_GGUF,
        fileName = "MiniCPM-V-4_7-1B-Q4_0.gguf",
        expectedSha256Hex = "755d33456c739f84443dcf629a908c99dbf3747170db12ce1453f9b32bad4351",
        downloadHttpsUrl = "https://hf-mirror.com/openbmb/MiniCPM-V-4.7-1B-gguf/resolve/main/MiniCPM-V-4_7-1B-Q4_0.gguf",
        fallbackHttpsUrls = listOf(
            "https://huggingface.co/openbmb/MiniCPM-V-4.7-1B-gguf/resolve/main/MiniCPM-V-4_7-1B-Q4_0.gguf",
        ),
        displayTitle = "System 1 门禁首推 · MiniCPM-V-4.7-1B (2026.10 · Q4_0)",
        description = "614 MB · 2026年10月发布，Q4_0 格式原生命中高通 Hexagon NPU 与 Adreno 840 GPU 算子，超低功耗零生成门控",
        approximateSizeBytes = 644_159_072L,
    )

    val LFM3_17B_LOCAL_Q4_0 = LocalModelPackSpec(
        packId = "lfm3_1.7b_qad_q4_0",
        kind = LocalModelPackKind.LOCAL_BUTLER_GGUF,
        fileName = "LFM3-1.7B-QAD-Q4_0.gguf",
        expectedSha256Hex = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
        downloadHttpsUrl = "https://hf-mirror.com/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-QAD-Q4_0.gguf",
        fallbackHttpsUrls = listOf(
            "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-QAD-Q4_0.gguf",
        ),
        displayTitle = "端侧极速液态管家 · LiquidAI LFM3-1.7B (2026.10 · QAD-Q4_0)",
        description = "1.00 GB · 2026年10月底发布，Q4_0 量化感知蒸馏液态混合架构，骁龙 8 至尊版五代单模型一鱼两吃兼任门禁与极速对话",
        approximateSizeBytes = 1_049_615_680L,
    )

    val MINICPM5_2B_LOCAL_Q4_K_M = LocalModelPackSpec(
        packId = "minicpm5_2b_q4_k_m",
        kind = LocalModelPackKind.LOCAL_BUTLER_GGUF,
        fileName = "MiniCPM5-2B-Q4_K_M.gguf",
        expectedSha256Hex = "ec2d5801640099e97d8d7e8003ad4d81f336e757811f03a26173dddf386602fd",
        downloadHttpsUrl = "https://hf-mirror.com/openbmb/MiniCPM5-2B-GGUF/resolve/main/MiniCPM5-2B-Q4_K_M.gguf",
        fallbackHttpsUrls = listOf(
            "https://huggingface.co/openbmb/MiniCPM5-2B-GGUF/resolve/main/MiniCPM5-2B-Q4_K_M.gguf",
        ),
        displayTitle = "端侧中文工具管家 · OpenBMB MiniCPM5-2B (2026.09 · Q4_K_M)",
        description = "1.49 GB · 2026年9月发布（Apache-2.0），原生中文指令与 JSON 控家工具调用专精，完整支持 Hexagon NPU / Adreno 加速",
        approximateSizeBytes = 1_561_318_368L,
    )

    val MIMO_V26_9B_FLAGSHIP_Q4_0 = LocalModelPackSpec(
        packId = "mimo_v2.6_9b_q4_0",
        kind = LocalModelPackKind.LOCAL_BUTLER_GGUF,
        fileName = "MiMo-V2.6-Distill-Qwen-9B-Q4_0.gguf",
        expectedSha256Hex = "0dadc6593e5fe790a510fcb7fcd1dc6993664db562b2e8ec7b34825e99d52f4f",
        downloadHttpsUrl = "https://hf-mirror.com/bartowski/MiMo-V2.6-Distill-Qwen-9B-GGUF/resolve/main/MiMo-V2.6-Distill-Qwen-9B-Q4_0.gguf",
        fallbackHttpsUrls = listOf(
            "https://huggingface.co/bartowski/MiMo-V2.6-Distill-Qwen-9B-GGUF/resolve/main/MiMo-V2.6-Distill-Qwen-9B-Q4_0.gguf",
        ),
        displayTitle = "骁龙 16GB 满血旗舰 · 小米 MiMo-V2.6-Distill-9B (2026.09 · Q4_0)",
        description = "5.23 GB · 小米 2026年9月开源旗舰（Q4_0），面向 16GB 内存红米 K90 Pro Max 等骁龙旗舰，经 Hexagon NPU / Adreno 840 GPU 纯本地自治看家",
        approximateSizeBytes = 5_482_829_344L,
    )

    val SHERPA_PARAFORMER_ZH_SMALL_INT8 = LocalModelPackSpec(
        packId = "sherpa_paraformer_zh_small_int8",
        kind = LocalModelPackKind.SHERPA_OFFLINE_ASR_ONNX,
        fileName = "paraformer_zh_small.int8.onnx",
        expectedSha256Hex = "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec",
        downloadHttpsUrl = "https://hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/model.int8.onnx",
        fallbackHttpsUrls = listOf(
            "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/model.int8.onnx",
        ),
        displayTitle = "纯离线中文语音识别 · Sherpa-ONNX Paraformer (NNAPI / Int8)",
        description = "78 MB · 优先经 Android NNAPI 下沉骁龙 Hexagon NPU（自动回退 Oryon 大核），室内语音 100% 不出手机",
        approximateSizeBytes = 81_904_027L,
        companionFiles = listOf(
            CompanionModelFileSpec(
                fileName = "paraformer_zh_small.tokens.txt",
                expectedSha256Hex = "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa",
                downloadHttpsUrl = "https://hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/tokens.txt",
                fallbackHttpsUrls = listOf(
                    "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/tokens.txt",
                ),
            ),
        ),
    )

    val ALL_CURATED_PACKS: List<LocalModelPackSpec> = listOf(
        GEMMA4_E4B_OMNI_Q4_0,
        MINICPM_V_47_1B_JEV_Q4_0,
        LFM3_17B_LOCAL_Q4_0,
        MINICPM5_2B_LOCAL_Q4_K_M,
        MIMO_V26_9B_FLAGSHIP_Q4_0,
        SHERPA_PARAFORMER_ZH_SMALL_INT8,
    )
}

/**
 * On-demand local model artifact manager (`docs/architecture.md` §3.1 & §7.2):
 * - Streams 64KB chunks to verify exact `SHA-256` digests without loading multi-hundred-MB GGUF/ONNX weights into heap;
 * - Verifies `.part` BEFORE atomic replacement so a failed/corrupted download never destroys an existing working model;
 * - Supports automatic HTTPS mirror fallback (`hf-mirror.com` -> `huggingface.co`) and companion tokenizer files.
 */
class OnDemandModelPackManager(
    val modelsDir: File,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    init {
        modelsDir.mkdirs()
    }

    fun verifyExistingFile(
        spec: LocalModelPackSpec,
        nowMs: Long = System.currentTimeMillis(),
    ): VerifiedModelPackStatus {
        val cleanFileName = sanitizeFileName(spec.fileName)
        val targetFile = File(modelsDir, cleanFileName)
        if (!targetFile.isFile) {
            throw IllegalStateException("本地模型文件不存在: ${targetFile.absolutePath}")
        }
        val actualSha = verifyShaOrQuarantine(targetFile, spec.expectedSha256Hex, spec.packId, deleteMarkerOnFail = true)
        val verifiedCompanions = LinkedHashMap<String, String>()
        for (comp in spec.companionFiles) {
            val compName = sanitizeFileName(comp.fileName)
            val compFile = File(modelsDir, compName)
            if (!compFile.isFile) {
                throw IllegalStateException("本地模型附属词表不存在: ${compFile.absolutePath}")
            }
            verifyShaOrQuarantine(compFile, comp.expectedSha256Hex, "${spec.packId}:${comp.fileName}", deleteMarkerOnFail = true)
            verifiedCompanions[compName] = compFile.absolutePath
        }
        val status = VerifiedModelPackStatus(
            packId = spec.packId,
            kind = spec.kind,
            filePath = targetFile.absolutePath,
            sizeBytes = targetFile.length(),
            sha256Hex = actualSha,
            verifiedAtMs = nowMs,
            companionFilePaths = verifiedCompanions,
        )
        markerFile(spec.packId).writeText(json.encodeToString(status), StandardCharsets.UTF_8)
        return status
    }

    suspend fun downloadAndVerifyPack(
        spec: LocalModelPackSpec,
        nowMs: Long = System.currentTimeMillis(),
        onProgress: (ModelDownloadProgress) -> Unit = {},
    ): VerifiedModelPackStatus = withContext(Dispatchers.IO) {
        val primaryCandidates = buildList {
            spec.downloadHttpsUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            spec.fallbackHttpsUrls.map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
        }
        if (primaryCandidates.isEmpty()) {
            throw IllegalArgumentException("模型包 '${spec.packId}' 未配置下载 URL")
        }
        primaryCandidates.forEach { url ->
            require(url.startsWith("https://", ignoreCase = true)) {
                "本地模型按需下载强制要求 HTTPS 传输: '$url'"
            }
        }
        modelsDir.mkdirs()

        val verifiedCompanions = LinkedHashMap<String, String>()
        for (comp in spec.companionFiles) {
            val compUrls = listOf(comp.downloadHttpsUrl) + comp.fallbackHttpsUrls
            compUrls.forEach { u ->
                require(u.startsWith("https://", ignoreCase = true)) { "附属模型文件强制要求 HTTPS: '$u'" }
            }
            val compFinal = downloadSingleVerifiedArtifact(
                packId = spec.packId,
                fileName = comp.fileName,
                expectedSha256Hex = comp.expectedSha256Hex,
                candidateUrls = compUrls,
                approxBytes = 0L,
                onProgress = onProgress,
            )
            verifiedCompanions[compFinal.first.name] = compFinal.first.absolutePath
        }

        val (finalFile, actualSha) = downloadSingleVerifiedArtifact(
            packId = spec.packId,
            fileName = spec.fileName,
            expectedSha256Hex = spec.expectedSha256Hex,
            candidateUrls = primaryCandidates,
            approxBytes = spec.approximateSizeBytes,
            onProgress = onProgress,
        )

        val status = VerifiedModelPackStatus(
            packId = spec.packId,
            kind = spec.kind,
            filePath = finalFile.absolutePath,
            sizeBytes = finalFile.length(),
            sha256Hex = actualSha,
            verifiedAtMs = nowMs,
            companionFilePaths = verifiedCompanions,
        )
        markerFile(spec.packId).writeText(json.encodeToString(status), StandardCharsets.UTF_8)
        onProgress(ModelDownloadProgress(spec.packId, status.sizeBytes, status.sizeBytes, "校验完成，已就绪"))
        status
    }

    fun deletePack(packId: String): Boolean {
        val marker = markerFile(packId)
        val status = if (marker.isFile) {
            runCatching { json.decodeFromString(VerifiedModelPackStatus.serializer(), marker.readText()) }.getOrNull()
        } else {
            null
        }
        status?.companionFilePaths?.values?.forEach { p -> runCatching { File(p).delete() } }
        val deletedMain = status?.let { runCatching { File(it.filePath).delete() }.getOrDefault(false) } ?: false
        val deletedMarker = runCatching { marker.delete() }.getOrDefault(false)
        return deletedMain || deletedMarker
    }

    fun listVerifiedPacks(): List<VerifiedModelPackStatus> {
        val files = modelsDir.listFiles { _, name -> name.endsWith(".verified.json") } ?: return emptyList()
        return files.mapNotNull { f ->
            val st = runCatching { json.decodeFromString(VerifiedModelPackStatus.serializer(), f.readText()) }.getOrNull()
            val target = st?.let { File(it.filePath) }
            val companionsOk = st?.companionFilePaths?.values?.all { File(it).isFile } ?: false
            if (st != null && target != null && target.isFile && target.length() == st.sizeBytes && companionsOk) st else null
        }.sortedBy { it.packId }
    }

    private fun downloadSingleVerifiedArtifact(
        packId: String,
        fileName: String,
        expectedSha256Hex: String,
        candidateUrls: List<String>,
        approxBytes: Long,
        onProgress: (ModelDownloadProgress) -> Unit,
    ): Pair<File, String> {
        val cleanFileName = sanitizeFileName(fileName)
        val tmpFile = File(modelsDir, "$cleanFileName.part")
        val finalFile = File(modelsDir, cleanFileName)

        val expectedSha = expectedSha256Hex.trim().lowercase()
        var lastErr: Throwable? = null
        var verifiedSha: String? = null
        var anyShaMismatch = false

        for (url in candidateUrls) {
            try {
                val req = Request.Builder().url(url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: error("下载响应为空")
                    val totalLen = body.contentLength().takeIf { it > 0L } ?: approxBytes
                    val bodyStream = body.byteStream()
                    var written = 0L
                    var lastEmitBytes = 0L
                    FileOutputStream(tmpFile).use { out ->
                        val buf = ByteArray(65_536)
                        while (true) {
                            val n = bodyStream.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                            if (written - lastEmitBytes >= 524_288L || (totalLen > 0L && written >= totalLen)) {
                                lastEmitBytes = written
                                onProgress(ModelDownloadProgress(packId, written, totalLen, "正在下载 $cleanFileName"))
                            }
                        }
                    }
                }
                onProgress(ModelDownloadProgress(packId, tmpFile.length(), tmpFile.length(), "正在校验 SHA-256 指纹..."))
                val actualSha = computeFileSha256Hex(tmpFile)
                if (MessageDigest.isEqual(
                        actualSha.toByteArray(StandardCharsets.US_ASCII),
                        expectedSha.toByteArray(StandardCharsets.US_ASCII),
                    )
                ) {
                    verifiedSha = actualSha
                    break
                } else {
                    anyShaMismatch = true
                    lastErr = SecurityException(
                        "下载模型包 '$packId' ($cleanFileName) SHA-256 校验失败，已丢弃临时文件并保留原可用模型 (expected=$expectedSha, actual=$actualSha)",
                    )
                    runCatching { tmpFile.delete() }
                }
            } catch (t: Throwable) {
                lastErr = t
                runCatching { tmpFile.delete() }
            }
        }
        val actualSha = verifiedSha ?: run {
            if (anyShaMismatch && lastErr is SecurityException) {
                throw lastErr
            }
            throw IllegalStateException(
                "下载模型文件 '$cleanFileName' 失败: ${lastErr?.message}",
                lastErr,
            )
        }

        runCatching {
            Files.move(tmpFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.recoverCatching {
            Files.move(tmpFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.getOrElse { err ->
            runCatching { tmpFile.delete() }
            throw IllegalStateException("无法原子提交模型文件 ${finalFile.name}: ${err.message}", err)
        }
        return finalFile to actualSha
    }

    private fun sanitizeFileName(raw: String): String {
        val clean = File(raw).name
        require(clean.isNotEmpty() && clean == raw && ".." !in clean) {
            "非法模型文件名: '$raw'"
        }
        return clean
    }

    private fun verifyShaOrQuarantine(
        targetFile: File,
        expectedShaHex: String,
        packId: String,
        deleteMarkerOnFail: Boolean,
    ): String {
        val actualSha = computeFileSha256Hex(targetFile)
        val expectedSha = expectedShaHex.trim().lowercase()
        if (!MessageDigest.isEqual(
                actualSha.toByteArray(StandardCharsets.US_ASCII),
                expectedSha.toByteArray(StandardCharsets.US_ASCII),
            )
        ) {
            runCatching { targetFile.delete() }
            if (deleteMarkerOnFail) {
                runCatching { markerFile(packId).delete() }
            }
            throw SecurityException(
                "模型包 '$packId' SHA-256 校验失败，已自动隔离删除损坏文件 (expected=$expectedSha, actual=$actualSha)",
            )
        }
        return actualSha
    }

    private fun markerFile(packId: String): File {
        val safeId = packId.filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }.ifEmpty { "pack" }
        return File(modelsDir, "$safeId.verified.json")
    }

    companion object {
        fun computeFileSha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(65_536)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

@Serializable
enum class IsolatedOpKind {
    PING,
    RELOAD_MODELS,
    EVALUATE_JEV_GATE,
    EVALUATE_FAST_QA,
    EVALUATE_FAST_QA_ORDERED,
    COMPLETE_FROM_CACHED_CONTEXT,
    TRANSCRIBE_OFFLINE_PCM16K,
    COMPLETE_LOCAL_CHAT,
    COMPLETE_LOCAL_CHAT_ORDERED,
    CLEAR_CHAT_KV,
}

/** Types are shared with the native mtmd bridge. Bytes for audio are mono PCM16LE at 16 kHz. */
data class OrderedMediaItem(
    val type: Int,
    val bytes: ByteArray,
    val sha256: String,
    val label: String = "",
) {
    companion object {
        const val IMAGE = 0
        const val AUDIO = 1

        fun fromBytes(type: Int, bytes: ByteArray, label: String = ""): OrderedMediaItem {
            require(type == IMAGE || type == AUDIO)
            require(bytes.isNotEmpty() && (type != AUDIO || bytes.size % 2 == 0))
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return OrderedMediaItem(type, bytes, digest.joinToString("") { "%02x".format(it) }, label = label)
        }
    }
}

data class FormattedOrderedMultimodalPrompt(
    val formattedPrompt: String,
    val mediaItems: List<OrderedMediaItem>,
    val pinPrefixUtf8Bytes: Int,
)

@Serializable
data class IsolatedMediaItem(val type: Int, val bytesBase64: String, val sha256: String, val label: String = "")

@Serializable
data class IsolatedInferenceRequest(
    val authToken: String,
    val op: IsolatedOpKind,
    val summaryText: String? = null,
    val hasVisualDiff: Boolean = false,
    val pcm16LeBase64: String? = null,
    val chatUserPrompt: String? = null,
    val systemPrompt: String? = null,
    val contextText: String? = null,
    val imageJpegsBase64: List<String> = emptyList(),
    val fastQaQuestions: List<FastQaQuestionSpec> = emptyList(),
    val expectedCacheEpochId: Long = 0L,
    val continuationPrompt: String? = null,
    val maxTokens: Int = 320,
    val useMtp: Boolean = true,
    val thermalStage: ThermalStage = ThermalStage.NORMAL,
    val acceleratorPreference: NativeAcceleratorPreference = NativeAcceleratorPreference.AUTO_BEST,
    val preferredLocalPackId: String? = null,
    val mediaItems: List<IsolatedMediaItem> = emptyList(),
    val pinPrefixUtf8Bytes: Int = -1,
    val isBackgroundPreemptible: Boolean = false,
)

@Serializable
data class IsolatedInferenceResponse(
    val ok: Boolean,
    val workerTag: String,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val shouldWakeButler: Boolean = false,
    val calibratedProbability: Float = 0f,
    val gateReason: String? = null,
    val transcript: String? = null,
    val localChatReply: String? = null,
    val fastQaResult: FastQaEvaluationResult? = null,
    val cachedCompletionResult: CachedCompletionResult? = null,
    val verifiedPackIds: List<String> = emptyList(),
    val hardwareProfile: NativeHardwareProfile? = null,
)

/**
 * Length-prefixed (`4-byte` big-endian, max `24 MiB`) IPC framing for the isolated `:inference` worker process.
 */
object IsolatedInferenceProtocol {
    const val MAX_FRAME_BYTES = 24 * 1024 * 1024
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun writeFrame(out: OutputStream, payload: ByteArray) {
        require(payload.size in 1..MAX_FRAME_BYTES) { "Invalid IPC frame length: ${payload.size}" }
        val dos = DataOutputStream(out)
        dos.writeInt(payload.size)
        dos.write(payload)
        dos.flush()
    }

    fun readFrame(input: InputStream): ByteArray {
        val dis = DataInputStream(input)
        val len = dis.readInt()
        if (len <= 0 || len > MAX_FRAME_BYTES) {
            throw IOException("Rejected out-of-bounds IPC frame length: $len")
        }
        val buf = ByteArray(len)
        dis.readFully(buf)
        return buf
    }
}

/**
 * JNI seam for native `llama.cpp` GGUF and `Sherpa-ONNX` NDK libraries inside `:inference`,
 * including Xiaomi XRING / Qualcomm Snapdragon Armv9 SoC topology & ISA profiling.
 */
interface NativeInferenceEngineHook : Closeable {
    val engineLabel: String
    fun hardwareProfile(): NativeHardwareProfile
    fun reloadVerifiedModels(
        packs: List<VerifiedModelPackStatus>,
        thermalStage: ThermalStage,
        acceleratorPreference: NativeAcceleratorPreference = NativeAcceleratorPreference.AUTO_BEST,
        preferredLocalPackId: String? = null,
    ): NativeHardwareProfile
    fun evaluateJevLogit(summaryText: String, hasVisualDiff: Boolean, thermalStage: ThermalStage = ThermalStage.NORMAL): Float?
    fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray> = emptyList(),
        audioPcm16k: ByteArray? = null,
        questions: List<FastQaQuestionSpec>,
        thermalStage: ThermalStage = ThermalStage.NORMAL,
    ): FastQaEvaluationResult? = null
    fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
        thermalStage: ThermalStage = ThermalStage.NORMAL,
    ): FastQaEvaluationResult? {
        val imgs = mediaItems.filter { it.type == OrderedMediaItem.IMAGE }.map { it.bytes }
        val aud = mediaItems.lastOrNull { it.type == OrderedMediaItem.AUDIO }?.bytes
        return evaluateFastQa(systemPrompt, contextText, imgs, aud, questions, thermalStage)
    }
    fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int = 320,
        useMtp: Boolean = true,
        thermalStage: ThermalStage = ThermalStage.NORMAL,
    ): CachedCompletionResult? = null
    fun transcribePcm16k(pcm16LeBytes: ByteArray, thermalStage: ThermalStage = ThermalStage.NORMAL): String?
    fun completeLocal(prompt: String, thermalStage: ThermalStage = ThermalStage.NORMAL): String?
    fun completeLocalMultimodal(
        prompt: String,
        imageJpegs: List<ByteArray> = emptyList(),
        audioPcm16k: ByteArray? = null,
        thermalStage: ThermalStage = ThermalStage.NORMAL,
    ): String? = if (imageJpegs.isEmpty() && (audioPcm16k == null || audioPcm16k.size < 2)) {
        completeLocal(prompt, thermalStage)
    } else {
        null
    }
    fun completeLocalMultimodalOrdered(
        prompt: String,
        mediaItems: List<OrderedMediaItem>,
        pinPrefixUtf8Bytes: Int,
        thermalStage: ThermalStage = ThermalStage.NORMAL,
        maxTokens: Int = 0,
        isBackground: Boolean = false,
    ): String? = null

    fun requestBackgroundCancel(cancel: Boolean) = Unit

    fun clearChatKvCache() = Unit
    override fun close() = Unit
}

/**
 * Stateless request dispatcher running inside the isolated `:inference` worker process
 * (zero SQLite, zero Ktor, zero `HomeDriver` access!).
 */
class InferenceWorkerDispatcher(
    private val expectedAuthToken: String,
    private val modelPackManager: OnDemandModelPackManager,
    private val workerTag: String = "isolated-inference-worker",
    private val nativeHook: NativeInferenceEngineHook? = null,
) {
    private val expectedTokenBytes = expectedAuthToken.toByteArray(StandardCharsets.UTF_8)

    fun handleFrameBytes(rawRequestBytes: ByteArray): ByteArray {
        val req = runCatching {
            IsolatedInferenceProtocol.json.decodeFromString(
                IsolatedInferenceRequest.serializer(),
                String(rawRequestBytes, StandardCharsets.UTF_8),
            )
        }.getOrElse {
            return encode(
                IsolatedInferenceResponse(
                    ok = false,
                    workerTag = workerTag,
                    errorCode = "BAD_REQUEST",
                    errorMessage = "Malformed IPC JSON",
                ),
            )
        }

        val presentedBytes = req.authToken.toByteArray(StandardCharsets.UTF_8)
        if (!MessageDigest.isEqual(presentedBytes, expectedTokenBytes)) {
            return encode(
                IsolatedInferenceResponse(
                    ok = false,
                    workerTag = workerTag,
                    errorCode = "UNAUTHORIZED_IPC",
                    errorMessage = "IPC authentication token mismatch",
                ),
            )
        }

        val verifiedPacks = modelPackManager.listVerifiedPacks()
        val verifiedIds = verifiedPacks.map { it.packId }
        val op = if (req.op == IsolatedOpKind.COMPLETE_LOCAL_CHAT &&
            (req.mediaItems.isNotEmpty() || req.pinPrefixUtf8Bytes >= 0)
        ) IsolatedOpKind.COMPLETE_LOCAL_CHAT_ORDERED else req.op
        val resp = when (op) {
            IsolatedOpKind.PING -> IsolatedInferenceResponse(
                ok = true,
                workerTag = workerTag,
                verifiedPackIds = verifiedIds,
                hardwareProfile = nativeHook?.hardwareProfile(),
            )

            IsolatedOpKind.RELOAD_MODELS -> {
                val updatedHw = nativeHook?.reloadVerifiedModels(
                    verifiedPacks,
                    req.thermalStage,
                    req.acceleratorPreference,
                    req.preferredLocalPackId,
                )
                IsolatedInferenceResponse(
                    ok = true,
                    workerTag = workerTag,
                    verifiedPackIds = verifiedIds,
                    hardwareProfile = updatedHw,
                )
            }

            IsolatedOpKind.EVALUATE_JEV_GATE -> {
                val text = req.summaryText.orEmpty()
                val neuralProb = if (req.thermalStage != ThermalStage.CRITICAL) {
                    nativeHook?.evaluateJevLogit(text, req.hasVisualDiff, req.thermalStage)
                } else {
                    null
                }
                val prob = neuralProb ?: scoreCalibratedJevLogit(text, req.hasVisualDiff)
                val shouldWake = prob >= 0.50f
                val modeTag = if (neuralProb != null) "neural_jev" else "calibrated_jev"
                IsolatedInferenceResponse(
                    ok = true,
                    workerTag = workerTag,
                    shouldWakeButler = shouldWake,
                    calibratedProbability = prob,
                    gateReason = if (shouldWake) "${modeTag}_wake(p=${"%.2f".format(prob)})" else "${modeTag}_calm(p=${"%.2f".format(prob)})",
                    verifiedPackIds = verifiedIds,
                    hardwareProfile = nativeHook?.hardwareProfile(),
                )
            }

            IsolatedOpKind.EVALUATE_FAST_QA_ORDERED -> {
                val decodedItems = req.mediaItems.mapNotNull { item ->
                    val bytes = runCatching { Base64.getDecoder().decode(item.bytesBase64) }.getOrNull()?.takeIf { it.isNotEmpty() }
                        ?: return@mapNotNull null
                    OrderedMediaItem(item.type, bytes, item.sha256, label = item.label)
                }
                val hasAudio = decodedItems.any { it.type == OrderedMediaItem.AUDIO && it.bytes.size >= 2 }
                val allowThermal = req.thermalStage == ThermalStage.NORMAL ||
                    (req.thermalStage == ThermalStage.THROTTLED && hasAudio)
                val res = if (allowThermal) {
                    nativeHook?.evaluateFastQaOrdered(
                        systemPrompt = req.systemPrompt.orEmpty(),
                        contextText = req.contextText.orEmpty(),
                        mediaItems = decodedItems,
                        questions = req.fastQaQuestions,
                        thermalStage = req.thermalStage,
                    )
                } else {
                    null
                }
                if (res != null && res.ok) {
                    IsolatedInferenceResponse(
                        ok = true,
                        workerTag = workerTag,
                        fastQaResult = res,
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                } else {
                    IsolatedInferenceResponse(
                        ok = false,
                        workerTag = workerTag,
                        errorCode = res?.error ?: "FAST_QA_UNAVAILABLE",
                        errorMessage = res?.error ?: "本地多模态有序 FastQA 推理未就绪",
                        fastQaResult = res,
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                }
            }
            IsolatedOpKind.EVALUATE_FAST_QA -> {
                val decodedImages = req.imageJpegsBase64.mapNotNull { b64 ->
                    runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.takeIf { it.isNotEmpty() }
                }
                val decodedAudio = req.pcm16LeBase64?.takeIf { it.isNotBlank() }?.let { b64 ->
                    runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.takeIf { it.size >= 2 }
                }
                val allowThermal = req.thermalStage == ThermalStage.NORMAL ||
                    (req.thermalStage == ThermalStage.THROTTLED && decodedAudio != null)
                val res = if (allowThermal) {
                    nativeHook?.evaluateFastQa(
                        systemPrompt = req.systemPrompt.orEmpty(),
                        contextText = req.contextText.orEmpty(),
                        imageJpegs = decodedImages,
                        audioPcm16k = decodedAudio,
                        questions = req.fastQaQuestions,
                        thermalStage = req.thermalStage,
                    )
                } else {
                    null
                }
                if (res != null && res.ok) {
                    IsolatedInferenceResponse(
                        ok = true,
                        workerTag = workerTag,
                        fastQaResult = res,
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                } else {
                    IsolatedInferenceResponse(
                        ok = false,
                        workerTag = workerTag,
                        errorCode = res?.error ?: "FAST_QA_UNAVAILABLE",
                        errorMessage = res?.error ?: "本地多模态 FastQA 推理未就绪",
                        fastQaResult = res,
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                }
            }

            IsolatedOpKind.COMPLETE_FROM_CACHED_CONTEXT -> {
                val res = if (req.thermalStage != ThermalStage.CRITICAL) {
                    nativeHook?.completeFromCached(
                        expectedCacheEpochId = req.expectedCacheEpochId,
                        continuationPrompt = req.continuationPrompt.orEmpty(),
                        maxTokens = req.maxTokens,
                        useMtp = req.useMtp,
                        thermalStage = req.thermalStage,
                    )
                } else {
                    null
                }
                if (res != null && res.ok) {
                    IsolatedInferenceResponse(
                        ok = true,
                        workerTag = workerTag,
                        localChatReply = res.text,
                        cachedCompletionResult = res,
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                } else {
                    IsolatedInferenceResponse(
                        ok = false,
                        workerTag = workerTag,
                        errorCode = res?.error ?: "CACHED_COMPLETION_FAILED",
                        errorMessage = res?.error ?: "共享 KV 续写失败或缓存已过期",
                        cachedCompletionResult = res,
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                }
            }

            IsolatedOpKind.TRANSCRIBE_OFFLINE_PCM16K -> {
                val pcmBytes = runCatching { Base64.getDecoder().decode(req.pcm16LeBase64.orEmpty()) }.getOrDefault(ByteArray(0))
                val nativeTranscript = if (pcmBytes.isNotEmpty() && req.thermalStage != ThermalStage.CRITICAL) {
                    nativeHook?.transcribePcm16k(pcmBytes, req.thermalStage)
                } else {
                    null
                }
                if (nativeTranscript != null) {
                    IsolatedInferenceResponse(
                        ok = true,
                        workerTag = workerTag,
                        transcript = nativeTranscript,
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                } else {
                    IsolatedInferenceResponse(
                        ok = false,
                        workerTag = workerTag,
                        errorCode = "OFFLINE_ASR_WEIGHTS_NOT_INSTALLED",
                        errorMessage = "Sherpa-ONNX 离线语音模型包尚未按需下载安装",
                        verifiedPackIds = verifiedIds,
                        hardwareProfile = nativeHook?.hardwareProfile(),
                    )
                }
            }

            IsolatedOpKind.CLEAR_CHAT_KV -> {
                val cleared = try {
                    nativeHook?.clearChatKvCache()
                    true
                } catch (_: UnsatisfiedLinkError) {
                    false
                }
                IsolatedInferenceResponse(
                    ok = cleared, workerTag = workerTag, hardwareProfile = nativeHook?.hardwareProfile(),
                    errorCode = if (cleared) null else "CLEAR_CHAT_KV_UNAVAILABLE",
                )
            }

            IsolatedOpKind.COMPLETE_LOCAL_CHAT_ORDERED -> {
                val items = try {
                    req.mediaItems.map { item ->
                        val decoded = OrderedMediaItem.fromBytes(item.type, Base64.getDecoder().decode(item.bytesBase64))
                        require(decoded.sha256 == item.sha256)
                        decoded
                    }
                } catch (_: IllegalArgumentException) {
                    return encode(IsolatedInferenceResponse(false, workerTag, errorCode = "MULTIMODAL_PAYLOAD_INVALID"))
                }
                val reply = if (req.thermalStage != ThermalStage.CRITICAL) {
                    nativeHook?.completeLocalMultimodalOrdered(
                        req.chatUserPrompt.orEmpty(),
                        items,
                        req.pinPrefixUtf8Bytes,
                        req.thermalStage,
                        req.maxTokens,
                        req.isBackgroundPreemptible,
                    )
                } else null
                IsolatedInferenceResponse(
                    ok = reply != null,
                    workerTag = workerTag,
                    localChatReply = reply,
                    errorCode = if (reply == null) "MULTIMODAL_COMPLETION_FAILED" else null,
                    hardwareProfile = nativeHook?.hardwareProfile(),
                )
            }

            IsolatedOpKind.COMPLETE_LOCAL_CHAT -> {
                val hasImagePayload = req.imageJpegsBase64.isNotEmpty()
                val hasAudioPayload = !req.pcm16LeBase64.isNullOrBlank()
                if (hasImagePayload || hasAudioPayload) {
                    val decodedImages = req.imageJpegsBase64.mapNotNull { b64 ->
                        runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.takeIf { it.isNotEmpty() }
                    }
                    val decodedAudio = req.pcm16LeBase64?.takeIf { it.isNotBlank() }?.let { b64 ->
                        runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.takeIf { it.size >= 2 }
                    }
                    if (decodedImages.size != req.imageJpegsBase64.size || (hasAudioPayload && decodedAudio == null)) {
                        IsolatedInferenceResponse(
                            ok = false,
                            workerTag = workerTag,
                            errorCode = "MULTIMODAL_PAYLOAD_INVALID",
                            errorMessage = "本地多模态负载 Base64 解码失败",
                            verifiedPackIds = verifiedIds,
                            hardwareProfile = nativeHook?.hardwareProfile(),
                        )
                    } else {
                        val reply = if (req.thermalStage != ThermalStage.CRITICAL) {
                            nativeHook?.completeLocalMultimodal(
                                prompt = req.chatUserPrompt.orEmpty(),
                                imageJpegs = decodedImages,
                                audioPcm16k = decodedAudio,
                                thermalStage = req.thermalStage,
                            )
                        } else {
                            null
                        }
                        if (reply != null) {
                            IsolatedInferenceResponse(
                                ok = true,
                                workerTag = workerTag,
                                localChatReply = reply,
                                verifiedPackIds = verifiedIds,
                                hardwareProfile = nativeHook?.hardwareProfile(),
                            )
                        } else {
                            IsolatedInferenceResponse(
                                ok = false,
                                workerTag = workerTag,
                                errorCode = "MULTIMODAL_COMPLETION_FAILED",
                                errorMessage = "本地多模态推理失败（图片/音频投影未就绪、温控暂停或上下文超限）",
                                verifiedPackIds = verifiedIds,
                                hardwareProfile = nativeHook?.hardwareProfile(),
                            )
                        }
                    }
                } else {
                    val reply = if (req.thermalStage != ThermalStage.CRITICAL) {
                        nativeHook?.completeLocal(req.chatUserPrompt.orEmpty(), req.thermalStage)
                    } else {
                        null
                    }
                    if (reply != null) {
                        IsolatedInferenceResponse(
                            ok = true,
                            workerTag = workerTag,
                            localChatReply = reply,
                            verifiedPackIds = verifiedIds,
                            hardwareProfile = nativeHook?.hardwareProfile(),
                        )
                    } else {
                        IsolatedInferenceResponse(
                            ok = true,
                            workerTag = workerTag,
                            localChatReply = "LOCAL_FALLBACK_NO_OP",
                            verifiedPackIds = verifiedIds,
                            hardwareProfile = nativeHook?.hardwareProfile(),
                        )
                    }
                }
            }
        }
        return encode(resp)
    }

    private fun encode(resp: IsolatedInferenceResponse): ByteArray =
        IsolatedInferenceProtocol.json.encodeToString(IsolatedInferenceResponse.serializer(), resp)
            .toByteArray(StandardCharsets.UTF_8)

    companion object {
        /**
         * Platt-calibrated logistic JEV feature gate (`p = 1 / (1 + exp(-z))`):
         * keeps calm passive heartbeats at `p ~ 0.03..0.12` (`>= 90%` Tier-2 reduction)
         * while scoring alarms, arrivals, door locks, overrides, speech, and visual motion at `p >= 0.85`.
         */
        fun scoreCalibratedJevLogit(summaryText: String, hasVisualDiff: Boolean): Float {
            val lower = summaryText.lowercase()
            var z = -2.85f // Baseline calm prior -> sigmoid(-2.85) ~= 0.055

            if ("events=0" in lower) z -= 0.75f
            if ("平稳" in summaryText || "心跳" in summaryText || "无新增" in summaryText) z -= 0.55f

            val highSignalKeywords = listOf(
                "烟", "火", "告警", "alarm", "燃气", "漏水", "跌倒",
                "解锁", "开锁", "撬锁", "门磁打开", "门磁开启", "门未关", "门打开",
                "连入家庭", "wifi_joined", "到家",
                "语音转写", "人工接管", "override", "超标", "骤降", "异响",
            )
            if (highSignalKeywords.any { it in lower || it in summaryText }) {
                z += 4.90f
            }
            if (hasVisualDiff || "画面显著变化" in summaryText || "背影" in summaryText) {
                z += 3.80f
            }
            return (1.0f / (1.0f + exp(-z))).coerceIn(0.01f, 0.99f)
        }
    }
}

interface IpcStreamEndpoint : Closeable {
    val input: InputStream
    val output: OutputStream
}

@Serializable
data class ShadowGateSummary(
    val totalEvaluations: Int,
    val wakeCount: Int,
    val tier2ReductionRatio: Double,
    val agreementWithHeuristicRatio: Double,
    val workerCrashRecoveries: Int,
    val ipcFailureCount: Int = 0,
    val lastWorkerHealthy: Boolean,
    val usingNeuralJevWeights: Boolean = false,
    val hardwareProfile: NativeHardwareProfile? = null,
)

/**
 * Main-process client supervising the isolated `:inference` worker over framed stream IPC (`LocalSocket` / loopback):
 * - Automatically respawns `:inference` via `onRespawnWorker` on EOF/crash without affecting `HostForegroundService`;
 * - Runs Shadow-Mode side-by-side comparison against `CalibratedHeuristicGateModel` to track Tier-2 reduction & agreement;
 * - Provides `SpeechTranscriber` (`isOfflineLocal = true`) and `zeroEgress`-safe local `InferenceBackend`.
 */
class SupervisorIsolatedInferenceClient(
    private val ipcAuthToken: String,
    private val connectEndpoint: () -> IpcStreamEndpoint,
    private val onRespawnWorker: suspend () -> Unit = {},
    private val fallbackHeuristicGate: CalibratedHeuristicGateModel = CalibratedHeuristicGateModel(),
    private val unconfiguredChatFallback: InferenceBackend? = null,
    private val thermalStageProvider: () -> ThermalStage = { ThermalStage.NORMAL },
) : GateModel, SpeechTranscriber, InferenceBackend {
    override val modelName: String = "isolated-jev-ipc-gate"
    override val transcriberName: String = "isolated-sherpa-offline-asr"
    override val isOfflineLocal: Boolean = true
    override val backendName: String = "isolated-local-llama-ipc"
    override val isLocalOnDevice: Boolean = true
    override val prefersLocalInference: Boolean = true
    override val supportsVision: Boolean
        get() {
            val hw = latestHardwareProfileRef.get() ?: return false
            val modelName = hw.loadedButlerModelFile ?: hw.loadedJevModelFile
            return hw.nativeLibraryLoaded && hw.mtmdVisionReady && isGemma4ModelFile(modelName)
        }
    override val supportsAudio: Boolean
        get() {
            val hw = latestHardwareProfileRef.get() ?: return false
            val modelName = hw.loadedButlerModelFile ?: hw.loadedJevModelFile
            return hw.nativeLibraryLoaded && hw.mtmdAudioReady && isGemma4ModelFile(modelName)
        }

    fun supportsNativeVisionFastQa(): Boolean = latestHardwareProfileRef.get()?.mtmdVisionReady == true

    fun supportsNativeAudio(): Boolean = latestHardwareProfileRef.get()?.mtmdAudioReady == true

    fun isLocalModelLoaded(): Boolean {
        val hw = latestHardwareProfileRef.get() ?: return false
        return hw.nativeLibraryLoaded && (!hw.loadedButlerModelFile.isNullOrBlank() || !hw.loadedJevModelFile.isNullOrBlank())
    }

    private data class ShadowSample(
        val finalWake: Boolean,
        val ipcSucceeded: Boolean,
        val agreedWithHeuristic: Boolean,
    )

    private val crashRecoveries = AtomicInteger(0)
    private val shadowWindow = ArrayDeque<ShadowSample>(129)
    private val latestHardwareProfileRef = AtomicReference<NativeHardwareProfile?>(null)

    @Volatile
    private var lastHealthy: Boolean = false

    @Volatile
    private var lastUsedNeuralJev: Boolean = false

    suspend fun pingWorker(): IsolatedInferenceResponse? =
        callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.PING,
                thermalStage = thermalStageProvider(),
            ),
        )

    suspend fun reloadWorkerModels(
        acceleratorPreference: NativeAcceleratorPreference = NativeAcceleratorPreference.AUTO_BEST,
        preferredLocalPackId: String? = null,
    ): IsolatedInferenceResponse? =
        callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.RELOAD_MODELS,
                thermalStage = thermalStageProvider(),
                acceleratorPreference = acceleratorPreference,
                preferredLocalPackId = preferredLocalPackId,
            ),
        )

    fun latestHardwareProfile(): NativeHardwareProfile? = latestHardwareProfileRef.get()

    override suspend fun evaluateWake(summaryText: String, hasVisualDiff: Boolean): GateDecision {
        val heuristic = fallbackHeuristicGate.evaluateWake(summaryText, hasVisualDiff)
        val ipcResp = callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.EVALUATE_JEV_GATE,
                summaryText = summaryText,
                hasVisualDiff = hasVisualDiff,
                thermalStage = thermalStageProvider(),
            ),
        )
        val ipcOk = ipcResp != null && ipcResp.ok
        val finalDecision = if (ipcOk) {
            lastUsedNeuralJev = ipcResp!!.gateReason?.startsWith("neural_jev") == true
            // Safety union in Shadow Mode: never miss a wake that either JEV or heuristic flagged as high-risk!
            val wake = ipcResp.shouldWakeButler || heuristic.shouldWakeButler
            val prob = if (wake) maxOf(ipcResp.calibratedProbability, heuristic.calibratedProbability) else ipcResp.calibratedProbability
            GateDecision(
                shouldWakeButler = wake,
                calibratedProbability = prob,
                reason = ipcResp.gateReason ?: "isolated_jev",
            )
        } else {
            heuristic.copy(reason = "ipc_fallback_${heuristic.reason}")
        }

        synchronized(shadowWindow) {
            while (shadowWindow.size >= 128) shadowWindow.pollFirst()
            val agreed = ipcOk && (ipcResp!!.shouldWakeButler == heuristic.shouldWakeButler)
            shadowWindow.addLast(
                ShadowSample(
                    finalWake = finalDecision.shouldWakeButler,
                    ipcSucceeded = ipcOk,
                    agreedWithHeuristic = agreed,
                ),
            )
        }
        return finalDecision
    }

    suspend fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray> = emptyList(),
        audioPcm16k: ByteArray? = null,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? {
        val encoder = Base64.getEncoder()
        val resp = callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.EVALUATE_FAST_QA,
                systemPrompt = systemPrompt,
                contextText = contextText,
                imageJpegsBase64 = imageJpegs.map { encoder.encodeToString(it) },
                pcm16LeBase64 = audioPcm16k?.takeIf { it.size >= 2 }?.let { encoder.encodeToString(it) },
                fastQaQuestions = questions,
                thermalStage = thermalStageProvider(),
            ),
        )
        return resp?.fastQaResult
    }

    suspend fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? {
        val encoder = Base64.getEncoder()
        val resp = callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.EVALUATE_FAST_QA_ORDERED,
                systemPrompt = systemPrompt,
                contextText = contextText,
                mediaItems = mediaItems.map { item ->
                    IsolatedMediaItem(item.type, encoder.encodeToString(item.bytes), item.sha256, label = item.label)
                },
                fastQaQuestions = questions,
                thermalStage = thermalStageProvider(),
            ),
        )
        return resp?.fastQaResult
    }

    suspend fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int = 320,
        useMtp: Boolean = true,
    ): CachedCompletionResult? {
        val resp = callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.COMPLETE_FROM_CACHED_CONTEXT,
                expectedCacheEpochId = expectedCacheEpochId,
                continuationPrompt = continuationPrompt,
                maxTokens = maxTokens,
                useMtp = useMtp,
                thermalStage = thermalStageProvider(),
            ),
        )
        return resp?.cachedCompletionResult
    }

    override suspend fun transcribePcm16k(pcmBytes: ByteArray): String {
        if (pcmBytes.isEmpty()) return ""
        val b64 = Base64.getEncoder().encodeToString(pcmBytes)
        val resp = callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.TRANSCRIBE_OFFLINE_PCM16K,
                pcm16LeBase64 = b64,
                thermalStage = thermalStageProvider(),
            ),
        )
        return if (resp != null && resp.ok) resp.transcript.orEmpty() else ""
    }

    suspend fun clearChatKvCache() {
        val response = callWorkerWithAutoHeal(IsolatedInferenceRequest(ipcAuthToken, IsolatedOpKind.CLEAR_CHAT_KV))
        if (response?.ok != true) throw IOException("Isolated worker could not clear the chat KV cache")
    }

    override suspend fun resetSessionKvCache() = clearChatKvCache()

    suspend fun completeLocalMultimodalOrdered(
        prompt: String,
        mediaItems: List<OrderedMediaItem>,
        pinPrefixUtf8Bytes: Int,
        thermalStage: ThermalStage = thermalStageProvider(),
        maxTokens: Int = 0,
        isBackground: Boolean = false,
    ): String? = requestOrderedCompletion(
        FormattedOrderedMultimodalPrompt(prompt, mediaItems, pinPrefixUtf8Bytes), thermalStage, maxTokens, isBackground,
    ).localChatReply

    private suspend fun requestOrderedCompletion(
        ordered: FormattedOrderedMultimodalPrompt,
        thermalStage: ThermalStage,
        maxTokens: Int = 0,
        isBackground: Boolean = false,
    ): IsolatedInferenceResponse {
        val encoder = Base64.getEncoder()
        val response = callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.COMPLETE_LOCAL_CHAT_ORDERED,
                chatUserPrompt = ordered.formattedPrompt,
                mediaItems = ordered.mediaItems.map { item ->
                    IsolatedMediaItem(item.type, encoder.encodeToString(item.bytes), item.sha256)
                },
                pinPrefixUtf8Bytes = ordered.pinPrefixUtf8Bytes,
                maxTokens = maxTokens,
                thermalStage = thermalStage,
                isBackgroundPreemptible = isBackground,
            ),
        )
        if (response?.ok != true) {
            throw IOException(response?.errorMessage ?: "Local multimodal inference worker failed or timed out (${response?.errorCode ?: "IPC_NULL"})")
        }
        return response
    }

    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
        if (request.profile == InferenceCallProfile.EMERGENCY_VERIFIER) {
            // Fail-safe safety invariant: a local text-only GGUF or scripted fallback MUST NEVER independently
            // dismiss a suspected hardware/visual emergency as FALSE_ALARM!
            throw IllegalStateException("Local text-only inference backend cannot independently dismiss EMERGENCY_VERIFIER")
        }
        val curThermal = thermalStageProvider()
        if (curThermal == ThermalStage.THROTTLED && !request.isDirectUserTurn) {
            // Keep autonomous background wakes paused during 39..42°C thermal throttling;
            // only explicit direct resident chat runs at throttled thread count.
            return ChatCompletionResponse(
                modelUsed = "$backendName(thermal-throttled-noop)",
                content = "",
                toolCalls = listOf(
                    ChatToolCall(
                        id = "call_local_thermal_noop",
                        name = "finish_turn",
                        argumentsJson = buildJsonObject {
                            put("decision", "NO_OP")
                            put("auditSummary", "设备温度偏高（THROTTLED），暂停后台本地推理，保持硬安防与主动对话可用")
                        }.toString(),
                    ),
                ),
                finishReason = "tool_calls",
            )
        }
        var hwBefore = latestHardwareProfileRef.get()
        if (hwBefore == null || hwBefore.loadedContextTokens <= 0 || hwBefore.loadedButlerModelFile.isNullOrBlank()) {
            hwBefore = runCatching { pingWorker()?.hardwareProfile }.getOrNull() ?: hwBefore
        }
        val activeModelName = hwBefore?.loadedButlerModelFile
            ?: hwBefore?.loadedJevModelFile
        val activeContextTokens = hwBefore?.loadedContextTokens?.takeIf { it > 0 }
            ?: if (isGemma4ModelFile(activeModelName)) 32_768 else 4_096
        val canVision = hwBefore?.mtmdVisionReady == true && isGemma4ModelFile(activeModelName)
        val canAudio = hwBefore?.mtmdAudioReady == true && isGemma4ModelFile(activeModelName)
        val formatted = formatMultimodalPromptForModel(
            request = request,
            modelFileName = activeModelName,
            maxContextTokens = activeContextTokens,
            allowVisionMedia = canVision,
            allowAudioMedia = canAudio,
            hasMmproj = canVision || canAudio || !hwBefore?.loadedMmprojModelFile.isNullOrBlank(),
        )
        val formattedPrompt = formatted.prompt
        val ordered = formatted.ordered
        val resp = if (ordered != null) requestOrderedCompletion(ordered, curThermal, request.maxTokens, request.isBackgroundPreemptible) else callWorkerWithAutoHeal(
            IsolatedInferenceRequest(
                authToken = ipcAuthToken,
                op = IsolatedOpKind.COMPLETE_LOCAL_CHAT,
                chatUserPrompt = formattedPrompt,
                maxTokens = request.maxTokens,
                thermalStage = curThermal,
            ),
        )
        if (resp != null && !resp.ok && resp.errorCode?.startsWith("MULTIMODAL_") == true) {
            throw IOException(resp.errorMessage ?: "Local multimodal inference failed (${resp.errorCode})")
        }
        val text = resp?.localChatReply
        val isPostToolStep = request.messages.lastOrNull()?.role == ChatRole.TOOL
        return if (text != null && text != "LOCAL_FALLBACK_NO_OP" && (text.isNotBlank() || isPostToolStep)) {
            val normalizedText = if (formattedPrompt.endsWith("<|channel>thought\n") && !text.trimStart().startsWith("<|channel>thought")) {
                "<|channel>thought\n$text"
            } else {
                text
            }
            val extractedThink = extractThinkBlock(normalizedText)
            val (cleanedContent, rawExtractedTools) = parseLocalToolOutput(normalizedText)
            val extractedTools = if (request.tools.isEmpty()) emptyList() else rawExtractedTools
            val hwAfter = resp.hardwareProfile
            val modelTag = hwAfter?.loadedButlerModelFile
                ?: hwAfter?.loadedJevModelFile
                ?: backendName
            val realPromptTokens = hwAfter?.lastChatPromptTokens?.takeIf { it > 0 } ?: (formattedPrompt.length / 3)
            val realCachedTokens = hwAfter?.lastChatCachedTokens?.coerceIn(0, realPromptTokens) ?: 0
            val compTokens = (text.length / 3).coerceAtLeast(1)
            ChatCompletionResponse(
                modelUsed = "local:$modelTag",
                content = cleanedContent,
                toolCalls = extractedTools,
                finishReason = if (extractedTools.isNotEmpty()) "tool_calls" else "stop",
                usage = TokenUsage(
                    promptTokens = realPromptTokens,
                    cachedPromptTokens = realCachedTokens,
                    completionTokens = compTokens,
                    totalTokens = realPromptTokens + compTokens,
                ),
                reasoningContent = extractedThink,
                rawOutput = normalizedText,
            )
        } else if (unconfiguredChatFallback != null) {
            val fallbackRequest = if (!unconfiguredChatFallback.isLocalOnDevice && !request.egressPolicy.canSendAudioAsr) {
                request.copy(
                    messages = request.messages.map {
                        if (it.allAudios().isNotEmpty()) it.copy(audio = null, orderedAudios = emptyList()) else it
                    },
                )
            } else request
            unconfiguredChatFallback.complete(fallbackRequest)
        } else {
            ChatCompletionResponse(
                modelUsed = "$backendName(safe-noop)",
                content = "",
                toolCalls = listOf(
                    ChatToolCall(
                        id = "call_local_noop",
                        name = "finish_turn",
                        argumentsJson = buildJsonObject {
                            put("decision", "NO_OP")
                            put("auditSummary", "纯本地离线守护模式：未安装大参数 GGUF 权重，保持静默观测与快轨硬安防在线")
                        }.toString(),
                    ),
                ),
            )
        }
    }

    fun shadowStats(): ShadowGateSummary = synchronized(shadowWindow) {
        val total = shadowWindow.size
        val wakes = shadowWindow.count { it.finalWake }
        val healthy = shadowWindow.filter { it.ipcSucceeded }
        val ipcFailures = total - healthy.size
        val agreed = healthy.count { it.agreedWithHeuristic }
        val hw = latestHardwareProfileRef.get()
        ShadowGateSummary(
            totalEvaluations = total,
            wakeCount = wakes,
            tier2ReductionRatio = if (total == 0) 0.90 else ((total - wakes).toDouble() / total.toDouble()),
            agreementWithHeuristicRatio = if (healthy.isEmpty()) 1.0 else (agreed.toDouble() / healthy.size.toDouble()),
            workerCrashRecoveries = crashRecoveries.get(),
            ipcFailureCount = ipcFailures,
            lastWorkerHealthy = lastHealthy,
            usingNeuralJevWeights = lastUsedNeuralJev || hw?.loadedJevModelFile != null,
            hardwareProfile = hw,
        )
    }

    private suspend fun callWorkerWithAutoHeal(req: IsolatedInferenceRequest): IsolatedInferenceResponse? =
        withContext(Dispatchers.IO) {
            val encodedReq = IsolatedInferenceProtocol.json.encodeToString(IsolatedInferenceRequest.serializer(), req)
                .toByteArray(StandardCharsets.UTF_8)

            // Cold Android `:inference` process startup (`dlopen` + LocalServerSocket bind) can exceed 220ms;
            // use bounded exponential backoff on connect/EOF errors while never duplicating slow read timeouts.
            val retryDelaysMs = longArrayOf(150L, 300L, 600L, 1_200L, 2_000L)
            var respawned = false
            for (attempt in 0..retryDelaysMs.size) {
                try {
                    connectEndpoint().use { ep ->
                        // Eagerly attach `awaitCancellation()` so preempting/cancelling a turn tears down the socket
                        // in 0ms instead of blocking on `readFrame` until `soTimeout` expires!
                        val parsed = coroutineScope {
                            val closeOnCancel = launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    awaitCancellation()
                                } finally {
                                    runCatching { ep.close() }
                                }
                            }
                            try {
                                IsolatedInferenceProtocol.writeFrame(ep.output, encodedReq)
                                val respBytes = IsolatedInferenceProtocol.readFrame(ep.input)
                                IsolatedInferenceProtocol.json.decodeFromString(
                                    IsolatedInferenceResponse.serializer(),
                                    String(respBytes, StandardCharsets.UTF_8),
                                )
                            } finally {
                                closeOnCancel.cancel()
                            }
                        }
                        lastHealthy = parsed.ok
                        parsed.hardwareProfile?.let { latestHardwareProfileRef.set(it) }
                        return@withContext parsed
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // Never respawn or duplicate a slow in-flight generation behind the worker mutex on read timeout!
                    return@withContext null
                } catch (_: EOFException) {
                    lastHealthy = false
                    if (attempt < retryDelaysMs.size) {
                        if (!respawned) {
                            respawned = true
                            crashRecoveries.incrementAndGet()
                            runCatching { onRespawnWorker() }
                        }
                        kotlinx.coroutines.delay(retryDelaysMs[attempt])
                    }
                } catch (_: IOException) {
                    lastHealthy = false
                    if (attempt < retryDelaysMs.size) {
                        if (!respawned) {
                            respawned = true
                            crashRecoveries.incrementAndGet()
                            runCatching { onRespawnWorker() }
                        }
                        kotlinx.coroutines.delay(retryDelaysMs[attempt])
                    }
                }
            }
            null
        }

    companion object {
        // Java regex character classes match code points. Valid surrogate pairs are outside this range.
        private val UNPAIRED_SURROGATE = Regex("[\uD800-\uDFFF]")
        private val localToolCallCounter = AtomicInteger(0)
        private val THINK_BLOCK_REGEX = Regex("(?s)<think>.*?</think>")
        private val UNCLOSED_THINK_REGEX = Regex("(?s)<think>.*$")
        private val GEMMA4_THOUGHT_REGEX = Regex("(?s)<\\|channel>thought\\s*(.*?)\\s*<channel\\|>")
        private val UNCLOSED_GEMMA4_THOUGHT_REGEX = Regex("(?s)<\\|channel>thought\\s*(.*)$")
        private val TOOL_CALL_WRAPPER_REGEX = Regex("(?s)<tool_call>\\s*(.*?)\\s*</tool_call>")
        private val GEMMA4_TOOL_CALL_REGEX = Regex("(?s)<\\|tool_call>\\s*call:([^\\s{]+)\\s*(\\{.*?\\})\\s*<tool_call\\|>")
        private val XML_FUNC_REGEX = Regex("(?s)<function=([^>\\s]+)>\\s*(.*?)\\s*</function>")
        private val XML_PARAM_REGEX = Regex("(?s)<parameter=([^>\\s]+)>\\s*(.*?)\\s*</parameter>")

        const val MTMD_MEDIA_MARKER = "<__media__>"

        data class FormattedLocalPrompt(
            val prompt: String,
            val imageJpegs: List<ByteArray> = emptyList(),
            val audioPcm16k: ByteArray? = null,
            val ordered: FormattedOrderedMultimodalPrompt? = null,
        ) {
            fun complete(
                engine: NativeInferenceEngineHook,
                stage: ThermalStage,
                maxTokens: Int = 0,
                isBackground: Boolean = false,
            ): String? =
                when {
                    ordered != null -> engine.completeLocalMultimodalOrdered(prompt, ordered.mediaItems, ordered.pinPrefixUtf8Bytes, stage, maxTokens, isBackground)
                    imageJpegs.isNotEmpty() || audioPcm16k != null -> engine.completeLocalMultimodal(prompt, imageJpegs, audioPcm16k, stage)
                    else -> engine.completeLocal(prompt, stage)
                }
        }

        fun isGemma4ModelFile(modelFileName: String?): Boolean {
            val lower = modelFileName.orEmpty().lowercase()
            return "gemma-4" in lower || "gemma4" in lower
        }

        fun decodeAudioAttachmentToPcm16k(audio: com.miloco.core.domain.ChatAudioAttachment): ByteArray? {
            val raw = runCatching { Base64.getDecoder().decode(audio.base64Data) }.getOrNull() ?: return null
            if (raw.size < 2) return null
            fun tag(at: Int) = String(raw, at, 4, Charsets.US_ASCII)
            if (raw.size < 12 || tag(0) != "RIFF" || tag(8) != "WAVE") {
                return raw.takeIf { audio.format.lowercase() in setOf("pcm16", "pcm16k", "pcm") && it.size % 2 == 0 }
            }

            val header = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val riffLength = header.getInt(4)
            if (riffLength !in 4..raw.size - 8) return null
            val limit = 8 + riffLength
            var pos = 12
            var pcmFormatSeen = false
            while (limit - pos >= 8) {
                val size = header.getInt(pos + 4)
                val body = pos + 8
                if (size !in 0..limit - body) return null
                when (tag(pos)) {
                    "fmt " -> {
                        if (pcmFormatSeen || size < 16) return null
                        val encoding = header.getShort(body).toInt() and 0xffff
                        // WAVE_FORMAT_EXTENSIBLE can also declare PCM through its subformat GUID.
                        val pcm = encoding == 1 || (encoding == 0xfffe && size >= 40 &&
                            header.getShort(body + 16) >= 22 && header.getShort(body + 18).toInt() == 16 &&
                            header.getInt(body + 24) == 1 && header.getInt(body + 28) == 0x00100000 &&
                            header.getInt(body + 32) == 0xaa000080.toInt() && header.getInt(body + 36) == 0x719b3800)
                        if (!pcm || header.getShort(body + 2).toInt() != 1 || header.getInt(body + 4) != 16_000 ||
                            header.getInt(body + 8) != 32_000 || header.getShort(body + 12).toInt() != 2 ||
                            header.getShort(body + 14).toInt() != 16
                        ) return null
                        pcmFormatSeen = true
                    }
                    "data" -> return if (pcmFormatSeen && size >= 2 && size % 2 == 0) {
                        raw.copyOfRange(body, body + size)
                    } else null
                }
                val end = body + size
                if (end == limit) break
                pos = end + (size and 1)
            }
            return null
        }

        fun formatMultimodalPromptForModel(
            request: ChatCompletionRequest,
            modelFileName: String?,
            maxContextTokens: Int = 4_096,
            allowVisionMedia: Boolean = false,
            allowAudioMedia: Boolean = false,
            hasMmproj: Boolean = allowVisionMedia || allowAudioMedia,
        ): FormattedLocalPrompt {
            val isGemma4 = isGemma4ModelFile(modelFileName)
            val lastUser = request.messages.lastOrNull { it.role == ChatRole.USER }
            val hasMedia = request.messages.any { it.role == ChatRole.USER && (it.allAudios().isNotEmpty() || it.images.isNotEmpty()) }
            val useOrdered = isGemma4 && (hasMedia ||
                request.isBackgroundPreemptible ||
                (hasMmproj && maxContextTokens >= 32_768 && request.persistentPrefixEndMessageIndex != null))
            if (!useOrdered) {
                if (lastUser?.allAudios()?.isNotEmpty() == true || lastUser?.images?.isNotEmpty() == true) {
                    throw IOException("Local model '${modelFileName ?: "unknown"}' does not support native media input")
                }
                return FormattedLocalPrompt(formatPromptForModel(request, modelFileName, maxContextTokens))
            }
            val ordered = formatGemma4MultimodalOrderedPrompt(request, maxContextTokens)
            val images = ordered.mediaItems.filter { it.type == OrderedMediaItem.IMAGE }.map { it.bytes }
            val audio = ordered.mediaItems.filter { it.type == OrderedMediaItem.AUDIO }
            if (images.isNotEmpty() && !allowVisionMedia) throw IOException("Local model does not support native images")
            if (audio.isNotEmpty() && !allowAudioMedia) throw IOException("Local model does not support native audio")
            return FormattedLocalPrompt(ordered.formattedPrompt, images, audio.lastOrNull()?.bytes, ordered)
        }

        fun formatGemma4MultimodalOrderedPrompt(
            request: ChatCompletionRequest,
            maxContextTokens: Int,
            persistentPrefixEndMessageIndex: Int? = request.persistentPrefixEndMessageIndex,
        ): FormattedOrderedMultimodalPrompt {
            val items = mutableListOf<OrderedMediaItem>()
            var pinEnd = -1
            // A local finalizer may narrow the executable tools without changing the rendered Layer-1 prefix.
            val renderRequest = if (maxContextTokens >= 32_768) {
                request.persistentPrefixTools?.let { request.copy(tools = it) } ?: request
            } else request
            val prompt = renderGemma4Prompt(
                renderRequest, maxContextTokens, sanitizeMediaMarkers = true,
                persistentPrefixEndMessageIndex = persistentPrefixEndMessageIndex,
                onPinEnd = { pinEnd = it },
            ) { message, isLastUser ->
                val start = items.size
                if (isLastUser) {
                    message.images.forEach { image ->
                        val bytes = try {
                            Base64.getDecoder().decode(image.base64Data)
                        } catch (e: IllegalArgumentException) {
                            throw IOException("Invalid camera frame '${image.frameId}'", e)
                        }
                        if (bytes.isEmpty()) throw IOException("Empty camera frame '${image.frameId}'")
                        items += OrderedMediaItem.fromBytes(OrderedMediaItem.IMAGE, bytes)
                    }
                }
                if (isLastUser || maxContextTokens >= 32_768) {
                    // Emit all chronological audio clips attached to this USER turn (pre-wake ring chunks + wake audio,
                    // or <32K compaction audio batch). In 4K, also carry current turn audio onto a trailing synthetic USER.
                    val directAudios = message.allAudios()
                    val audiosToEmit = if (directAudios.isNotEmpty()) {
                        directAudios
                    } else if (maxContextTokens < 32_768 && isLastUser && message.isSyntheticTurn &&
                        persistentPrefixEndMessageIndex != null && persistentPrefixEndMessageIndex in request.messages.indices
                    ) {
                        request.messages.subList(persistentPrefixEndMessageIndex + 1, request.messages.size)
                            .lastOrNull { it.role == ChatRole.USER && !it.isSyntheticTurn && !it.isStaticContext && !it.isFewShot }
                            ?.allAudios().orEmpty()
                    } else {
                        emptyList()
                    }
                    for (attachment in audiosToEmit) {
                        val bytes = decodeAudioAttachmentToPcm16k(attachment)?.takeIf { it.size % 2 == 0 }
                            ?: throw IOException("Invalid attached audio (${attachment.format})")
                        items += OrderedMediaItem.fromBytes(OrderedMediaItem.AUDIO, bytes)
                    }
                }
                items.size - start
            }
            // JDK UTF-8 uses '?' for an isolated surrogate; JNI uses U+FFFD. Normalize once for both transports.
            val validPrompt = UNPAIRED_SURROGATE.replace(prompt, "\uFFFD")
            val pinBytes = if (pinEnd >= 0) validPrompt.substring(0, pinEnd).toByteArray(Charsets.UTF_8).size else -1
            return FormattedOrderedMultimodalPrompt(validPrompt, items, pinBytes)
        }

        fun formatPromptForModel(
            request: ChatCompletionRequest,
            modelFileName: String?,
            maxContextTokens: Int = 4_096,
        ): String =
            if (isGemma4ModelFile(modelFileName)) {
                formatGemma4PromptWithTools(request, maxContextTokens = maxContextTokens)
            } else {
                formatChatMlPromptWithTools(request)
            }

        private fun keepHeadAndTail(text: String, maxChars: Int, foldHint: String = "...(中间状态已折叠)..."): String {
            if (text.length <= maxChars) return text
            val headLen = (maxChars * 4) / 10
            val tailLen = maxChars - headLen
            return text.take(headLen) + "\n$foldHint\n" + text.takeLast(tailLen)
        }

        private fun formatGemma4Value(elem: JsonElement, escapeKeys: Boolean = false): String = when (elem) {
            is JsonNull -> "null"
            is JsonPrimitive -> when {
                elem.isString -> "<|\"|>${elem.content}<|\"|>"
                elem.booleanOrNull != null -> if (elem.booleanOrNull == true) "true" else "false"
                else -> elem.content
            }
            is JsonArray -> elem.joinToString(prefix = "[", postfix = "]", separator = ",") {
                formatGemma4Value(it, escapeKeys)
            }
            is JsonObject -> elem.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
                val formattedKey = if (escapeKeys) "<|\"|>$k<|\"|>" else k
                "$formattedKey:${formatGemma4Value(v, escapeKeys)}"
            }
        }

        private val PARENTHETICAL_REGEX = Regex("（[^）]*）|\\([^)]*\\)")
        private val FUTURE_DAILY_WEATHER_PREFIX = Regex("^- 未来\\d+天逐日预报：")
        private val SNAPSHOT_DEVICE_ENTRY_REGEX = Regex("([^,\\[\\]]+)\\[([^\\]]+)\\]\\(([^)]*)\\)")
        private val PASSIVE_ENV_PROP_KEYS = setOf("temperature", "humidity", "pm25", "co2", "tvoc", "hcho")

        private fun compactSnapshotRoomLineForGemma4(line: String): String {
            var out = line
                .replace("在场=VACANT | ", "")
                .replace("在场=EMPTY | ", "")
            val listStart = out.indexOf('[')
            val listEnd = out.lastIndexOf(']')
            if (listStart < 0 || listEnd <= listStart) return out
            val prefix = out.substring(0, listStart + 1)
            val body = out.substring(listStart + 1, listEnd)
            val suffix = out.substring(listEnd)
            val compactedItems = ArrayList<String>()
            for (match in SNAPSHOT_DEVICE_ENTRY_REGEX.findAll(body)) {
                val name = match.groupValues[1].trim()
                val devId = match.groupValues[2].trim()
                val propsRaw = match.groupValues[3].trim()
                if (propsRaw.isEmpty()) {
                    // Omit empty-property passive accessories (e.g. toothbrush/IR with no live state) to save 4K tokens.
                    continue
                }
                if (propsRaw == "离线") {
                    compactedItems.add("$name(离线)")
                    continue
                }
                val propEntries = propsRaw.split('/').filter { it.isNotBlank() }
                val propKeys = propEntries.map { it.substringBefore('=').substringBefore('·').trim() }
                val isPureSensor = propKeys.isNotEmpty() && propKeys.all { it in PASSIVE_ENV_PROP_KEYS }
                if (isPureSensor) {
                    compactedItems.add("$name($propsRaw)")
                    continue
                }
                val isOff = propEntries.any { it.equals("on=false", ignoreCase = true) }
                val keptProps = if (isOff) {
                    propEntries.filter { entry ->
                        val k = entry.substringBefore('=').substringBefore('·').trim()
                        k == "on" || k in PASSIVE_ENV_PROP_KEYS
                    }
                } else {
                    propEntries.filterNot { entry ->
                        val k = entry.substringBefore('=').substringBefore('·').trim()
                        k == "mode" || k == "color_temp" || (k.startsWith("switch_") && entry.endsWith("=false", ignoreCase = true))
                    }
                }
                val renderedProps = keptProps.ifEmpty { propEntries }.joinToString("/")
                compactedItems.add("$name[$devId]($renderedProps)")
            }
            if (compactedItems.isEmpty() && body.isNotBlank()) return out
            return prefix + compactedItems.joinToString(", ") + suffix
        }

        private fun compactToolDescription(raw: String, maxChars: Int): String {
            val stripped = raw.replace(PARENTHETICAL_REGEX, "").trim()
            val firstClause = stripped.split('。', '；').firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val candidate = firstClause.ifEmpty { raw.trim() }
            return if (candidate.length <= maxChars) candidate else candidate.take(maxChars)
        }

        private fun extractXmlBlock(
            raw: String,
            tag: String,
            skipIfContains: String? = null,
            maxChars: Int,
        ): String? {
            val start = raw.indexOf("<$tag")
            if (start < 0) return null
            val endTag = "</$tag>"
            val end = raw.indexOf(endTag, start)
            if (end < 0) return null
            val block = raw.substring(start, end + endTag.length).trim()
            if (skipIfContains != null && block.contains(skipIfContains)) return null
            return if (block.length <= maxChars) block else block.take(maxChars - endTag.length - 1).trimEnd() + "\n$endTag"
        }

        private fun compactLocalGemma4SystemPrompt(rawSys: String): String {
            if (rawSys.length <= 1_400) return rawSys
            val sb = StringBuilder(1_050)
            val charter = extractXmlBlock(rawSys, "system_charter", maxChars = 2_200)
            if (charter != null) {
                // Preserve the caller's actual permissions, speech policy and actuation rules on small devices.
                sb.appendLine(charter)
            } else {
                sb.appendLine("你是 Miloco 本地家庭管家，用自然简短的第一人称中文回复住户：")
                sb.appendLine("1. 严格依据「当前全屋实时快照」区分室内各房间温湿度与「室外天气」，绝不混淆或编造数据。")
                sb.appendLine("2. 仅「当前已开启设备(on=true)」或明确运行中的家电算开启；温湿度计等传感器、离线与未标 on=true 的厨电不算开启。")
                sb.appendLine("3. 纯状态查询或近期天气直接答，不调 query_world_state/finish_turn；查其他城市或更远预报可调 get_weather；控设备/查画面/设提醒/记家规须真实调工具。")
                sb.appendLine("4. 若发现疑似烟火/燃气/漏水/闯入/跌倒险情，先调 inspect_camera 核实，高度疑似须调 notify_owner(severity='INFERRED_EMERGENCY')，严禁静默忽略。")
            }

            val cameraLines = rawSys.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("camera ") }
                .take(4)
                .joinToString("\n")
                .take(200)
            if (cameraLines.isNotBlank()) {
                sb.appendLine("<cameras>\n$cameraLines\n</cameras>")
            }
            extractXmlBlock(rawSys, "manual_scenes", maxChars = 150)?.let { sb.appendLine(it) }
            extractXmlBlock(rawSys, "family_profiles", maxChars = 200)?.let { sb.appendLine(it) }
            extractXmlBlock(rawSys, "pinned_directives", skipIfContains = "暂无住户显式置顶交代", maxChars = 180)?.let { sb.appendLine(it) }
            extractXmlBlock(rawSys, "taboos_and_lessons", skipIfContains = "暂无人工接管红线禁令", maxChars = 180)?.let { sb.appendLine(it) }
            extractXmlBlock(rawSys, "established_routines", skipIfContains = "暂无已确认日常默契", maxChars = 140)?.let { sb.appendLine(it) }
            val compact = sb.toString().trim()
            return if (charter != null) compact else compact.take(1_150)
        }

        private fun compactPriorUserTurnForGemma4(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length <= 180 && !trimmed.contains("当前全屋实时快照") && !trimmed.contains("未来48小时")) {
                return trimmed
            }
            val lines = trimmed.lines()
            val header = lines.firstOrNull { it.startsWith("【") }?.trim()
            val directMarkerIdx = lines.indexOfFirst { it.startsWith("住户直接对话请求") }
            if (directMarkerIdx >= 0 && directMarkerIdx + 1 < lines.size) {
                val utterance = lines.subList(directMarkerIdx + 1, lines.size)
                    .joinToString(" ") { it.trim() }
                    .trim()
                if (utterance.isNotEmpty()) {
                    val prefix = if (header != null) "$header\n" else ""
                    return "${prefix}住户对话: ${utterance.take(140)}".take(180)
                }
            }
            val chatLine = lines.firstOrNull { it.trimStart().startsWith("住户对话:") }?.trim()
            if (chatLine != null) {
                val prefix = if (header != null) "$header\n" else ""
                return "$prefix$chatLine".take(180)
            }
            val kept = ArrayList<String>(4)
            if (header != null) kept.add(header)
            var skippingSection = false
            for (line in lines) {
                val t = line.trim()
                if (t.isEmpty() || t == header) continue
                if (t.startsWith("当前全屋实时快照") ||
                    t.startsWith("当前房间实时快照") ||
                    t.startsWith("当前已开启设备") ||
                    t.startsWith("当前已开启可控设备") ||
                    t.startsWith("当前管家情景认知板") ||
                    t.startsWith("- 室外天气") ||
                    t.startsWith("- 未来48小时") ||
                    FUTURE_DAILY_WEATHER_PREFIX.containsMatchIn(t)
                ) {
                    skippingSection = true
                    continue
                }
                if (t.startsWith("本次新增事件") || t.startsWith("新增事件") || t.startsWith("视觉记录") || t.startsWith("命中") || t.startsWith("到点")) {
                    skippingSection = false
                }
                if (!skippingSection) {
                    kept.add(t)
                    if (kept.size >= 3) break
                }
            }
            return kept.joinToString("\n").ifBlank { trimmed.take(160) }.take(180)
        }

        private fun compactCurrentUserTurnForGemma4(raw: String): String {
            val lines = raw.lines()
            val out = ArrayList<String>(lines.size)
            var inSituationNotes = false
            var inSnapshot = false
            val bufferedNotes = ArrayList<String>()

            fun flushSituationNotes() {
                if (bufferedNotes.isNotEmpty()) {
                    out.addAll(bufferedNotes.takeLast(2).map { it.take(68) })
                    bufferedNotes.clear()
                }
                inSituationNotes = false
            }

            for (line in lines) {
                val trimmed = line.trimStart()
                if (inSituationNotes) {
                    if (trimmed.startsWith("* (")) {
                        bufferedNotes.add(line)
                        continue
                    } else {
                        flushSituationNotes()
                    }
                }
                if (inSnapshot && !trimmed.startsWith("- ")) {
                    inSnapshot = false
                }
                when {
                    trimmed.startsWith("当前全屋实时快照") || trimmed.startsWith("当前房间实时快照") -> {
                        out.add(line)
                        inSnapshot = true
                    }
                    inSnapshot && trimmed.startsWith("- ") && trimmed.contains(" | [") -> {
                        out.add(compactSnapshotRoomLineForGemma4(line))
                    }
                    trimmed.startsWith("- 近期吸收的家庭对话脉络") -> {
                        out.add(line)
                        inSituationNotes = true
                    }
                    trimmed.startsWith("- 未来48小时逐时预报：") -> {
                        val prefix = "- 未来48小时逐时预报："
                        val items = trimmed.removePrefix(prefix).split(' ').filter { it.isNotBlank() }.take(6)
                        if (items.isNotEmpty()) {
                            out.add("- 未来6小时逐时预报：${items.joinToString(" ")}")
                        }
                    }
                    FUTURE_DAILY_WEATHER_PREFIX.containsMatchIn(trimmed) -> {
                        val colonIdx = trimmed.indexOf('：')
                        val items = trimmed.substring(colonIdx + 1).split('；').filter { it.isNotBlank() }.take(3)
                        if (items.isNotEmpty()) {
                            out.add("- 未来${items.size}天预报：${items.joinToString("；")}")
                        }
                    }
                    trimmed.startsWith("住户直接对话请求（") && (trimmed.endsWith("):") || trimmed.endsWith("）:")) -> {
                        out.add("住户直接对话请求:")
                    }
                    else -> out.add(line)
                }
            }
            flushSituationNotes()
            val compacted = out.joinToString("\n")
            val hint = "...(部分中间房间快照因上下文长度折叠，如需查询未列房间可调用 query_world_state)..."
            return keepHeadAndTail(compacted, 3_600, hint)
        }

        private fun formatGemma4SchemaProperties(
            props: JsonObject,
            includeDescriptions: Boolean = true,
        ): String =
            props.entries.sortedBy { it.key }.joinToString(",") { (propName, propVal) ->
                val obj = propVal as? JsonObject
                if (obj == null) {
                    "$propName:{type:<|\"|>STRING<|\"|>}"
                } else {
                    val parts = ArrayList<String>()
                    val typeElement = obj["type"]
                    val unionTypes = (typeElement as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.uppercase() }
                        ?.takeIf { it.isNotEmpty() }
                    val rawType = unionTypes?.joinToString("|")
                        ?: typeElement?.jsonPrimitive?.contentOrNull?.uppercase()
                        ?: "STRING"
                    if (includeDescriptions || unionTypes != null) {
                        obj["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { desc ->
                            parts.add("description:<|\"|>$desc<|\"|>")
                        }
                    }
                    if (rawType == "STRING") {
                        (obj["enum"] as? JsonArray)?.let { arr ->
                            parts.add("enum:${formatGemma4Value(arr, escapeKeys = true)}")
                        }
                    } else if (rawType == "OBJECT") {
                        (obj["properties"] as? JsonObject)?.let { nestedProps ->
                            parts.add("properties:{${formatGemma4SchemaProperties(nestedProps, includeDescriptions)}}")
                        }
                        (obj["required"] as? JsonArray)?.let { reqArr ->
                            parts.add("required:${formatGemma4Value(reqArr, escapeKeys = true)}")
                        }
                    } else if (rawType == "ARRAY") {
                        (obj["items"] as? JsonObject)?.let { itemObj ->
                            val itemType = itemObj["type"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "STRING"
                            parts.add("items:{type:<|\"|>$itemType<|\"|>}")
                        }
                    }
                    parts.add("type:<|\"|>$rawType<|\"|>")
                    "$propName:{${parts.joinToString(",")}}"
                }
            }

        fun formatGemma4ToolDeclarations(
            request: ChatCompletionRequest,
            compact: Boolean = request.tools.size > 4,
        ): String = buildString {
            for (t in request.tools) {
                val desc = if (compact) compactToolDescription(t.description, 14) else t.description
                append("<|tool>declaration:").append(t.name).append("{description:<|\"|>")
                    .append(desc).append("<|\"|>")
                val params = t.parametersSchema
                if (params.isNotEmpty()) {
                    append(",parameters:{")
                    val pParts = ArrayList<String>()
                    (params["properties"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { props ->
                        pParts.add("properties:{${formatGemma4SchemaProperties(props, includeDescriptions = !compact)}}")
                    }
                    (params["required"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { reqs ->
                        pParts.add("required:${formatGemma4Value(reqs, escapeKeys = true)}")
                    }
                    val pType = params["type"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "OBJECT"
                    pParts.add("type:<|\"|>$pType<|\"|>")
                    append(pParts.joinToString(","))
                    append("}")
                }
                append("}<tool|>")
            }
        }

        private const val LOCAL_GROUNDING_ADDENDUM =
            "补充规范：严格依据「当前全屋实时快照」区分各室内房间温湿度与「室外天气」；仅「当前已开启设备(on=true)」或明确运行中的家电算开启，温湿度计等传感器、离线设备及未标 on=true 的厨电不算开启。"

        /**
         * Formats a canonical Google Gemma 4 prompt (`<|turn>system`, `<|tool>declaration:...<tool|>`,
         * `<|turn>user`, `<|turn>model`, `<|tool_call>call:...<tool_call|>`, `<|tool_response>...<tool_response|>`).
         *
         * Adapts cleanly to the active native context window:
         * - **Large context (`>= 32K`, e.g. 128K on flagship Snapdragon NPU / CUDA)**: preserves the full
         *   Three-Layer Sandwich prefix (full system charter, full 16 tool declarations, and append-only prior
         *   session turns without sliding-window truncation) so `seq_id = 1` Prefix KV-Cache hits 95%+ across turns!
         * - **Compact fallback (`< 32K`, e.g. 4K on low-RAM devices)**: compacts system prompt, tool schemas,
         *   prior turns, snapshot & weather to stay strictly inside `max_prompt = 3,768` without C++ middle-chopping.
         */
        fun formatGemma4PromptWithTools(
            request: ChatCompletionRequest,
            maxContextTokens: Int = 4_096,
            lastUserMediaMarkerCount: Int = 0,
        ): String = renderGemma4Prompt(request, maxContextTokens, lastUserMediaMarkerCount > 0) { _, last ->
            if (last) lastUserMediaMarkerCount else 0
        }

        private fun renderGemma4Prompt(
            request: ChatCompletionRequest,
            maxContextTokens: Int,
            sanitizeMediaMarkers: Boolean,
            persistentPrefixEndMessageIndex: Int? = null,
            onPinEnd: ((Int) -> Unit)? = null,
            userMediaCount: (ChatMessage, Boolean) -> Int,
        ): String = buildString {
            fun cleanText(s: String): String =
                if (sanitizeMediaMarkers && MTMD_MEDIA_MARKER in s) s.replace(MTMD_MEDIA_MARKER, "[media]") else s

            val largeContext = maxContextTokens >= 32_768
            val enableThinking = request.reasoningEffort.lowercase() !in setOf("low", "none", "disabled")
            val rawSysText = buildString {
                val baseSys = request.messages.filter { it.role == ChatRole.SYSTEM }
                    .joinToString("\n\n") { cleanText(it.content) }
                append(baseSys)
                if (!largeContext) {
                    val staticAnchorText = request.messages
                        .filter { it.isStaticContext && it.role == ChatRole.USER }
                        .joinToString("\n\n") { cleanText(it.content) }
                    if (staticAnchorText.isNotBlank()) {
                        if (isNotEmpty()) append("\n\n")
                        append(staticAnchorText)
                    }
                }
            }
            val sysText = if (largeContext) {
                val trimmed = rawSysText.trim()
                if (trimmed.length > 1_400 && !trimmed.contains("当前已开启设备(on=true)")) {
                    "$trimmed\n\n$LOCAL_GROUNDING_ADDENDUM"
                } else {
                    trimmed
                }
            } else {
                compactLocalGemma4SystemPrompt(rawSysText)
            }
            append("<|turn>system\n")
            if (enableThinking) {
                append("<|think|>\n")
            }
            append(sysText)
            if (request.tools.isNotEmpty()) {
                append(cleanText(formatGemma4ToolDeclarations(request, compact = !largeContext && request.tools.size > 4)))
            }
            append("<turn|>\n")

            val indexed = request.messages.withIndex()
            val lastSystemIndex = indexed.lastOrNull { it.value.role == ChatRole.SYSTEM }?.index
            val currentResident = indexed.lastOrNull { (_, m) ->
                m.role == ChatRole.USER && !m.isFewShot && !m.isStaticContext && !m.isSyntheticTurn
            }
            val explicitPin = persistentPrefixEndMessageIndex
            // Only pin a closed, persistent turn. A repartitioned or malformed request must never pin live state.
            var maxRenderedIndex = lastSystemIndex ?: -1
            fun recordBoundary(messageIndex: Int) {
                if (largeContext && explicitPin == messageIndex && maxRenderedIndex <= messageIndex &&
                    currentResident != null && messageIndex < currentResident.index
                ) onPinEnd?.invoke(length)
            }
            lastSystemIndex?.let { recordBoundary(it) }
            val (staticPrefix, historyAndTurn) = indexed
                .filter { it.value.role != ChatRole.SYSTEM }
                .partition { it.value.isFewShot || it.value.isStaticContext }
            val nonSystemTail = if (largeContext && explicitPin != null) {
                // The assembler owns compaction. Sliding this prefix would invalidate all subsequent audio KV.
                staticPrefix + historyAndTurn
            } else if (largeContext) {
                // Reserve the complete static Layer-1 prefix (Few-Shots + House Context Anchor) before budgeting the tail.
                val staticPrefixChars = staticPrefix.sumOf { (_, m) ->
                    m.content.length + m.toolName.orEmpty().length + 64 +
                        m.toolCalls.sumOf { it.name.length + it.argumentsJson.length + 48 }
                }
                val prefixEstTokens = ((length + staticPrefixChars) * 5) / 7 + 64
                val remainingTokens = (maxContextTokens - prefixEstTokens - 2_048).coerceAtLeast(2_048)
                val maxHistoryChars = (remainingTokens * 7) / 5
                var accChars = 0
                val keptRev = ArrayList<IndexedValue<ChatMessage>>(historyAndTurn.size)
                for (i in historyAndTurn.indices.reversed()) {
                    val m = historyAndTurn[i].value
                    val est = m.content.length + m.toolCalls.sumOf { it.argumentsJson.length + 32 } + 24
                    if (keptRev.isNotEmpty() && accChars + est > maxHistoryChars) break
                    keptRev.add(historyAndTurn[i])
                    accChars += est
                }
                staticPrefix + keptRev.asReversed()
            } else if (request.profile == com.miloco.core.domain.InferenceCallProfile.DREAMING_BATCH) {
                // Compaction/dreaming batches on compact 4K devices must retain all batch messages
                // rather than silently slicing history down to the last 2 turns before deleting SQLite rows.
                historyAndTurn
            } else {
                // Compact 4K mode omits Few-Shots and folds static house context into SYSTEM above.
                val lastUserGlobalIdx = historyAndTurn.indexOfLast { it.value.role == ChatRole.USER }
                if (lastUserGlobalIdx >= 0) {
                    val prior = historyAndTurn.subList(0, lastUserGlobalIdx).takeLast(2)
                    val current = historyAndTurn.subList(lastUserGlobalIdx, historyAndTurn.size).let { slice ->
                        if (slice.size > 9) listOf(slice.first()) + slice.takeLast(8) else slice
                    }
                    prior + current
                } else {
                    historyAndTurn.takeLast(4)
                }
            }
            // Render messages matching Google's official Gemma 4 E4B Jinja chat template:
            // An ASSISTANT message with tool_calls, its consecutive TOOL responses, and any following ASSISTANT
            // continuation all stay inside ONE `<|turn>model\n...<turn|>\n` turn so intra-turn tool loops align
            // token-for-token with Gemma 4 training & maximize `seq_id = 0` live KV-cache reuse!
            val lastUserIdx = nonSystemTail.indexOfLast { it.value.role == ChatRole.USER }
            var inOpenModelTurn = false
            var endedWithToolResponse = false
            var idx = 0
            while (idx < nonSystemTail.size) {
                val (sourceIndex, m) = nonSystemTail[idx]
                maxRenderedIndex = maxOf(maxRenderedIndex, sourceIndex)
                when (m.role) {
                    ChatRole.USER -> {
                        if (inOpenModelTurn) {
                            append("<turn|>\n")
                            inOpenModelTurn = false
                        }
                        if (largeContext && explicitPin == null && idx == lastUserIdx && !m.isSyntheticTurn &&
                            !m.isFewShot && !m.isStaticContext && nonSystemTail.getOrNull(idx - 1)?.value?.role != ChatRole.TOOL
                        ) onPinEnd?.invoke(length)
                        val safeContent = cleanText(m.content)
                        val rendered = if (largeContext || request.profile == com.miloco.core.domain.InferenceCallProfile.DREAMING_BATCH) {
                            if (idx == lastUserIdx) keepHeadAndTail(safeContent, 32_000) else safeContent
                        } else if (idx == lastUserIdx) {
                            compactCurrentUserTurnForGemma4(safeContent)
                        } else {
                            compactPriorUserTurnForGemma4(safeContent).take(120)
                        }
                        append("<|turn>user\n")
                        append(rendered)
                        repeat(userMediaCount(m, idx == lastUserIdx)) {
                            append('\n').append(MTMD_MEDIA_MARKER)
                        }
                        append("<turn|>\n")
                        recordBoundary(sourceIndex)
                        endedWithToolResponse = false
                        idx += 1
                    }
                    ChatRole.ASSISTANT -> {
                        if (!inOpenModelTurn) {
                            append("<|turn>model\n")
                            inOpenModelTurn = true
                        }
                        val thought = m.reasoningContent
                        if (idx > lastUserIdx && enableThinking && !thought.isNullOrBlank()) {
                            append("<|channel>thought\n").append(cleanText(thought)).append("\n<channel|>")
                        }
                        for (tc in m.toolCalls) {
                            val argsObj = runCatching {
                                IsolatedInferenceProtocol.json.parseToJsonElement(cleanText(tc.argumentsJson)).jsonObject
                            }.getOrNull()
                            append("<|tool_call>call:").append(cleanText(tc.name))
                            if (argsObj != null) {
                                append(cleanText(formatGemma4Value(argsObj, escapeKeys = false)))
                            } else {
                                append("{}")
                            }
                            append("<tool_call|>")
                        }
                        if (m.content.isNotBlank()) {
                            val safeAssistant = cleanText(m.content)
                            val text = if (!largeContext && idx < lastUserIdx) safeAssistant.take(120) else safeAssistant
                            append(text)
                        }
                        // Forward-scan consecutive TOOL responses belonging to this model turn
                        var nextIdx = idx + 1
                        var emittedToolResp = false
                        while (nextIdx < nonSystemTail.size && nonSystemTail[nextIdx].value.role == ChatRole.TOOL) {
                            val (toolIndex, tm) = nonSystemTail[nextIdx]
                            maxRenderedIndex = maxOf(maxRenderedIndex, toolIndex)
                            val resolvedFn = tm.toolName?.takeIf { it.isNotBlank() }
                                ?: tm.toolCallId?.let { cid -> m.toolCalls.firstOrNull { it.id == cid }?.name }
                                ?: m.toolCalls.firstOrNull()?.name
                                ?: "tool"
                            val content = keepHeadAndTail(cleanText(tm.content), if (largeContext) 8_000 else 480)
                            val parsedObj = runCatching {
                                IsolatedInferenceProtocol.json.parseToJsonElement(content).jsonObject
                            }.getOrNull()
                            append("<|tool_response>response:").append(cleanText(resolvedFn))
                            if (parsedObj != null) {
                                append(cleanText(formatGemma4Value(parsedObj, escapeKeys = false)))
                            } else {
                                append("{value:<|\"|>").append(content).append("<|\"|>}")
                            }
                            append("<tool_response|>")
                            emittedToolResp = true
                            nextIdx += 1
                        }
                        val nextNonToolRole = nonSystemTail.getOrNull(nextIdx)?.value?.role
                        val continuesIntoAssistant = nextNonToolRole == ChatRole.ASSISTANT
                        val waitingForContinuation = emittedToolResp && m.content.isBlank() && nextIdx == nonSystemTail.size
                        if (!continuesIntoAssistant && !waitingForContinuation) {
                            append("<turn|>\n")
                            inOpenModelTurn = false
                            recordBoundary(nonSystemTail[nextIdx - 1].index)
                        }
                        endedWithToolResponse = waitingForContinuation
                        idx = nextIdx
                    }
                    ChatRole.TOOL -> {
                        // Orphan TOOL message (e.g., if prior ASSISTANT was trimmed in compact mode)
                        if (!inOpenModelTurn) {
                            append("<|turn>model\n")
                            inOpenModelTurn = true
                        }
                        val fnName = cleanText(m.toolName?.takeIf { it.isNotBlank() } ?: "tool")
                        val content = keepHeadAndTail(cleanText(m.content), if (largeContext) 8_000 else 480)
                        val parsedObj = runCatching {
                            IsolatedInferenceProtocol.json.parseToJsonElement(content).jsonObject
                        }.getOrNull()
                        append("<|tool_response>response:").append(fnName)
                        if (parsedObj != null) {
                            append(cleanText(formatGemma4Value(parsedObj, escapeKeys = false)))
                        } else {
                            append("{value:<|\"|>").append(content).append("<|\"|>}")
                        }
                        append("<tool_response|>")
                        val isLast = idx == nonSystemTail.lastIndex
                        if (!isLast && nonSystemTail[idx + 1].value.role == ChatRole.USER) {
                            append("<turn|>\n")
                            inOpenModelTurn = false
                            endedWithToolResponse = false
                            recordBoundary(sourceIndex)
                        } else {
                            endedWithToolResponse = isLast
                        }
                        idx += 1
                    }
                    ChatRole.SYSTEM -> idx += 1
                }
            }
            if (endedWithToolResponse && inOpenModelTurn) {
                if (enableThinking) {
                    append("<|channel>thought\n")
                }
            } else {
                if (inOpenModelTurn) append("<turn|>\n")
                append("<|turn>model\n")
            }
        }

        fun formatChatMlPromptWithTools(request: ChatCompletionRequest): String = buildString {
            val sysText = buildString {
                val base = request.messages.filter { it.role == ChatRole.SYSTEM }.joinToString("\n\n") { it.content }
                append(base)
                val anchor = request.messages.filter { it.isStaticContext && it.role == ChatRole.USER }
                    .joinToString("\n\n") { it.content }
                if (anchor.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(anchor)
                }
            }.take(4_500)
            append("<|im_start|>system\n")
            append(sysText)
            if (request.tools.isNotEmpty()) {
                append("\n\n# Tools\nYou may call one or more functions to assist with the user query.\n")
                append("You are provided with function signatures within <tools></tools> XML tags:\n<tools>\n")
                for (t in request.tools) {
                    val toolJson = buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", t.name)
                                put("description", t.description)
                                put("parameters", t.parametersSchema)
                            },
                        )
                    }
                    append(toolJson.toString()).append('\n')
                }
                append("</tools>\n\nFor each function call, return a json object with function name and arguments within <tool_call></tool_call> XML tags:\n")
                append("<tool_call>\n{\"name\": \"<function-name>\", \"arguments\": {}}\n</tool_call>")
            }
            append("<|im_end|>\n")

            val nonSystemTail = request.messages.filter { it.role != ChatRole.SYSTEM && !it.isFewShot && !it.isStaticContext }.takeLast(8)
            val lastUserIdx = nonSystemTail.indexOfLast { it.role == ChatRole.USER }
            for ((idx, m) in nonSystemTail.withIndex()) {
                when (m.role) {
                    ChatRole.USER -> {
                        // Give the latest active user turn a generous 4,800-char budget so 33-device house snapshots
                        // never lose middle rooms; if a giant home still folds, explicitly inform the model!
                        val budget = if (idx == lastUserIdx) 4_800 else 1_600
                        val hint = "...(部分中间房间快照因上下文长度折叠，如需查询未列房间可调用 query_world_state)..."
                        append("<|im_start|>user\n").append(keepHeadAndTail(m.content, budget, hint)).append("<|im_end|>\n")
                    }
                    ChatRole.ASSISTANT -> {
                        append("<|im_start|>assistant\n")
                        if (m.content.isNotBlank()) append(m.content).append('\n')
                        for (tc in m.toolCalls) {
                            append("<tool_call>\n{\"name\":\"").append(tc.name)
                                .append("\",\"arguments\":").append(tc.argumentsJson)
                                .append("}\n</tool_call>\n")
                        }
                        append("<|im_end|>\n")
                    }
                    ChatRole.TOOL -> append("<|im_start|>user\n<tool_response>\n")
                        .append(keepHeadAndTail(m.content, 1_200))
                        .append("\n</tool_response><|im_end|>\n")
                    ChatRole.SYSTEM -> Unit
                }
            }
            append("<|im_start|>assistant\n")
            // Honor reasoningEffort="low"/"none" on local thinking GGUF models by pre-closing empty <think> block!
            if (request.reasoningEffort.lowercase() in setOf("low", "none", "disabled")) {
                append("<think>\n</think>\n")
            }
        }

        private fun normalizePrefilledGemmaThought(rawText: String): String {
            val closeIdx = rawText.indexOf("<channel|>")
            if (closeIdx >= 0) {
                val openIdx = rawText.indexOf("<|channel>thought")
                if (openIdx < 0 || closeIdx < openIdx) {
                    return "<|channel>thought\n$rawText"
                }
            }
            return rawText
        }

        fun extractThinkBlock(rawText: String): String? {
            val parts = ArrayList<String>()
            var rem = normalizePrefilledGemmaThought(rawText)
            THINK_BLOCK_REGEX.findAll(rem).forEach { m ->
                m.value.removePrefix("<think>").removeSuffix("</think>").trim()
                    .takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            }
            rem = THINK_BLOCK_REGEX.replace(rem, "")
            UNCLOSED_THINK_REGEX.find(rem)?.let { m ->
                m.value.removePrefix("<think>").trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
                rem = UNCLOSED_THINK_REGEX.replace(rem, "")
            }
            GEMMA4_THOUGHT_REGEX.findAll(rem).forEach { m ->
                m.groupValues[1].trim()
                    .takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            }
            rem = GEMMA4_THOUGHT_REGEX.replace(rem, "")
            UNCLOSED_GEMMA4_THOUGHT_REGEX.find(rem)?.let { m ->
                m.groupValues[1].trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            }
            return parts.joinToString("\n").takeIf { it.isNotEmpty() }
        }

        /**
         * Unified local tool-call output parser supporting:
         * 1. Google Gemma 4 native `<|tool_call>call:fn{key:<|"|>val<|"|>,num:24,flag:true}<tool_call|>`
         * 2. ChatML JSON `<tool_call>{"name":"fn","arguments":{...}}</tool_call>`
         * 3. Qwen3.5 / LFM3 / MiniCPM5 XML `<tool_call><function=fn><parameter=k>v</parameter></function></tool_call>`
         */
        fun parseLocalToolOutput(rawText: String): Pair<String, List<ChatToolCall>> =
            parseChatMlToolOutput(rawText)

        fun parseChatMlToolOutput(rawText: String): Pair<String, List<ChatToolCall>> {
            // Strip BOTH closed AND truncated/unclosed thinking blocks (including prefilled `<|channel>thought\n`
            // continuations where JNI returns only newly generated tokens ending in `<channel|>`) so reasoning
            // never leaks into user replies or triggers executable tool calls!
            var withoutThink = THINK_BLOCK_REGEX.replace(normalizePrefilledGemmaThought(rawText), "")
            withoutThink = UNCLOSED_THINK_REGEX.replace(withoutThink, "")
            withoutThink = GEMMA4_THOUGHT_REGEX.replace(withoutThink, "")
            withoutThink = UNCLOSED_GEMMA4_THOUGHT_REGEX.replace(withoutThink, "").trim()
            val calls = ArrayList<ChatToolCall>()

            // 1. Parse native Google Gemma 4 `<|tool_call>call:fn{...}<tool_call|>` blocks
            for (match in GEMMA4_TOOL_CALL_REGEX.findAll(withoutThink)) {
                val fnName = match.groupValues[1].trim()
                val rawArgs = match.groupValues[2].trim()
                if (fnName.isEmpty()) continue
                // Reject malformed arguments instead of fabricating `{}` and dispatching a broken call!
                val parsed = Gemma4ArgParser(rawArgs).parseObjectOrNull() ?: continue
                val callId = "local_call_${localToolCallCounter.incrementAndGet()}"
                calls.add(ChatToolCall(id = callId, name = fnName, argumentsJson = parsed.toString()))
            }

            // 2. Parse ChatML JSON & XML `<tool_call>...</tool_call>` blocks
            for (match in TOOL_CALL_WRAPPER_REGEX.findAll(withoutThink)) {
                val inner = match.groupValues[1].trim()
                if (inner.startsWith("{")) {
                    val parsed = runCatching { IsolatedInferenceProtocol.json.parseToJsonElement(inner).jsonObject }.getOrNull()
                        ?: continue
                    val fnName = parsed["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (fnName.isEmpty()) continue
                    val argsElem = parsed["arguments"]
                    val argsStr = when (argsElem) {
                        is JsonObject -> argsElem.toString()
                        else -> argsElem?.jsonPrimitive?.contentOrNull ?: "{}"
                    }
                    val callId = "local_call_${localToolCallCounter.incrementAndGet()}"
                    calls.add(ChatToolCall(id = callId, name = fnName, argumentsJson = argsStr))
                } else {
                    val fnMatch = XML_FUNC_REGEX.find(inner) ?: continue
                    val fnName = fnMatch.groupValues[1].trim()
                    if (fnName.isEmpty()) continue
                    val paramsBody = fnMatch.groupValues[2]
                    val argsObj = buildJsonObject {
                        for (pm in XML_PARAM_REGEX.findAll(paramsBody)) {
                            val k = pm.groupValues[1].trim()
                            val rawVal = pm.groupValues[2].trim()
                            if (k.isEmpty()) continue
                            val parsedElem = runCatching { IsolatedInferenceProtocol.json.parseToJsonElement(rawVal) }.getOrNull()
                            if (parsedElem != null && (rawVal == "true" || rawVal == "false" || rawVal.toDoubleOrNull() != null || rawVal.startsWith("{") || rawVal.startsWith("["))) {
                                put(k, parsedElem)
                            } else {
                                put(k, JsonPrimitive(rawVal))
                            }
                        }
                    }
                    val callId = "local_call_${localToolCallCounter.incrementAndGet()}"
                    calls.add(ChatToolCall(id = callId, name = fnName, argumentsJson = argsObj.toString()))
                }
            }

            val cleanedText = TOOL_CALL_WRAPPER_REGEX.replace(
                GEMMA4_TOOL_CALL_REGEX.replace(withoutThink, ""),
                "",
            )
                .replace("<turn|>", "")
                .replace("<|im_end|>", "")
                .replace("<|endoftext|>", "")
                .trim()
            return cleanedText to calls
        }

        /**
         * Recursive-descent parser for Gemma 4 structured tool-call arguments:
         * `{device_id:<|"|>light_living<|"|>,brightness:80,power:true,tags:[<|"|>a<|"|>,<|"|>b<|"|>],meta:{k:1}}`
         * Accepts bare keys, `<|"|>...<|"|>`, `"..."`, and `'...'` keys, matching `llama.cpp/common/parsers/gemma4.cpp`.
         */
        internal class Gemma4ArgParser(private val src: String) {
            private var pos = 0

            fun parseObjectOrNull(): JsonObject? = runCatching {
                skipWs()
                parseDict()
            }.getOrNull()

            private fun skipWs() {
                while (pos < src.length && src[pos].isWhitespace()) pos++
            }

            private fun startsWithAt(lit: String): Boolean = src.startsWith(lit, pos)

            private fun parseDict(): JsonObject {
                skipWs()
                require(pos < src.length && src[pos] == '{') { "Expected '{'" }
                pos++
                val map = LinkedHashMap<String, JsonElement>()
                skipWs()
                if (pos < src.length && src[pos] == '}') {
                    pos++
                    return JsonObject(map)
                }
                while (pos < src.length) {
                    skipWs()
                    val key = parseKey()
                    skipWs()
                    require(pos < src.length && src[pos] == ':') { "Expected ':' after key '$key'" }
                    pos++
                    skipWs()
                    val value = parseValue()
                    map[key] = value
                    skipWs()
                    if (pos < src.length && src[pos] == ',') {
                        pos++
                        continue
                    }
                    if (pos < src.length && src[pos] == '}') {
                        pos++
                        break
                    }
                    error("Expected ',' or '}' in Gemma 4 dict at $pos")
                }
                return JsonObject(map)
            }

            private fun parseArray(): JsonArray {
                skipWs()
                require(pos < src.length && src[pos] == '[') { "Expected '['" }
                pos++
                val items = ArrayList<JsonElement>()
                skipWs()
                if (pos < src.length && src[pos] == ']') {
                    pos++
                    return JsonArray(items)
                }
                while (pos < src.length) {
                    skipWs()
                    items.add(parseValue())
                    skipWs()
                    if (pos < src.length && src[pos] == ',') {
                        pos++
                        continue
                    }
                    if (pos < src.length && src[pos] == ']') {
                        pos++
                        break
                    }
                    error("Expected ',' or ']' in Gemma 4 array at $pos")
                }
                return JsonArray(items)
            }

            private fun parseKey(): String {
                skipWs()
                return when {
                    startsWithAt(STR_DELIM) -> parseGemma4String()
                    pos < src.length && src[pos] == '"' -> parseQuotedString('"')
                    pos < src.length && src[pos] == '\'' -> parseQuotedString('\'')
                    else -> {
                        val start = pos
                        while (pos < src.length && src[pos] != ':' && src[pos] != '}' && !src[pos].isWhitespace()) {
                            pos++
                        }
                        require(pos > start) { "Empty key at $pos" }
                        src.substring(start, pos)
                    }
                }
            }

            private fun parseValue(): JsonElement {
                skipWs()
                if (pos >= src.length) return JsonNull
                return when {
                    startsWithAt(STR_DELIM) -> JsonPrimitive(parseGemma4String())
                    src[pos] == '{' -> parseDict()
                    src[pos] == '[' -> parseArray()
                    src[pos] == '"' -> JsonPrimitive(parseQuotedString('"'))
                    src[pos] == '\'' -> JsonPrimitive(parseQuotedString('\''))
                    startsWithWord("true") -> {
                        pos += 4
                        JsonPrimitive(true)
                    }
                    startsWithWord("false") -> {
                        pos += 5
                        JsonPrimitive(false)
                    }
                    startsWithWord("null") -> {
                        pos += 4
                        JsonNull
                    }
                    else -> parseNumberOrRaw()
                }
            }

            private fun startsWithWord(word: String): Boolean {
                if (!src.startsWith(word, pos)) return false
                val end = pos + word.length
                return end >= src.length || src[end] in setOf(',', '}', ']', ' ', '\t', '\n', '\r')
            }

            private fun parseGemma4String(): String {
                require(startsWithAt(STR_DELIM)) { "Expected Gemma 4 string delimiter" }
                pos += STR_DELIM.length
                val endIdx = src.indexOf(STR_DELIM, pos)
                if (endIdx < 0) {
                    val rest = src.substring(pos)
                    pos = src.length
                    return rest
                }
                val content = src.substring(pos, endIdx)
                pos = endIdx + STR_DELIM.length
                return content
            }

            private fun parseQuotedString(quote: Char): String {
                pos++ // skip opening quote
                val sb = StringBuilder()
                while (pos < src.length) {
                    val ch = src[pos++]
                    if (ch == quote) break
                    if (ch == '\\' && pos < src.length) {
                        when (val esc = src[pos++]) {
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            '\\', '"', '\'' -> sb.append(esc)
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(ch)
                    }
                }
                return sb.toString()
            }

            private fun parseNumberOrRaw(): JsonElement {
                val start = pos
                while (pos < src.length && src[pos] !in setOf(',', '}', ']') && !src[pos].isWhitespace()) {
                    pos++
                }
                val token = src.substring(start, pos).trim()
                token.toLongOrNull()?.let { return JsonPrimitive(it) }
                token.toDoubleOrNull()?.let { return JsonPrimitive(it) }
                return JsonPrimitive(token)
            }

            companion object {
                private const val STR_DELIM = "<|\"|>"
            }
        }
    }
}
