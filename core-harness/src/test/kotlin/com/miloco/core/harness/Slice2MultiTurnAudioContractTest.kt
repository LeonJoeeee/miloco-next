package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatImageAttachment
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.HostSpeakerEchoGuard
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.storage.MilocoStore
import com.miloco.core.storage.VolatileSessionAudioCache
import java.io.IOException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class Slice2MultiTurnAudioContractTest {
    private class RecordingBackend(
        override val isLocalOnDevice: Boolean = true,
        override val supportsAudio: Boolean = true,
    ) : InferenceBackend {
        override val backendName = "recording"
        override val supportsVision = true
        val requests = mutableListOf<ChatCompletionRequest>()
        var resets = 0
        override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
            requests += request
            return ChatCompletionResponse(backendName, "听到了。")
        }
        override suspend fun resetSessionKvCache() { resets++ }
    }

    private fun clip(value: Int): ChatAudioAttachment =
        ChatAudioAttachment("pcm16", Base64.getEncoder().encodeToString(ByteArray(96) { value.toByte() }), 3)

    @Test
    fun replayingAStoredClipMutesTheHouseMicrophoneThroughItsAcousticTail() = runTest {
        MilocoStore.openInMemory().use { store ->
            val harness = ButlerHarness(MilocoEngine.createWithMock(store), RecordingBackend())
            val pcm = ByteArray(2_400 * 32) { 1 }
            val episode = harness.askButler("现场语音", audioAttachment = ChatAudioAttachment(
                "pcm16", Base64.getEncoder().encodeToString(pcm), durationMs = 2_400,
            ))
            val audioId = assertNotNull(episode.audioRefId)
            val wav = assertNotNull(harness.audioCache.readAudioWav(audioId))
            assertContentEquals(pcm, wav.copyOfRange(44, wav.size))
            var now = 10_000L
            val guard = HostSpeakerEchoGuard { now }
            guard.muteForPlaybackMs(episode.audioDurationMs)
            now += 2_999
            assertTrue(guard.isMutedNow(roomId = "living_room"))
            now++
            assertFalse(guard.isMutedNow(roomId = "living_room"))
        }
    }

    @Test
    fun allResidentAudioIsReplayedInOrderIncludingOnTheFollowingTextTurn() = runTest {
        MilocoStore.openInMemory().use { store ->
            val backend = RecordingBackend()
            val harness = ButlerHarness(MilocoEngine.createWithMock(store), backend)
            val clips = (1..4).map(::clip)
            val baseNow = System.currentTimeMillis() - 10_000L
            val ids = clips.mapIndexed { index, audio ->
                val record = harness.askButler(
                    userRequest = "现场语音", inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                    sourceRoomId = "living_room", audioAttachment = audio, audioTranscriptHint = "语音 $index",
                    nowMs = baseNow + index * 1_000L,
                )
                assertEquals(
                    clips.take(index + 1).map { it.copy(localOnly = true) },
                    backend.requests.last().messages.mapNotNull { it.audio },
                )
                val turn = store.listSessionTurns().last()
                assertEquals(record.audioRefId, turn.audioRefId)
                assertEquals(3L, turn.audioDurationMs)
                assertEquals("语音 $index", turn.audioTranscriptHint)
                assertEquals("语音 $index", store.listRecentEpisodes(1).single().audioTranscriptHint)
                assertNotNull(turn.audioRefId)
            }
            harness.askButler("回忆一下")
            val request = backend.requests.last()
            val pin = assertNotNull(request.persistentPrefixEndMessageIndex)
            assertEquals(
                clips.map { it.copy(localOnly = true) },
                request.messages.take(pin + 1).mapNotNull { it.audio },
            )
            assertEquals(request.messages.lastIndex - 1, pin)
            assertTrue(request.messages.last().audio == null)
            assertEquals(4, ids.distinct().size)
            harness.askButler("你好", callerRole = MemberRole.CHILD)
            assertTrue(backend.requests.last().messages.none { it.audio != null || "语音 0" in it.content })
        }
    }

    @Test
    fun utf8BoundaryAndMediaOrderStayStableThroughCameraAndFinalizerSteps() {
        val image = ChatImageAttachment(cameraId = "cam_living", frameId = "current", base64Data = "AQID")
        val historical = ChatMessage(ChatRole.USER, "第一段🎙", images = listOf(image.copy(frameId = "old", base64Data = "CQ==")), audio = clip(7))
        val base = listOf(
            ChatMessage(ChatRole.SYSTEM, "家庭管家"),
            historical,
            ChatMessage(ChatRole.ASSISTANT, "已记好。"),
            ChatMessage(ChatRole.USER, "当轮变化😀", images = listOf(image), audio = clip(8)),
        )
        val camera = listOf(
            ChatMessage(ChatRole.ASSISTANT, toolCalls = listOf(ChatToolCall("call1", "inspect_camera", "{}"))),
            ChatMessage(ChatRole.TOOL, "CAMERA_SNAPSHOT", toolCallId = "call1", toolName = "inspect_camera"),
            ChatMessage(ChatRole.USER, "跟进画面", images = listOf(image), isSyntheticTurn = true),
        )
        val finalizer = ChatMessage(ChatRole.USER, "最后一步，请收尾", isSyntheticTurn = true)
        fun render(messages: List<ChatMessage>, limit: Int = 131_072) =
            SupervisorIsolatedInferenceClient.formatGemma4MultimodalOrderedPrompt(
                ChatCompletionRequest(messages, reasoningEffort = "low", persistentPrefixEndMessageIndex = 2), limit,
            )
        val live = render(base)
        val beforeDelta = live.formattedPrompt.substringBefore("<|turn>user\n当轮变化")
        assertTrue(beforeDelta.endsWith("已记好。<turn|>\n"))
        assertEquals(beforeDelta.toByteArray(Charsets.UTF_8).size, live.pinPrefixUtf8Bytes)
        assertEquals(listOf(1, 0, 1), live.mediaItems.map { it.type })
        assertContentEquals(byteArrayOf(1, 2, 3), live.mediaItems[1].bytes)
        for (messages in listOf(base + camera, base + camera + finalizer)) {
            val followUp = render(messages)
            assertEquals(live.pinPrefixUtf8Bytes, followUp.pinPrefixUtf8Bytes)
            assertContentEquals(
                beforeDelta.toByteArray(), followUp.formattedPrompt.toByteArray().copyOfRange(0, followUp.pinPrefixUtf8Bytes),
            )
            assertEquals(listOf(7, 8), followUp.mediaItems.filter { it.type == 1 }.map { it.bytes.first().toInt() })
            assertEquals(followUp.mediaItems.size, followUp.formattedPrompt.split("<__media__>").size - 1)
        }
        val compact = render(base, 4096)
        assertEquals(-1, compact.pinPrefixUtf8Bytes)
        assertEquals(listOf(0, 1), compact.mediaItems.map { it.type })
        assertEquals(8, compact.mediaItems.last().bytes.first().toInt())
    }

    @Test
    fun restrictedEgressTextOnlyAndExpiredAudioUseTextWithoutPcm() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = false))
            val cache = VolatileSessionAudioCache(ttlMs = 100)
            val local = RecordingBackend()
            val harness = ButlerHarness(engine, local, volatileAudioCache = cache)
            harness.askButler("现场语音一", audioAttachment = clip(1), audioTranscriptHint = "有一只蓝杯", nowMs = 1_000)
            harness.askButler("现场语音二", audioAttachment = clip(2), nowMs = 1_001)
            fun assertFallback(request: ChatCompletionRequest) {
                assertTrue(request.messages.none { it.audio != null })
                assertTrue(request.messages.any { "有一只蓝杯" in it.content })
                assertTrue(request.messages.any { "历史现场语音，当前无法提供原声" in it.content })
            }
            val cloud = RecordingBackend(isLocalOnDevice = false)
            ButlerHarness(engine, cloud, volatileAudioCache = cache).askButler("继续", nowMs = 1_002)
            assertFallback(cloud.requests.single())
            val text = RecordingBackend(supportsAudio = false)
            ButlerHarness(engine, text, volatileAudioCache = cache).askButler("继续", nowMs = 1_003)
            assertFallback(text.requests.single())
            harness.askButler("过期以后", nowMs = 1_102)
            assertFallback(local.requests.last())
        }
    }

    @Test
    fun authorizedClearPauseAndSnapshotInvalidateCapturesAndCompactionKeepsTheLiveTail() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = RecordingBackend()
            val harness = ButlerHarness(engine, backend)
            val cache = harness.audioCache
            val first = assertNotNull(harness.askButler("一", audioAttachment = clip(1)).audioRefId)
            val second = assertNotNull(harness.askButler("二", audioAttachment = clip(2)).audioRefId)
            harness.askButler("/compact 1")
            assertFalse(cache.hasAudio(first))
            assertTrue(cache.hasAudio(second))
            assertEquals(1, backend.resets)
            harness.askButler("/clear", callerRole = MemberRole.GUEST)
            assertTrue(cache.hasAudio(second))
            suspend fun assertRevoked(invalidate: suspend () -> Unit) {
                val before = cache.currentGeneration()
                val bytes = byteArrayOf(1, 2)
                assertTrue(cache.retainAudio("pending", bytes, 1, expectedGeneration = before))
                invalidate()
                assertTrue(cache.currentGeneration() > before)
                assertFalse(cache.hasAudio("pending"))
                assertFalse(cache.retainAudio("late", bytes, 1, expectedGeneration = before))
            }
            assertRevoked { harness.askButler("/clear") }
            assertFalse(cache.hasAudio(second))
            assertEquals(2, backend.resets)
            assertRevoked { engine.setPerceptionPaused(true) }
            assertEquals(3, backend.resets)
            engine.setPerceptionPaused(false)
            val snapshot = engine.exportSnapshot()
            assertRevoked { engine.importSnapshot(snapshot) }
            assertEquals(4, backend.resets)
        }
    }

    @Test
    fun clearRevokesAudioAndHistoryEvenIfTheIsolatedWorkerHasStopped() = runTest {
        MilocoStore.openInMemory().use { store ->
            val backend = object : InferenceBackend by RecordingBackend() {
                override suspend fun resetSessionKvCache() { throw IOException("worker stopped") }
            }
            val harness = ButlerHarness(MilocoEngine.createWithMock(store), backend)
            val ref = assertNotNull(harness.askButler("现场语音", audioAttachment = clip(1)).audioRefId)
            // Best-effort KV reset must never abort `/clear` or leave audio/history uncleared when worker is stopped.
            val ep = harness.askButler("/clear")
            assertEquals(TurnDecision.ACTED, ep.decision)
            assertFalse(harness.audioCache.hasAudio(ref))
            assertTrue(store.listSessionTurns().isEmpty())
        }
    }

    @Test
    fun audioRevokedDuringInferenceCannotActOrAppendATurnAfterTheBoundary() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = object : InferenceBackend {
                override val backendName = "local"
                override val isLocalOnDevice = true
                override val supportsAudio = true
                override val supportsVision = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    assertNotNull(request.messages.last().audio)
                    engine.setPerceptionPaused(true)
                    engine.setPerceptionPaused(false)
                    return ChatCompletionResponse(
                        backendName, "", toolCalls = listOf(ChatToolCall("obsolete", "control_device",
                            """{"deviceId":"ac_living","property":"on","value":true}""")),
                    )
                }
            }
            val harness = ButlerHarness(engine, backend)
            val ep = harness.askButler("现场语音", audioAttachment = clip(1), inputChannel = ButlerInputChannel.AMBIENT_AUDIO)
            assertEquals(TurnDecision.NO_OP, ep.decision)
            assertTrue(ep.actionsTaken.isEmpty())
            assertTrue(store.listSessionTurns().isEmpty())
            assertTrue(store.listRecentChatEpisodes().isEmpty())
        }
    }
}
