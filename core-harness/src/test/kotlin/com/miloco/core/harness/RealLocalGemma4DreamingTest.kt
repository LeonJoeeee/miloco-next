package com.miloco.core.harness

import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.TurnDecision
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
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue

class RealLocalGemma4DreamingTest {
    @Test
    fun consolidatesHouseholdEvidenceOn128kCuda() = runBlocking {
        val dir = System.getProperty("miloco.test.model.dir").orEmpty().trim()
        assumeTrue("Set miloco.test.model.dir for the real CUDA Dreaming test", dir.isNotEmpty())
        val (model, projector, mtp) = assertNotNull(UnifiedNativeInferenceEngine.discoverGemma4Triad(File(dir)))
        assertTrue(model.name.contains("E4B", true) && model.name.contains("Q4_0", true), model.name)
        val jni = File(requireNotNull(System.getProperty("miloco.host.jni.dir")))
        assertTrue(File(jni, "libmiloco_native_inference.so").isFile)
        MilocoStore.openInMemory().use { store ->
            UnifiedNativeInferenceEngine(jni.absolutePath).use { native ->
                val hw = native.reloadDirectPaths(ggufPath = model.absolutePath, mmprojPath = assertNotNull(projector).absolutePath,
                    mtpPath = assertNotNull(mtp).absolutePath, isButlerCapable = true,
                    acceleratorPreference = NativeAcceleratorPreference.CUDA_GPU)
                assertEquals(model.name, hw.loadedButlerModelFile)
                assertEquals(131_072, hw.loadedContextTokens)
                assertTrue(hw.cudaGpuAvailable && hw.activeAccelerator.contains("CUDA0", true) && hw.activeGpuLayers > 0, hw.toString())
                println("Dreaming on ${hw.activeAccelerator}, ${hw.loadedContextTokens} tokens, ${hw.activeGpuLayers} GPU layers")
                val engine = MilocoEngine.createWithMock(store)
                engine.setEgressPolicy(EgressPolicy(zeroEgress = true))
                val harness = ButlerHarness(engine, UnifiedLocalChatBackend(native))
                val baseline = seedDreamingHome(store)
                val report = harness.dreamingJob.runConsolidationNow(dreamingNow)
                val memories = store.listMemories(nowMs = dreamingNow)
                val json = Json { prettyPrint = true; encodeDefaults = true }
                println("DreamingReport " + json.encodeToString(DreamingReport.serializer(), report))
                println("Memories " + json.encodeToString<List<MemoryEntry>>(memories))
                assertTrue(report.ran && report.usedLlm, report.toString())
                val habit = memories.single { it.tier == MemoryTier.CONFIRMED && setOf("w1", "w2", "w3").all(it.sourceNoteIds::contains) }
                assertTrue(habit.distinctDays.size >= 3 && habit.adultOnly, habit.toString())
                assertTrue(("灯" in habit.content || "光" in habit.content) && "空调" in habit.content, habit.content)
                val trip = memories.single { "trip" in it.sourceNoteIds && it.category == MemoryCategory.HOUSEHOLD_SCHEDULE }
                assertTrue("三亚" in trip.content && "明天" !in trip.content &&
                    ("2026-12-09" in trip.content || "12月9日" in trip.content), trip.content)
                assertEquals(shanghaiMs("2026-12-11T00:00:00"), trip.expiresAtMs)
                val tea = memories.single { "tea" in it.sourceNoteIds && it.tier in listOf(MemoryTier.CANDIDATE, MemoryTier.CONFIRMED) }
                assertTrue("茶" in tea.content, tea.content)
                assertFalse(memories.any { it.tier == MemoryTier.CONFIRMED && "喜欢在客厅喝美式咖啡" in it.content })
                assertTrue("coffee" in report.demotedOrSupersededIds, report.toString())
                baseline.takeLast(2).forEach { original -> assertEquals(original, memories.single { it.memoryId == original.memoryId }) }
                val again = harness.dreamingJob.runConsolidationNow(dreamingNow + 60_000)
                assertFalse(again.usedLlm)
                assertEquals(0, again.consumedWorkingCount)
                assertEquals(memories, store.listMemories(nowMs = dreamingNow + 60_000))
                val slash = harness.askButler("/dreaming", MemberRole.ADMIN, nowMs = dreamingNow + 60_001)
                assertEquals(TurnDecision.ACTED, slash.decision)
                assertTrue("整理" in slash.auditSummary && "确定性" in slash.auditSummary, slash.auditSummary)
                assertEquals("RBAC_DENIED:slash:/dreaming",
                    harness.askButler("/dreaming", MemberRole.MEMBER, nowMs = dreamingNow + 60_002).actionsTaken.single())
            }
        }
    }
}
