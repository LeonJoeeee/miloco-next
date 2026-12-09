package com.miloco.core.harness

import com.miloco.core.inference.BuiltInModelCatalog
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.MilocoStore
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue

/** One invocation is one worker, owning one native model and one CUDA-visible card. */
class Household100SampleE2eTest {
    @Test
    fun runAll100EverydayHouseholdSamplesEndToEnd() {
        assumeTrue("Set -Dmiloco.e2e100.enabled=true for real CUDA E2E", property("enabled", "false").toBooleanStrict())
        runBlocking { runWorker() }
    }

    private suspend fun runWorker() {
        val wallStart = System.nanoTime()
        val mode = RunMode.valueOf(property("mode", "optimized").uppercase())
        val shard = Shard.parse(property("shard", "1/1"))
        val shardWeights = property("shardWeights", "").split(',').mapNotNull { it.trim().toIntOrNull() }.takeIf { it.isNotEmpty() }
        val groups = Household100Catalog.groupsFor(shard, mode, shardWeights)
        val allowFailures = property("allowFailures", "false").toBooleanStrict()
        val fixtureDir = System.getProperty("miloco.e2e100.fixtures")?.takeIf { it.isNotBlank() }
            ?: System.getenv("MILOCO_E2E100_FIXTURES")?.takeIf { it.isNotBlank() }
            ?: error("Set miloco.e2e100.fixtures or MILOCO_E2E100_FIXTURES to the real WAV/JPEG directory")
        val fixtures = HouseholdFixtures(File(fixtureDir))
        val modelDir = File(System.getProperty("miloco.test.model.dir", "/data/model-cache-archive/gguf-mobile-bench"))
        val (main, projector, draft) = requireNotNull(UnifiedNativeInferenceEngine.discoverGemma4Triad(modelDir)) {
            "Missing Gemma 4 model triad in $modelDir"
        }
        require(main.name == BuiltInModelCatalog.GEMMA4_E4B_OMNI_Q4_0.fileName)
        val mmproj = requireNotNull(projector) { "Missing Gemma 4 mmproj" }
        val mtp = requireNotNull(draft) { "Missing Gemma 4 MTP" }
        require(listOf(main, mmproj, mtp).all { it.isFile && it.length() > 0 })
        val loadStart = System.nanoTime()
        UnifiedNativeInferenceEngine(nativeLibraryDir = System.getProperty("miloco.host.jni.dir").orEmpty()).use { native ->
            val hw = native.reloadDirectPaths(main.absolutePath, mmproj.absolutePath, mtp.absolutePath,
                isButlerCapable = true, acceleratorPreference = NativeAcceleratorPreference.CUDA_GPU)
            val loadMs = elapsedMs(loadStart)
            checkHardware(hw, main, mmproj, mtp)
            val profile = ScenarioProfiler(native, main.name)
            val rows = mutableListOf<SampleResult>()
            for (group in groups) {
                val groupStart = System.nanoTime()
                if (mode == RunMode.BASELINE) native.clearChatKvCache()
                MilocoStore.openInMemory().use { store ->
                    val scope = HouseholdScenarioScope.create(store, native, fixtures, profile)
                    for ((index, scenario) in group.scenarios.withIndex()) {
                        val result = scope.measure(scenario, if (index == 0) groupStart else System.nanoTime())
                        rows += result
                        val status = if (result.passed) "PASS" else "FAIL"
                        println("[$status] ${result.id} ${result.executionPath} ${result.latencyMs}ms ${result.failureReason.orEmpty().lineSequence().first()}")
                    }
                }
            }
            val expected = groups.flatMap { it.scenarios }.map { it.id }
            assertEquals(expected, rows.map { it.id })
            val report = E2e100Report.create(mode, shard, hw, loadMs, elapsedMs(wallStart), fixtures.sha256, rows)
            val file = reportFile(shard)
            writeAtomic(file, reportJson.encodeToString(report))
            val markdown = File(file.parentFile, file.nameWithoutExtension + ".md").takeUnless { it == file } ?: File("$file.md")
            writeAtomic(markdown, markdownReport(report))
            println("[E2E-100] ${report.passed}/${report.total} passed · ${report.totalWallMs}ms · ${file.absolutePath}")
            if (!allowFailures) assertTrue(report.failed == 0, "${report.failed} scenarios failed: ${rows.filterNot { it.passed }.map { it.id }}. See $file")
        }
    }

    private fun checkHardware(hw: NativeHardwareProfile, main: File, projector: File, mtp: File) {
        check(hw.nativeLibraryLoaded && hw.loadedButlerModelFile == main.name && hw.loadedMmprojModelFile == projector.name &&
            hw.loadedMtpModelFile == mtp.name && hw.loadedContextTokens == 131_072 && hw.mtmdAudioReady && hw.mtmdVisionReady &&
            hw.mtpSpeculativeReady && hw.activeAccelerator.contains("CUDA", true) && hw.activeGpuLayers > 0) {
            "The suite requires the real E4B Q4_0 triad, 128K context, audio/vision, MTP and active CUDA layers. Actual: $hw"
        }
    }

