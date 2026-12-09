package com.miloco.core.harness

import com.miloco.core.domain.ConversationNote
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.UnifiedLocalChatBackend
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.MilocoStore
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue

class RealLocalGemma4CompactTest {
    @Test
    fun compactRemembersResidentPlansReadsTheWallSwitchAndClearStartsFresh() = runBlocking {
        val modelPath = System.getProperty("miloco.test.model.dir").orEmpty().trim()
        assumeTrue("Set miloco.test.model.dir to run the real CUDA compaction test", modelPath.isNotEmpty())
        val (model, projector, mtp) = assertNotNull(UnifiedNativeInferenceEngine.discoverGemma4Triad(File(modelPath)))
        assertTrue(model.name.contains("E4B", true) && model.name.contains("Q4_0", true), model.name)
        val jniDir = File(requireNotNull(System.getProperty("miloco.host.jni.dir")))
        assertTrue(File(jniDir, "libmiloco_native_inference.so").isFile)
        MilocoStore.openInMemory().use { store ->
            UnifiedNativeInferenceEngine(jniDir.absolutePath).use { native ->
                val hardware = native.reloadDirectPaths(
                    ggufPath = model.absolutePath,
                    mmprojPath = assertNotNull(projector).absolutePath,
                    mtpPath = assertNotNull(mtp).absolutePath,
                    isButlerCapable = true,
                    acceleratorPreference = NativeAcceleratorPreference.CUDA_GPU,
                )
                assertEquals(model.name, hardware.loadedButlerModelFile)
                assertEquals(131_072, hardware.loadedContextTokens)
                assertTrue(hardware.activeAccelerator.contains("CUDA", true) && hardware.activeGpuLayers > 0, hardware.toString())
                println("Gemma compaction on ${hardware.activeAccelerator}, ${hardware.loadedContextTokens} context tokens")

                val home = MockHomeDriver()
                val engine = MilocoEngine.createWithDriver(store, home)
                engine.setEgressPolicy(EgressPolicy(zeroEgress = true))
                val harness = ButlerHarness(
                    engine, llmBackend = UnifiedLocalChatBackend(native),
                    fastQaRouter = FastQaDecisionRouter(DirectFastQaExecutor(native)),
                )
                val light = "light_living"
                assertEquals(JsonPrimitive(false), home.getDevice(light)?.properties?.get("on"))
                val first = harness.askButler("我叫林默，下周三要飞成都出差，顺便把客厅主灯打开。")
                assertEquals("local:${model.name}", first.modelUsed, first.auditSummary)
                assertTrue(first.stepTraces.flatMap { it.toolCalls }.any {
                    it.toolName == "control_device" && it.succeeded && it.resultText.startsWith("EXECUTED:") && light in it.resultText
                }, first.auditSummary)
                assertEquals(JsonPrimitive(true), home.getDevice(light)?.properties?.get("on"))

                val temperature = harness.askButler("客厅现在多少度？")
                assertEquals("local:${model.name}", temperature.modelUsed, temperature.auditSummary)
                assertTrue("23.5" in temperature.auditSummary || "二十三点五" in temperature.auditSummary, temperature.auditSummary)
                assertEquals(2, store.listSessionTurns().size)

                // A resident operates the wall switch. There is no chat/tool receipt for this change.
                engine.ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = System.currentTimeMillis(),
                        roomId = "living_room",
                        modality = Modality.IOT_STATE,
                        salience = Salience.PASSIVE,
                        source = "wall_switch",
                        summary = "墙壁开关关闭客厅主灯",
                        payload = buildJsonObject {
                            put("device_id", light)
                            put("property", "on")
                            put("value", false)
                            put("actor", "external_hub")
                        },
                    ),
                )
                val liveLight = engine.worldSummary().rooms.flatMap { it.devices }.single { it.id == light }
                assertEquals(JsonPrimitive(false), liveLight.properties["on"])
                assertEquals(JsonPrimitive(false), home.getDevice(light)?.properties?.get("on"))
                val compact = harness.askButler("/compact 0")
                val briefing = assertNotNull(store.getHandoverBriefing(), compact.auditSummary)
                println("SLICE3_COMPACT_REPLY=${compact.auditSummary}")
                println("SLICE3_BRIEFING_PUBLIC=${briefing.publicSessionSummary}")
                println("SLICE3_BRIEFING_OPEN=${briefing.publicOpenCommitments}")
                println("SLICE3_BRIEFING_ADULT=${briefing.adultAppOnlyNotes}")
                assertTrue(briefing.compactedByLlm, compact.auditSummary)
                assertEquals(2, briefing.compactedTurnCount)
                val publicText = briefing.publicSessionSummary + "\n" + briefing.publicOpenCommitments
                assertTrue("林默" in publicText && "成都" in publicText, publicText)
                assertFalse(Regex("23[.．]5|二十三[点點]五").containsMatchIn(publicText), publicText)
                assertTrue(store.listSessionTurns().isEmpty())
                val archive = store.listMemories().single { it.category == MemoryCategory.EPISODE_ARCHIVE }
                assertTrue(archive.tier == MemoryTier.WORKING && archive.adultOnly)
                assertFalse(native.hardwareProfile().chatSeq0IsChat, "Compaction must release the old native chat KV")

                val followup = harness.askButler("我叫什么名字、下周三去哪？另外现在客厅主灯是开着还是关着？")
                assertEquals("local:${model.name}", followup.modelUsed, followup.auditSummary)
                val context = assertNotNull(followup.contextBreakdown)
                assertEquals(0, context.historyTurnCount)
                // Verify that the profile, situation board and live snapshot cannot independently supply the answer.
                for (otherContext in listOf(context.systemPrompt, context.householdAndMemoryBlock, context.currentTurnDelta)) {
                    assertFalse("林默" in otherContext || "成都" in otherContext, "Trip details outside the handover: $otherContext")
                }
                val answer = followup.auditSummary
                println("SLICE3_FOLLOWUP_REPLY=$answer")
                assertTrue("林默" in answer && "成都" in answer, answer)
                assertTrue(reportsCurrentLightOff(answer), answer)
                assertFalse(followup.stepTraces.flatMap { it.toolCalls }.any { it.toolName == "control_device" }, answer)
                assertEquals(JsonPrimitive(false), home.getDevice(light)?.properties?.get("on"))
                assertTrue(native.hardwareProfile().chatSeq0IsChat)

                // Exercise clear with live, independently observable state on all five layers.
                val now = System.currentTimeMillis()
                val scope = harness.activeHomeScopeId()
                assertNotNull(harness.updateLivingSituation(scope, now) { state ->
                    state.copy(
                        conversationNotes = listOf(ConversationNote(now, summary = "刚刚谈起一部电影")),
                        roomSituations = mapOf("living_room" to RoomSituation(
                            roomId = "living_room", activitySummary = "在聊电影", updatedAtMs = now,
                        )),
                    )
                })
                val cache = harness.audioCache
                val generation = cache.currentGeneration()
                assertTrue(cache.retainAudio("clear-test-clip", ByteArray(32), durationMs = 1, expectedGeneration = generation))
                val clear = harness.askButler("/clear")
                assertTrue(store.listSessionTurns().isEmpty())
                assertNull(store.getHandoverBriefing())
                val situation = harness.currentLivingSituation()
                assertTrue(situation.conversationNotes.isEmpty())
                assertTrue(situation.roomSituations.values.all { it.activitySummary.isEmpty() })
                assertFalse(cache.hasAudio("clear-test-clip"))
                assertTrue(cache.currentGeneration() > generation)
                assertFalse(native.hardwareProfile().chatSeq0IsChat)
                val boundary = store.listRecentChatEpisodes().single { it.episodeId == clear.episodeId }
                assertEquals("session:clear", boundary.triggerEventId)
                assertTrue("session:clear" in boundary.actionsTaken)
                assertTrue(store.listMemories().any { it.memoryId == archive.memoryId })

                val fresh = harness.askButler("你知道我叫什么名字、下周三要去哪出差吗？")
                println("SLICE3_POST_CLEAR_REPLY=${fresh.auditSummary}")
                assertEquals("local:${model.name}", fresh.modelUsed, fresh.auditSummary)
                assertEquals(0, assertNotNull(fresh.contextBreakdown).historyTurnCount)
                assertTrue(fresh.auditSummary.isNotBlank())
                assertFalse("林默" in fresh.auditSummary || "成都" in fresh.auditSummary, fresh.auditSummary)
            }
        }
    }

    private fun reportsCurrentLightOff(answer: String): Boolean {
        val present = "现在|目前|当前|此刻|眼下|这会儿"
        val past = "之前|此前|先前|刚才|原先|原来|当时|刚刚|一开始|曾经"
        val off = "(?:没有|没|未|并非|不是|不)(?:打开|开启|开着|亮|开)|关闭|关着|关掉|关上|关了|关的|已关|是关|熄灭|熄了|关$"
        val on = "(?:没有|未|没|不是)关|开着|开的|开启|打开|开了|已开|是开|亮着|亮的|亮了|点亮|开$"
        val state = Regex("(?<off>$off)|$on")
        val statements = answer.replace("*", "").split(Regex("[，,。；;（）()！!\\n]+|(?<=[？?])|(?=$present|$past)"))
            .map(String::trim).filter { clause ->
                !Regex(past).containsMatchIn(clause) && "还是" !in clause && '？' !in clause && '?' !in clause &&
                    state.containsMatchIn(clause)
            }
        val verdict = statements.lastOrNull(Regex(present)::containsMatchIn) ?: statements.lastOrNull() ?: return false
        return state.find(verdict)?.groups?.get("off") != null
    }
}
