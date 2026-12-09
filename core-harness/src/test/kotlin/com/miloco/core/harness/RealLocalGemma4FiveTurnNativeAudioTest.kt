package com.miloco.core.harness

import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.domain.ReminderScheduleKind
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.inference.UnifiedLocalChatBackend
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.MilocoStore
import java.io.File
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assume.assumeTrue

/**
 * Opt in with MILOCO_SLICE2_AUDIO_FIXTURES, miloco.test.model.dir and miloco.host.jni.dir.
 * The fixture directory must contain five distinct recordings of a resident addressing the butler
 * in the living room, each a mono 16 kHz signed 16-bit PCM WAV.
 *
 * - turn1.wav asks to turn on the living-room AC and volunteers a unique personal detail.
 * - turn2.wav refers to it by pronoun, requests 24°C and asks for the measured room temperature.
 * - turn3.wav asks what is visible in the living-room camera. living_room.jpg is a real camera photo.
 * - turn4.wav asks to turn on the main bedroom light and set a ten-minute reminder to collect laundry.
 * - turn5.wav asks for the earlier requested setting and the volunteered personal detail, without naming either.
 *
 * detail.txt contains the expected unique detail. camera-object.txt lists accepted descriptions of the
 * distinctive visible object, one per line. Both files are read exclusively by the assertions.
 * No recording, caption, transcript or physical household identifiers belong in the repository.
 */
class RealLocalGemma4FiveTurnNativeAudioTest {
    private data class AudioPrefix(val text: String, val audioHashes: List<String>, val think: Boolean) {
        fun matchingMedia(other: AudioPrefix): Int {
            val common = text.commonPrefixWith(other.text)
            val marker = SupervisorIsolatedInferenceClient.MTMD_MEDIA_MARKER
            val completeMarkers = common.split(marker).size - 1
            return audioHashes.zip(other.audioHashes).take(completeMarkers).takeWhile { (old, new) -> old == new }.size
        }
    }