    private suspend fun HouseholdScenarioScope.measure(scenario: HouseholdScenario, start: Long): SampleResult {
        val turnStart = turns.size
        val commandStart = driver.executedCommands.size
        val sceneStart = driver.triggeredScenes.size
        val spokenStart = driver.spokenRecords.size
        val alertStart = alerts.size
        val captureStart = captureAttempts.size
        notes.clear()
        profile.reset()
        val failure = try {
            scenario.run(this)
            check(profile.timings.all { it.ok }) { "Native inference failed: ${profile.timings.filterNot { it.ok }}" }
            if (scenario.mode == REAL_LOCAL_LLM) {
                check(profile.timings.any { it.path != "FASTQA" && it.ok }) { "Expected a successful real local generation" }
            }
            for (input in turns.drop(turnStart)) {
                val reply = input.episode?.auditSummary.orEmpty()
                check('\uFFFD' !in reply && listOf("ðŸ", "Ã¤", "Ã¥", "Ã¦").none { it in reply }) { "Invalid UTF-8 in reply: $reply" }
                check(input.episode?.stepTraces.orEmpty().none { it.finishReason == "error" }) { "Inference error: $reply" }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: AssertionError) {
            e.stackTraceToString()
        } catch (e: Exception) {
            e.stackTraceToString()
        }
        val latency = elapsedMs(start)
        val current = turns.drop(turnStart)
        val last = current.lastOrNull()
        val audit = current.map { it.telemetry() }
        val calls = profile.timings.toList()
        val generations = calls.count { it.path != "FASTQA" }
        val path = when {
            calls.any { it.path != "FASTQA" && !it.diagnostic } -> REAL_LOCAL_LLM
            calls.any { it.diagnostic } -> "NATIVE_FASTQA_WITH_EXTRACTION_PROBE"
            calls.isNotEmpty() -> "NATIVE_FASTQA"
            else -> "DETERMINISTIC"
        }
        return SampleResult(
            id = scenario.id, category = scenario.category, title = scenario.title,
            mode = when {
                calls.any { it.path != "FASTQA" && !it.diagnostic } -> REAL_LOCAL_LLM
                calls.isNotEmpty() -> REAL_LOCAL_FASTQA
                else -> "DETERMINISTIC"
            }, expectedMode = scenario.mode, executionPath = path,
            userInput = last?.input ?: scenario.title, inputChannel = last?.channel, callerRole = last?.role, sourceRoomId = last?.room,
            passed = failure == null, latencyMs = latency, stepCount = audit.sumOf { it.stepCount },
            toolsUsed = audit.flatMap { it.toolsUsed }, actionsTaken = audit.flatMap { it.actionsTaken },
            spokenEvents = driver.spokenRecords.drop(spokenStart).map { (room, speech) -> "$room:$speech" },
            fullReply = last?.episode?.auditSummary.orEmpty(),
            priorTurns = turns.take(if (last == null) turnStart else turns.lastIndex).map { it.telemetry() },
            turns = audit, visualCaption = last?.episode?.auditSummary?.takeIf { calls.any { c -> c.imageCount > 0 } },
            failureReason = failure, reasoningEffortUsed = last?.episode?.reasoningEffortUsed,
            pNeedThink = last?.trace?.vector?.pNeedThink, evidence = notes.toList(), driverCommands = driver.executedCommands.drop(commandStart),
            triggeredScenes = driver.triggeredScenes.drop(sceneStart), cameraAttempts = captureAttempts.drop(captureStart), notifications = alerts.drop(alertStart),
            callProfiles = calls, rawModelOutputs = profile.rawOutputs.toList(), prefillMs = calls.sumOf { it.prefillMs },
            decodeMs = calls.sumOf { it.decodeMs }, fastQaMs = calls.sumOf { it.fastQaMs }, llmCallsCount = generations,
            cachedPrefixHits = calls.count { it.cachedFromSeq != null },
            promptTokensMax = calls.maxOfOrNull { it.promptTokens } ?: 0,
        )
    }

    private fun reportFile(shard: Shard): File {
        val suffix = if (shard.count == 1) "" else "_${shard.index}_of_${shard.count}"
        return (System.getProperty("miloco.e2e100.out")?.takeIf(String::isNotBlank)
            ?: System.getenv("MILOCO_E2E_REPORT_PATH")?.takeIf(String::isNotBlank))?.let { File(it).absoluteFile }
            ?: File(property("report.dir", "/data/miloco-study-audit"), "e2e_100_report$suffix.json").absoluteFile
    }

    private fun writeAtomic(target: File, content: String) {
        val parent = Files.createDirectories(target.toPath().parent)
        val tmp = Files.createTempFile(parent, ".e2e100-", ".tmp")
        try {
            Files.writeString(tmp, content)
            try {
                Files.move(tmp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun markdownReport(report: E2e100Report) = buildString {
        appendLine("# Miloco v3 E2E · ${report.mode} · shard ${report.shardIndex}/${report.shardCount}")
        appendLine()
        appendLine("${report.passed}/${report.total} passed · ${report.modelName} · ${report.accelerator} · ${report.totalWallMs} ms")
        appendLine()
        appendLine("| ID | Category | Scenario | Path | ms | Result |")
        appendLine("|---|---|---|---|---:|---|")
        for (row in report.outcomes) {
            val result = row.failureReason?.lineSequence()?.firstOrNull()?.replace("|", "\\|") ?: "PASS"
            appendLine("| ${row.id} | ${row.category} | ${row.title} | ${row.executionPath} | ${row.latencyMs} | $result |")
        }
    }

    private fun property(key: String, default: String) = System.getProperty("miloco.e2e100.$key")?.trim()?.takeIf(String::isNotEmpty) ?: default
    private val reportJson = Json { prettyPrint = true; encodeDefaults = true }
}
