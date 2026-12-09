package com.miloco.core.inference

import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.SpeechTranscriber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Remote OpenAI-compatible `/v1/audio/transcriptions` ASR adapter (`docs/architecture.md` §7.1).
 * Hard-enforces `EgressPolicy.canSendAudioAsr` BEFORE opening any HTTP connection.
 */
class GatewaySpeechTranscriber(
    private val config: LlmGatewayConfig,
    private val egressPolicyProvider: () -> EgressPolicy,
    private val asrModel: String = System.getenv("MILOCO_ASR_MODEL")?.trim()?.ifEmpty { null } ?: "mimo-v2.5-asr",
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
) : SpeechTranscriber {
    override val transcriberName: String = "gateway-asr($asrModel)"
    override val isOfflineLocal: Boolean = false
    private val parser = Json { ignoreUnknownKeys = true }

    override suspend fun transcribePcm16k(pcmBytes: ByteArray): String {
        if (pcmBytes.isEmpty() || !egressPolicyProvider().canSendAudioAsr) {
            return ""
        }
        val wavBytes = wrapPcm16Mono16kAsWav(pcmBytes)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", asrModel)
            .addFormDataPart("language", "zh")
            .addFormDataPart(
                "file",
                "utterance.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType()),
            )
            .build()

        val req = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/audio/transcriptions")
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(multipart)
            .build()

        val rawJson = suspendCancellableCoroutine<String> { cont ->
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { resp ->
                            val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                            if (!resp.isSuccessful) {
                                if (cont.isActive) cont.resume("")
                            } else if (cont.isActive) {
                                cont.resume(text)
                            }
                        }
                    }
                },
            )
        }
        if (rawJson.isBlank()) return ""
        return runCatching {
            parser.parseToJsonElement(rawJson).jsonObject["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        }.getOrDefault("")
    }

    companion object {
        fun wrapPcm16Mono16kAsWav(pcm16LeBytes: ByteArray, sampleRate: Int = 16_000): ByteArray {
            val byteRate = sampleRate * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + pcm16LeBytes.size)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM chunk size
                putShort(1) // AudioFormat = 1 (PCM)
                putShort(1) // NumChannels = 1 (Mono)
                putInt(sampleRate)
                putInt(byteRate)
                putShort(2) // BlockAlign = 2 bytes
                putShort(16) // BitsPerSample = 16
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcm16LeBytes.size)
            }
            val out = ByteArrayOutputStream(44 + pcm16LeBytes.size)
            out.write(header.array())
            out.write(pcm16LeBytes)
            return out.toByteArray()
        }
    }
}