    @Test
    fun fiveAmbientTurnsReusePinnedAudioAfterFastQa() = runBlocking {
        val path = System.getenv("MILOCO_SLICE2_AUDIO_FIXTURES")
        assumeTrue("Set MILOCO_SLICE2_AUDIO_FIXTURES to run the real five-turn suite", path != null)
        val dir = File(requireNotNull(path).also { require(it.isNotBlank()) })
        val recordings = (1..5).map { turn -> readPcm(File(dir, "turn$turn.wav")) }
        assertEquals(5, recordings.map { java.util.Base64.getEncoder().encodeToString(it) }.distinct().size)
        val jpegFile = File(dir, "living_room.jpg")
        val jpeg = jpegFile.readBytes()
        assertTrue(jpeg.size > 2 && jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte())
        assertNotNull(ImageIO.read(jpegFile), "Unreadable camera JPEG")
        val detail = File(dir, "detail.txt").readText().trim().also { require(it.isNotEmpty()) }
        val objects = File(dir, "camera-object.txt").readLines().map(String::trim).filter(String::isNotEmpty)
        require(objects.isNotEmpty())

        val modelDir = File(requireNotNull(System.getProperty("miloco.test.model.dir")))
        val (model, projector, mtp) = assertNotNull(UnifiedNativeInferenceEngine.discoverGemma4Triad(modelDir))
        assertTrue(model.name.contains("e4b", true) && model.name.contains("q4_0", true))
        val jniDir = File(requireNotNull(System.getProperty("miloco.host.jni.dir")))
        require(File(jniDir, "libmiloco_native_inference.so").isFile)
        UnifiedNativeInferenceEngine(jniDir.absolutePath).use { native ->
            val hw = native.reloadDirectPaths(
                model.absolutePath, assertNotNull(projector).absolutePath, assertNotNull(mtp).absolutePath,
                isButlerCapable = true, acceleratorPreference = NativeAcceleratorPreference.CUDA_GPU,
            )
            assertEquals(131_072, hw.loadedContextTokens)
            assertTrue(hw.activeAccelerator.contains("CUDA", ignoreCase = true) && hw.mtmdAudioReady && hw.mtmdVisionReady)
            MilocoStore.openInMemory().use { store ->
                val home = MockHomeDriver()
                home.setPropertyDirect("ac_living", "target_temp", JsonPrimitive(27))
                val engine = MilocoEngine.createWithDriver(store, home)
                engine.setEgressPolicy(EgressPolicy(zeroEgress = true))
                val samples = mutableListOf<NativeHardwareProfile>()
                val audioInputs = mutableListOf<List<ByteArray>>()
                val images = mutableListOf<ByteArray>()
                val spoken = mutableListOf<String>()
                val backend = UnifiedLocalChatBackend(native)
                var published: AudioPrefix? = null
                var sawHistoryReuse = false
                val observer = object : InferenceBackend by backend {
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        audioInputs += request.messages.mapNotNull { it.audio }.map {
                            assertNotNull(SupervisorIsolatedInferenceClient.decodeAudioAttachmentToPcm16k(it))
                        }
                        images += request.messages.flatMap { it.images }.map { java.util.Base64.getDecoder().decode(it.base64Data) }
                        val rendered = SupervisorIsolatedInferenceClient.formatGemma4MultimodalOrderedPrompt(request, hw.loadedContextTokens)
                        assertTrue(rendered.pinPrefixUtf8Bytes > 0)
                        val prefixText = rendered.formattedPrompt.encodeToByteArray().copyOf(rendered.pinPrefixUtf8Bytes).decodeToString()
                        val prefixCount = prefixText.split(SupervisorIsolatedInferenceClient.MTMD_MEDIA_MARKER).size - 1
                        val candidate = AudioPrefix(prefixText, rendered.mediaItems.take(prefixCount).map { it.sha256 },
                            request.reasoningEffort.lowercase() !in setOf("low", "none", "disabled"))
                        val previous = published
                        val before = native.hardwareProfile()
                        val firstCall = samples.isEmpty()
                        if (firstCall) {
                            assertTrue(!before.chatSeq0IsChat, "FastQA must relinquish the live chat sequence before System-2")
                            assertEquals(previous?.audioHashes?.size ?: 0, before.chatPinnedAudio)
                            assertEquals(previous?.think ?: false, before.chatPinnedThink)
                        }
                        return backend.complete(request).also {
                            val after = native.hardwareProfile()
                            assertTrue(after.chatSeq0IsChat)
                            if (firstCall) {
                                val expected = previous?.matchingMedia(candidate) ?: 0
                                assertEquals(expected, after.lastChatReusedMedia, "Compatible pinned media must survive FastQA")
                                if (expected > 0) sawHistoryReuse = true
                                if (previous != null && candidate.text.startsWith(previous.text)) {
                                    assertTrue((after.lastChatCachedTokens ?: 0) > 0)
                                }
                            }
                            // A Think turn may preserve the resident No-Think pin in seq 1.
                            if (candidate.think && !after.chatPinnedThink) {
                                assertNotNull(previous)
                                assertTrue(!previous.think)
                                assertEquals(previous.audioHashes.size, after.chatPinnedAudio)
                            } else {
                                assertEquals(candidate.think, after.chatPinnedThink)
                                assertEquals(candidate.audioHashes.size, after.chatPinnedAudio)
                                published = candidate
                            }
                            samples += after
                        }
                    }
                }
                val camera = object : CameraSource {
                    override val sourceName = "fixture-camera"
                    override suspend fun captureSnapshot(cameraId: String) = jpeg.takeIf { cameraId == "cam_living" }
                }
                val harness = ButlerHarness(
                    engine, llmBackend = observer, fastQaRouter = FastQaDecisionRouter(DirectFastQaExecutor(native)),
                    cameraSource = camera, speakerAskHandler = { _, prompt -> spoken += prompt; "" },
                )
                val start = System.currentTimeMillis()
                val episodeIds = mutableSetOf<String>()
                var reusedCurrentClipWithinTurn = false
                for ((index, pcm) in recordings.withIndex()) {
                    val turn = index + 1
                    val now = maxOf(System.currentTimeMillis(), start + index * 30_000)
                    samples.clear()
                    audioInputs.clear()
                    images.clear()
                    spoken.clear()
                    val rms = AdaptiveAcousticGate.computeRms(pcm)
                    val trace = harness.ingestAndProcessFastQaCycle(
                        roomIdHint = "living_room", nowMs = now,
                        ingestBlock = {
                            val segment = AcousticSegment(pcm, 16_000, pcm.size / 32L, rms, rms, 120.0,
                                AcousticTriggerKind.SPEECH_ACTIVITY, now)
                            assertNotNull(engine.ingestAmbientAudioSegment("living_room", "fixture-microphone", segment, now))
                        },
                    )
                    assertEquals("local_gemma4_native_audio_direct", trace?.cloudAudioMode, "Turn $turn")
                    assertTrue(trace!!.hasAudio && trace.kvRollbackOk)
                    val ep = store.listRecentEpisodes(limit = 1).single()
                    assertTrue(episodeIds.add(ep.episodeId), "Turn $turn must create a new episode")
                    val replay = store.listSessionTurns()
                    assertEquals(turn, replay.size)
                    assertEquals(ep.audioRefId, replay.last().audioRefId)
                    assertTrue(!ep.audioRefId.isNullOrBlank() && ep.audioDurationMs > 0)
                    val firstInputs = audioInputs.first()
                    assertEquals(turn, firstInputs.size)
                    firstInputs.forEachIndexed { j, bytes -> assertTrue(bytes.contentEquals(recordings[j]), "Turn $turn input ${j + 1}") }
                    // FastQA has overwritten seq 0. Sample the first System-2 call before any tool-loop reuse.
                    val first = samples.first()
                    assertEquals(index, first.lastChatPrefixAudio, "Turn $turn pinned audio")
                    if (images.isEmpty() && samples.drop(1).any { it.lastChatReusedMedia > first.lastChatPrefixAudio }) {
                        reusedCurrentClipWithinTurn = true
                    }
                    val reply = (spoken + ep.auditSummary).joinToString(" ")
                    val toolSummary = ep.stepTraces.flatMap { it.toolCalls }.map { "${it.toolName}(${it.argumentsJson})->${it.resultText.take(60)}" }
                    val rawSummary = ep.stepTraces.map { it.rawModelOutput?.take(160) }
                    println("=== S2_5T T$turn === mode=${trace.cloudAudioMode} prefixAudio=${first.lastChatPrefixAudio} reusedMedia=${samples.map { it.lastChatReusedMedia }} cached=${samples.map { it.lastChatCachedTokens }} tools=$toolSummary reply=$reply raw=$rawSummary")
                    when (turn) {
                        1 -> assertExecuted(ep, home, "ac_living", "on", JsonPrimitive(true))
                        2 -> {
                            assertExecuted(ep, home, "ac_living", "target_temp", JsonPrimitive(24))
                            assertTrue("23.5" in reply || "二十三点五" in reply, "Room temperature missing from T2 reply")
                        }
                        3 -> {
                            assertTrue(images.any { it.contentEquals(jpeg) }, "System-2 must receive the camera fixture")
                            assertTrue(objects.any { reply.contains(it, ignoreCase = true) }, "T3 must describe the observed object")
                        }
                        4 -> {
                            assertExecuted(ep, home, "light_bedroom", "on", JsonPrimitive(true))
                            assertTrue(ep.stepTraces.flatMap { it.toolCalls }.any { it.toolName == "manage_schedule" &&
                                it.succeeded && it.resultText.startsWith("SCHEDULE_CREATED:") })
                            val reminder = store.listScheduledReminders().single()
                            assertEquals(ReminderScheduleKind.ONE_SHOT, reminder.scheduleKind)
                            assertEquals(600_000L, reminder.nextTriggerAtMs - reminder.createdAtMs)
                            assertTrue("衣" in reminder.title + reminder.instruction && reminder.enabled)
                        }
                        5 -> {
                            val priorTurns = replay.dropLast(1)
                            assertTrue(
                                priorTurns.none { detail in it.userDeltaText },
                                "Resident detail must originate from raw audio rather than user transcript text",
                            )
                            val inPriorAssistantOrTool = priorTurns.any { t ->
                                detail in t.assistantSummaryText || t.toolExchanges.any { detail in it.argumentsJson || detail in it.resultSummary }
                            }
                            println("=== S2_5T T5 AUDIO_ONLY_DETAIL_CHECK === detailInPriorText=$inPriorAssistantOrTool reply=$reply")
                            assertTrue(("24" in reply || "二十四" in reply) && reply.contains(detail, ignoreCase = true),
                                "T5 must recall both the earlier AC setting and the resident's detail")
                        }
                    }
                }
                assertTrue(sawHistoryReuse, "A later first System-2 call must restore historical audio from seq 1")
                assertTrue(reusedCurrentClipWithinTurn, "A tool continuation must reuse media beyond the seq 1 prefix on seq 0")
            }
        }
    }

    private fun readPcm(file: File): ByteArray = AudioSystem.getAudioInputStream(file).use { stream ->
        val format = stream.format
        require(format.encoding == AudioFormat.Encoding.PCM_SIGNED && format.sampleRate == 16_000f &&
            format.sampleSizeInBits == 16 && format.channels == 1 && !format.isBigEndian) { "Invalid PCM format in ${file.name}" }
        stream.readBytes().also { require(it.size >= 32 && it.size % 2 == 0) }
    }

    private suspend fun assertExecuted(ep: EpisodeRecord, home: MockHomeDriver, device: String, property: String, value: JsonPrimitive) {
        val receipts = ep.stepTraces.flatMap { it.toolCalls }.filter { it.toolName == "control_device" && it.succeeded }
        assertTrue(receipts.any { it.resultText.startsWith("EXECUTED:") && device in it.resultText && ".$property=$value" in it.resultText })
        assertEquals(value, home.getDevice(device)?.properties?.get(property))
    }
}
