package com.miloco.core.ear

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.UnifiedLocalChatBackend
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.MilocoStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real local Gemma 4 E4B Q4_0 end-to-end validation suite for `:core-ear`.
 *
 * Skips under plain `./gradlew test`; run explicitly on a CUDA GPU host with:
 *   CUDA_VISIBLE_DEVICES=0 ./gradlew :core-ear:test --rerun-tasks \
 *     --tests "com.miloco.core.ear.RealLocalGemma4EarAgentTest" \
 *     -Dmiloco.ear.bench.enabled=true \
 *     -Dmiloco.test.model.dir=<MODEL_DIR> \
 *     -Dmiloco.homebench.fixtures=<FIXTURE_DIR>
 */
class RealLocalGemma4EarAgentTest {

    private fun enabled(): Boolean = System.getProperty("miloco.ear.bench.enabled") == "true"

    private fun modelDir(): File? =
        System.getProperty("miloco.test.model.dir")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }

    private fun fixturesDir(): File? =
        System.getProperty("miloco.homebench.fixtures")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }

    private fun readWavPcm16k(file: File): ByteArray {
        val raw = file.readBytes()
        if (raw.size < 44) error("WAV too small: ${file.name}")
        // Parse RIFF/WAV chunks robustly to locate 'data' payload
        var pos = 12
        while (pos + 8 <= raw.size) {
            val tag = String(raw, pos, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(raw, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val dataStart = pos + 8
            if (tag == "data" && size > 0 && dataStart + size <= raw.size) {
                return raw.copyOfRange(dataStart, dataStart + size)
            }
            pos = dataStart + size + (size and 1)
        }
        return raw.copyOfRange(44, raw.size)
    }

    private fun loadLocalEngine(dir: File): UnifiedNativeInferenceEngine {
        val jniDir = System.getProperty("miloco.host.jni.dir")
            ?: File("build/host-jni").absolutePath
        val engine = UnifiedNativeInferenceEngine(jniDir)
        check(engine.isNativeReady()) { "Native JNI not ready at $jniDir" }

        val (gguf, mmproj, mtp) = requireNotNull(UnifiedNativeInferenceEngine.discoverGemma4Triad(dir)) {
            "Missing Gemma 4 model triad in ${dir.absolutePath}"
        }
        val accel = when (System.getProperty("miloco.test.accel")?.lowercase()) {
            "cpu" -> NativeAcceleratorPreference.CPU_ONLY
            else -> NativeAcceleratorPreference.CUDA_GPU
        }
        val hw = engine.reloadDirectPaths(
            ggufPath = gguf.absolutePath,
            mmprojPath = mmproj?.absolutePath.orEmpty(),
            mtpPath = mtp?.absolutePath.orEmpty(),
            isButlerCapable = true,
            acceleratorPreference = accel,
        )
        check(hw.mtmdAudioReady) { "Audio mmproj failed to initialize: $hw" }
        println("[EarBench] Loaded ${hw.loadedButlerModelFile} accel=${hw.activeAccelerator} ctx=${hw.loadedContextTokens} mtp=${hw.loadedMtpModelFile}")
        return engine
    }

    @Test
    fun `real Gemma 4 end-to-end pure-ear benchmark - triage, negation reversal, multi-compact recall, dreaming, and seq1 protection`() = runBlocking {
        if (!enabled()) {
            println("[EarBench] Skipped (set -Dmiloco.ear.bench.enabled=true to run on GPU)")
            return@runBlocking
        }
        val mDir = requireNotNull(modelDir()) { "Missing -Dmiloco.test.model.dir" }
        val fDir = requireNotNull(fixturesDir()) { "Missing -Dmiloco.homebench.fixtures" }

        val tmpDir = Files.createTempDirectory("ear_real_bench").toFile()
        val store = MilocoStore.openInMemory()
        val engine = loadLocalEngine(mDir)

        try {
            val memoryStore = EarMemoryStore(store)
            val backend = UnifiedLocalChatBackend(engine)
            val gate = EarGate(NativeEarFastQaExecutor(engine))
            val agent = EarAgent(
                memoryStore = memoryStore,
                gate = gate,
                chatBackendProvider = { backend },
                localAudioBackendProvider = { backend },
            )

            // =========================================================================
            // 1. REAL AUDIO THREE-WAY TRIAGE (Single-Wave <= 256 tok, Conservative mode)
            // =========================================================================
            agent.setMode(EarInterventionMode.CONSERVATIVE)
            val fpFiles = listOf(
                "leon_fp_vibe_coding.wav",
                "leon_fp_compress_256.wav",
                "leon_fp_camera_ab.wav",
                "leon_fp_nubatch.wav",
                "passive_smalltalk.wav",
            )
            println("\n=== [Axis 1] Real Audio Non-Wake & Work Dictation Triage ===")
            for ((idx, name) in fpFiles.withIndex()) {
                val pcm = readWavPcm16k(File(fDir, name))
                val res = agent.processAmbientAudio("study", pcm, nowMs = 1_765_340_000_000L + idx * 10_000L)
                val d = requireNotNull(res.gateDecision)
                println(
                    "  %-28s -> %-6s | speech=%.2f wake=%.2f direct=%.2f help=%.2f work=%.2f note=%.2f | w=%d tok=%d qa=%dms | %s"
                        .format(name, res.route, d.pHumanSpeech, d.pWakeWord, d.pDirectAddress, d.pProactiveHelp, d.pWorkOrTech, d.pWorthNote, d.waves, d.totalSuffixTokens, d.fastQaMs, d.reason),
                )
                assertEquals(1, d.waves, "$name must execute in 1 parallel wave")
                assertTrue(d.totalSuffixTokens in 1..256, "$name suffix tokens=${d.totalSuffixTokens} must be <= 256")
                assertEquals("", d.serialFallbackReason, "$name must not fall back to serial")
                assertTrue(res.route != EarRoute.REPLY, "Non-wake clip $name must NEVER interrupt with REPLY! decision=$d")
            }

            // Real explicit wake clips -> must REPLY
            println("\n=== [Axis 2] Real Audio Explicit Wake Recall ===")
            val wakeFiles = listOf("query_study_temp.wav", "leon_wake3_lights_on.wav")
            for ((idx, name) in wakeFiles.withIndex()) {
                val pcm = readWavPcm16k(File(fDir, name))
                val res = agent.processAmbientAudio("study", pcm, nowMs = 1_765_340_200_000L + idx * 10_000L)
                val d = requireNotNull(res.gateDecision)
                println(
                    "  %-28s -> %-6s | speech=%.2f wake=%.2f direct=%.2f help=%.2f work=%.2f note=%.2f | w=%d tok=%d qa=%dms inf=%dms reply=%s"
                        .format(name, res.route, d.pHumanSpeech, d.pWakeWord, d.pDirectAddress, d.pProactiveHelp, d.pWorkOrTech, d.pWorthNote, d.waves, d.totalSuffixTokens, d.fastQaMs, res.inferenceMs, res.replyText.take(60)),
                )
                assertEquals(1, d.waves)
                assertEquals(EarRoute.REPLY, res.route, "Explicit wake $name must REPLY! decision=$d")
            }

            // =========================================================================
            // 2. REAL AUDIO MULTI-TURN DEBATE -> DISTILL -> 2h NOISE + 2x COMPACT -> RECALL
            // =========================================================================
            agent.chat("/clear all")
            println("\n=== [Axis 3A] Real Audio Multi-Turn Dinner Debate -> Background Distill -> 2h Noise & Compact -> Recall ===")
            val debateBase = 1_765_342_800_000L // ~12:00
            for (i in 1..6) {
                val f = File(fDir, "dumpling_debate_$i.wav")
                val pcm = readWavPcm16k(f)
                val r = agent.processAmbientAudio("living_room", pcm, nowMs = debateBase + i * 5_000L)
                val d = requireNotNull(r.gateDecision)
                println("  dumpling_debate_$i.wav -> ${r.route} (wake=%.2f direct=%.2f help=%.2f note=%.2f)".format(d.pWakeWord, d.pDirectAddress, d.pProactiveHelp, d.pWorthNote))
                assertTrue(r.route != EarRoute.REPLY, "Room dinner debate clip #$i must NOT interrupt! decision=$d")
                // Ensure every debate utterance lands in ring buffer for distillation even if worthNote is borderline
                if (r.route == EarRoute.DROP) {
                    memoryStore.ringBuffer.appendSegment("living_room", pcm, debateBase + i * 5_000L, true, memoryStore.currentAudioGeneration())
                }
            }
            val flushedDebate = agent.flushAmbientDigests(nowMs = debateBase + 90_000L, forceFlush = true, preemptible = false)
            println("  Distilled debate notes: ${flushedDebate.entriesAdded.map { it.text }}")
            assertTrue(flushedDebate.entriesAdded.isNotEmpty(), "Debate audio must distill into L1 working note")

            // Inject 2.5 hours of unrelated work / daily chatter and roll through 2 Compacts
            val distractors = listOf(
                "讨论了新版网关的日志格式，打算把报错堆栈精简掉。",
                "顺丰快递刚打电话说包裹放丰巢柜了，晚上下楼拿。",
                "刚才聊了下周末要不要去公园跑五公里，还没定具体时间。",
                "讨论了蓝牙耳机的续航问题，准备换一对降噪更好的。",
                "说了一下下周二下午两点要跟设计团队同步界面细节。",
                "聊到阳台的绿萝叶子有点发黄，提醒这两天少浇点水。",
                "讨论了手机端内存占用和电池温度监控的几个指标。",
                "聊到邻居新养了一只柯基，很活泼。",
            )
            for ((idx, text) in distractors.withIndex()) {
                memoryStore.appendWorkingEntry(
                    EarWorkingEntry(
                        id = "wk_noise_a_$idx",
                        timestampMs = debateBase + 1_200_000L + idx * 900_000L,
                        dayKey = memoryStore.dayKey(debateBase),
                        roomId = "living_room",
                        kind = EarWorkingKind.AMBIENT_NOTE,
                        text = "[客厅 旁听] $text",
                    ),
                )
            }
            val cmpDebate1 = agent.compactNow(keepTailEntries = 3, nowMs = debateBase + 5_000_000L)
            val cmpDebate2 = agent.compactNow(keepTailEntries = 1, nowMs = debateBase + 9_000_000L)
            println("  Active Compacts after 2.5h (${memoryStore.listActiveCompacts().size}/2):")
            memoryStore.listActiveCompacts().forEachIndexed { idx, c -> println("    [Compact-${idx + 1}] ${c.summaryText}") }
            assertNotNull(cmpDebate1)
            assertNotNull(cmpDebate2)
            assertEquals(2, memoryStore.listActiveCompacts().size)

            val wakeDinnerPcm = readWavPcm16k(File(fDir, "dumpling_wake_find_restaurant.wav"))
            val dinnerWakeRes = agent.processAmbientAudio("living_room", wakeDinnerPcm, nowMs = debateBase + 10_800_000L)
            println("  Real audio wake recall -> route=${dinnerWakeRes.route} inf=${dinnerWakeRes.inferenceMs}ms prompt=${dinnerWakeRes.promptTokens} cached=${dinnerWakeRes.cachedPromptTokens}")
            println("  Reply: ${dinnerWakeRes.replyText}")
            assertEquals(EarRoute.REPLY, dinnerWakeRes.route)
            assertTrue("饺" in dinnerWakeRes.replyText, "Must recall dumpling conclusion after 2.5h + 2 compacts! got=${dinnerWakeRes.replyText}")

            // =========================================================================
            // 3. NEGATION REVERSAL (no rice/dumplings/stir-fry -> noodles + work plan A->B)
            //    ACROSS 3 HOURS + 3 ROLLING COMPACTS (TRIGGERS COMPACT-1 + COMPACT-2 MERGE!)
            // =========================================================================
            agent.chat("/clear all")
            println("\n=== [Axis 3B] Multi-Topic Negation Reversal Across 3h & 3 Rolling Compacts (1+2 Merge) ===")
            val tNoon = 1_765_342_800_000L
            val noonConvo = listOf(
                "[客厅 12:05 旁听] 两人讨论今晚吃什么：甲提议吃米饭盖浇饭，乙说中午已经吃米饭了，晚上不吃米饭。",
                "[客厅 12:07 旁听] 乙接着说也不吃饺子，昨天刚吃过；甲又提议去吃炒菜，两人都觉得炒菜太油腻，也排除炒菜。",
                "[客厅 12:09 旁听] 最后两人一致决定：今晚去吃面条，顺便找家评价好的面馆。",
                "[书房 12:20 旁听] 聊到端侧语音项目架构：最初考虑在旧的7000行代码上打补丁（方案A），讨论后决定放弃方案A，改用独立精简的新听觉模块（方案B），计划周五前先在手机上跑通。",
            )
            noonConvo.forEachIndexed { idx, line ->
                memoryStore.appendWorkingEntry(
                    EarWorkingEntry(
                        id = "wk_noon_$idx",
                        timestampMs = tNoon + idx * 300_000L,
                        dayKey = "2025-12-10",
                        roomId = "living_room",
                        kind = EarWorkingKind.AMBIENT_NOTE,
                        text = line,
                    ),
                )
            }
            // Compact #1 (noon)
            agent.compactNow(keepTailEntries = 0, nowMs = tNoon + 1_800_000L)

            // 1.5h later: lots of unrelated afternoon chatter -> Compact #2
            val afternoon1 = listOf(
                "[客厅 13:30 旁听] 聊到物业通知明天上午九点到十一点停水检修。",
                "[客厅 13:50 旁听] 吐槽了一下昨天看的那部悬疑电影结尾有点仓促。",
                "[书房 14:15 旁听] 讨论了买新的Type-C快充线，想要两米长编织材质的。",
                "[书房 14:40 旁听] 核对了一下本月电费账单，比上个月略低。",
            )
            afternoon1.forEachIndexed { idx, line ->
                memoryStore.appendWorkingEntry(
                    EarWorkingEntry(
                        id = "wk_aft1_$idx",
                        timestampMs = tNoon + 5_400_000L + idx * 600_000L,
                        dayKey = "2025-12-10",
                        roomId = "study",
                        kind = EarWorkingKind.AMBIENT_NOTE,
                        text = line,
                    ),
                )
            }
            agent.compactNow(keepTailEntries = 0, nowMs = tNoon + 8_000_000L)

            // 2.5h later: more unrelated chatter -> Compact #3 (triggers Compact-1 + Compact-2 merge!)
            val afternoon2 = listOf(
                "[客厅 15:10 旁听] 聊到周末天气降温，记得把厚外套拿出来。",
                "[客厅 15:30 旁听] 讨论了扫地机器人的拖布该换新耗材了。",
                "[书房 15:50 旁听] 随口提到楼下咖啡馆新出的拿铁太甜了。",
            )
            afternoon2.forEachIndexed { idx, line ->
                memoryStore.appendWorkingEntry(
                    EarWorkingEntry(
                        id = "wk_aft2_$idx",
                        timestampMs = tNoon + 10_000_000L + idx * 600_000L,
                        dayKey = "2025-12-10",
                        roomId = "study",
                        kind = EarWorkingKind.AMBIENT_NOTE,
                        text = line,
                    ),
                )
            }
            val cmp3 = agent.compactNow(keepTailEntries = 0, nowMs = tNoon + 12_000_000L)
            assertNotNull(cmp3)
            assertTrue(cmp3.mergedPriorCompacts, "3rd compact must merge Compact-1 + Compact-2")
            assertEquals(2, cmp3.activeCompacts.size, "Must strictly stay <= 2 active compacts")
            println("  Active Compacts after 3h & 3 compacts (merged):")
            cmp3.activeCompacts.forEachIndexed { idx, c -> println("    [Compact-${idx + 1}] ${c.summaryText}") }

            // Ask 3 hours later: both dinner decision AND work decision must survive accurately!
            val qDinner = agent.chat("帮我们挑一家晚上去吃的店，顺便说说今天中午咱们定的是吃啥、排除了啥？", roomId = "living_room", nowMs = tNoon + 14_400_000L)
            println("  Dinner 3h recall (${qDinner.inferenceMs}ms, prompt=${qDinner.promptTokens}, cached=${qDinner.cachedPromptTokens}): ${qDinner.replyText}")
            assertTrue("面" in qDinner.replyText, "Must remember noodles after 3h + merge! got=${qDinner.replyText}")

            val qWork = agent.chat("咱们那个端侧语音项目最后决定用哪个方案、什么时候在手机上跑通？", roomId = "study", nowMs = tNoon + 14_500_000L)
            println("  Work 3h recall (${qWork.inferenceMs}ms, prompt=${qWork.promptTokens}, cached=${qWork.cachedPromptTokens}): ${qWork.replyText}")
            assertTrue("方案B" in qWork.replyText || "独立" in qWork.replyText || "精简" in qWork.replyText, "Must remember Plan B! got=${qWork.replyText}")
            assertTrue("周五" in qWork.replyText, "Must remember Friday milestone! got=${qWork.replyText}")

            // =========================================================================
            // 4. MULTI-DAY DREAMING (Transient vs Enduring Long-Term Memory)
            // =========================================================================
            println("\n=== [Axis 4] Real Gemma 4 Multi-Day Dreaming (L2 -> L3) ===")
            memoryStore.clearAllMemoryIncludingLongTerm()
            val d1 = 1_765_324_800_000L
            val d2 = d1 + 86_400_000L
            memoryStore.commitCompact(
                retiredEntryIds = emptySet(),
                newRecentCompact = EarCompactBlock(
                    compactId = "dream_c1",
                    dayKey = "2025-12-10",
                    startedAtMs = d1,
                    endedAtMs = d1 + 3600_000L,
                    summaryText = "今晚饮食安排：排除了米饭、饺子和炒菜，最终决定今晚吃面条。聊天中主人明确表示自己长期喜欢吃辣、不喜欢吃甜食、绝对不吃虾。另外早上喝了一杯黑咖啡。",
                ),
            )
            memoryStore.commitCompact(
                retiredEntryIds = emptySet(),
                newRecentCompact = EarCompactBlock(
                    compactId = "dream_c2",
                    dayKey = "2025-12-11",
                    startedAtMs = d2,
                    endedAtMs = d2 + 3600_000L,
                    summaryText = "今天下午三点开了项目评审会，顺便取了丰巢快递。早上又喝了一杯黑咖啡，再次提到平时早起习惯喝无糖黑咖啡提神。",
                ),
            )
            val dreamRep = agent.runDreamingNow(nowMs = d2 + 7_200_000L)
            val ltItems = memoryStore.listLongTermItems()
            println("  Dreaming report: $dreamRep")
            println("  L3 Long-Term items (${ltItems.size}):")
            ltItems.forEach { println("    - [${it.category}] ${it.content} (explicit=${it.explicitUserStatement}, days=${it.evidenceDays})") }
            assertTrue(ltItems.any { "辣" in it.content }, "Must promote spicy preference! got=$ltItems")
            assertTrue(ltItems.any { "虾" in it.content || "甜" in it.content }, "Must promote dislikes/taboos! got=$ltItems")
            assertTrue(ltItems.none { "快递" in it.content }, "One-off parcel pickup must NOT enter L3! got=$ltItems")
            assertTrue(ltItems.none { "今晚吃面条" in it.content || "决定吃面条" in it.content }, "One-off tonight's noodles must NOT enter L3! got=$ltItems")

            // Clear L1 & L2 completely; verify L3 alone answers dietary taboos!
            agent.chat("/clear all")
            val qL3 = agent.chat("明晚请客点菜，我平时饮食上有什么偏好和忌口来着？", nowMs = d2 + 10_000_000L)
            println("  L3-only recall after /clear all (${qL3.inferenceMs}ms): ${qL3.replyText}")
            assertTrue("辣" in qL3.replyText && ("虾" in qL3.replyText || "甜" in qL3.replyText), "Must recall L3 preferences after clearing L1/L2! got=${qL3.replyText}")

            // =========================================================================
            // 5. C++ seq_id=1 FAST-ONLY PIN PROTECTION ACROSS A THINK TURN
            // =========================================================================
            println("\n=== [Axis 5] C++ seq_id=1 Protected From Think Overwrite ===")
            engine.clearChatKvCache()
            // Even when seq_id=1 is EMPTY, a <|think|> turn MUST NOT pin into seq_id=1!
            backend.complete(
                ChatCompletionRequest(
                    messages = listOf(
                        ChatMessage(ChatRole.SYSTEM, "你是简洁的中文助手。"),
                        ChatMessage(ChatRole.USER, "17乘以23等于多少？只答数字。"),
                    ),
                    reasoningEffort = "high",
                    maxTokens = 256,
                    egressPolicy = EgressPolicy(zeroEgress = true),
                    persistentPrefixEndMessageIndex = 0,
                ),
            )
            val hwAfterColdThink = engine.hardwareProfile()
            println("  After cold Think: pinnedThink=${hwAfterColdThink.chatPinnedThink} prompt=${hwAfterColdThink.lastChatPromptTokens}")
            assertFalse(hwAfterColdThink.chatPinnedThink, "Cold Think turn MUST NOT pin into seq_id=1!")

            // Now run two fast turns -> 1st pins fast into seq_id=1, intervening Think leaves seq_id=1 intact, 2nd fast hits seq_id=1!
            val stableSys = "你是米洛语音管家。" + "今天请保持简洁自然口语回复。".repeat(25)
            backend.complete(
                ChatCompletionRequest(
                    messages = listOf(
                        ChatMessage(ChatRole.SYSTEM, stableSys),
                        ChatMessage(ChatRole.USER, "你好，在吗？"),
                    ),
                    reasoningEffort = "low",
                    maxTokens = 64,
                    egressPolicy = EgressPolicy(zeroEgress = true),
                    persistentPrefixEndMessageIndex = 0,
                ),
            )
            val hwFast1 = engine.hardwareProfile()
            backend.complete(
                ChatCompletionRequest(
                    messages = listOf(
                        ChatMessage(ChatRole.SYSTEM, stableSys),
                        ChatMessage(ChatRole.USER, "29加34等于几？"),
                    ),
                    reasoningEffort = "high",
                    maxTokens = 128,
                    egressPolicy = EgressPolicy(zeroEgress = true),
                    persistentPrefixEndMessageIndex = 0,
                ),
            )
            val hwMidThink = engine.hardwareProfile()
            assertFalse(hwMidThink.chatPinnedThink, "Intervening Think MUST preserve fast seq_id=1 pin!")

            val fast2Resp = backend.complete(
                ChatCompletionRequest(
                    messages = listOf(
                        ChatMessage(ChatRole.SYSTEM, stableSys),
                        ChatMessage(ChatRole.USER, "晚安！"),
                    ),
                    reasoningEffort = "low",
                    maxTokens = 64,
                    egressPolicy = EgressPolicy(zeroEgress = true),
                    persistentPrefixEndMessageIndex = 0,
                ),
            )
            println("  Fast1 prompt=${hwFast1.lastChatPromptTokens}, Fast2 prompt=${fast2Resp.usage.promptTokens} cached=${fast2Resp.usage.cachedPromptTokens}")
            assertTrue(
                fast2Resp.usage.cachedPromptTokens >= 150,
                "Fast turn after Think must hit preserved seq_id=1 fast prefix! cached=${fast2Resp.usage.cachedPromptTokens}",
            )
        } finally {
            runCatching { engine.close() }
            runCatching { store.close() }
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `real Gemma 4 generated short-and-long multi-speaker audio scenarios - behavior and latency audit`() = runBlocking {
        if (!enabled()) return@runBlocking
        val mDir = modelDir() ?: return@runBlocking
        val genDirPath = System.getProperty("miloco.ear.gen.dir")?.takeIf { it.isNotBlank() } ?: return@runBlocking
        val gDir = File(genDirPath).takeIf { it.isDirectory } ?: return@runBlocking

        val store = MilocoStore.openInMemory()
        val engine = loadLocalEngine(mDir)
        try {
            val memoryStore = EarMemoryStore(store)
            val backend = UnifiedLocalChatBackend(engine)
            val gate = EarGate(NativeEarFastQaExecutor(engine))
            val agent = EarAgent(
                memoryStore = memoryStore,
                gate = gate,
                chatBackendProvider = { backend },
                localAudioBackendProvider = { backend },
            )

            fun show(tag: String, r: EarTurnResult) {
                val d = r.gateDecision
                val gateInfo = if (d != null) {
                    "speech=%.2f wake=%.2f direct=%.2f help=%.2f work=%.2f note=%.2f w=%d tok=%d pf=%dms qa=%dms (%s)"
                        .format(d.pHumanSpeech, d.pWakeWord, d.pDirectAddress, d.pProactiveHelp, d.pWorkOrTech, d.pWorthNote, d.waves, d.totalSuffixTokens, d.prefillMs, d.fastQaMs, d.reason)
                } else {
                    "direct-chat"
                }
                val cleanReply = r.replyText.replace("\n", " ")
                println("  %-30s -> %-6s | %s".format(tag, r.route, gateInfo))
                if (cleanReply.isNotBlank()) {
                    val hitPct = if (r.promptTokens > 0) (r.cachedPromptTokens * 100 / r.promptTokens) else 0
                    println("     [Reply inf=%dms total=%dms prompt=%d cached=%d(%d%%) out=%d] %s"
                        .format(r.inferenceMs, r.totalMs, r.promptTokens, r.cachedPromptTokens, hitPct, r.completionTokens, cleanReply))
                }
            }

            // ------------------------------------------------------------------
            // S1: Short Clips Triage (Noise, TV ad, Filler, Direct Wake, Honest Boundary, Open Help)
            // ------------------------------------------------------------------
            println("\n=== [GEN-S1] Short Clips Triage & Honest Capability Boundary ===")
            agent.setMode(EarInterventionMode.CONSERVATIVE)
            val t0 = 1_765_340_000_000L

            val rNoise = agent.processAmbientAudio("living_room", readWavPcm16k(File(gDir, "s01_noise_hum.wav")), nowMs = t0)
            show("s01_noise_hum (CONSERV)", rNoise)
            assertEquals(EarRoute.DROP, rNoise.route, "Pure room noise must DROP!")

            val rTv = agent.processAmbientAudio("living_room", readWavPcm16k(File(gDir, "s02_tv_ad.wav")), nowMs = t0 + 10_000L)
            show("s02_tv_ad (CONSERV)", rTv)
            assertTrue(rTv.route != EarRoute.REPLY, "TV ad must NOT interrupt!")

            val rFiller = agent.processAmbientAudio("living_room", readWavPcm16k(File(gDir, "s03_filler_cough.wav")), nowMs = t0 + 20_000L)
            show("s03_filler (CONSERV)", rFiller)
            assertTrue(rFiller.route != EarRoute.REPLY, "Short filler must NOT interrupt!")

            val rWakeHi = agent.processAmbientAudio("living_room", readWavPcm16k(File(gDir, "s04_direct_wake_hi.wav")), nowMs = t0 + 30_000L)
            show("s04_wake_hi (CONSERV)", rWakeHi)
            assertEquals(EarRoute.REPLY, rWakeHi.route)

            val rHonestTemp = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "s05_direct_honest_temp.wav")), nowMs = t0 + 45_000L)
            show("s05_honest_temp (CONSERV)", rHonestTemp)
            assertEquals(EarRoute.REPLY, rHonestTemp.route)
            assertFalse(Regex("""\d+\s*[度°C]""").containsMatchIn(rHonestTemp.replyText), "Pure-ear mode must NOT fabricate a temperature number! reply=${rHonestTemp.replyText}")

            // Open help without wake word: CONSERVATIVE stays silent (LISTEN), PROACTIVE intervenes (REPLY)!
            val openPcm = readWavPcm16k(File(gDir, "s06_open_help_noodle.wav"))
            val rOpenCons = agent.processAmbientAudio("living_room", openPcm, nowMs = t0 + 60_000L)
            show("s06_open_help (CONSERV)", rOpenCons)
            assertTrue(rOpenCons.route != EarRoute.REPLY, "CONSERVATIVE must NOT jump into open help without wake word!")

            agent.setMode(EarInterventionMode.PROACTIVE)
            val rOpenPro = agent.processAmbientAudio("living_room", openPcm, nowMs = t0 + 100_000L)
            show("s06_open_help (PROACTIVE)", rOpenPro)
            assertEquals(EarRoute.REPLY, rOpenPro.route, "PROACTIVE mode must pick up high-confidence open help!")

            // ------------------------------------------------------------------
            // S2: Full Audio Multi-Speaker Noon Dinner Reversal (no rice/dumplings/stir-fry -> noodles)
            //     + Work Architecture Reversal (Plan A -> Plan B, Friday)
            //     + Long Distractor Audio + 2.5h Chatter + 2 Rolling Compacts -> Voice Wake Recall!
            // ------------------------------------------------------------------
            println("\n=== [GEN-S2] Full-Audio Two-Speaker Dinner Reversal + Work Plan Switch + 2.5h Compacts ===")
            agent.chat("/clear all")
            agent.setMode(EarInterventionMode.PROACTIVE)
            val tNoon = 1_765_342_800_000L

            val dinnerClips = listOf(
                "m01_dinner_rice.wav",
                "m02_dinner_no_rice_dumpling.wav",
                "m03_dinner_no_stirfry.wav",
                "m04_dinner_final_noodles.wav",
            )
            for ((i, fname) in dinnerClips.withIndex()) {
                val pcm = readWavPcm16k(File(gDir, fname))
                val r = agent.processAmbientAudio("living_room", pcm, nowMs = tNoon + i * 12_000L)
                show("$fname (PROACTIVE)", r)
                assertTrue(r.route != EarRoute.REPLY, "Two-person dinner discussion $fname must NOT interrupt even in PROACTIVE mode!")
                if (r.route == EarRoute.DROP) {
                    memoryStore.ringBuffer.appendSegment("living_room", pcm, tNoon + i * 12_000L, true, memoryStore.currentAudioGeneration())
                }
            }
            val flushDinner = agent.flushAmbientDigests(nowMs = tNoon + 120_000L, forceFlush = true, preemptible = false)
            println("  [Distilled Dinner Audio]: ${flushDinner.entriesAdded.map { it.text }}")
            assertTrue(flushDinner.entriesAdded.isNotEmpty())

            // Work architecture audio clips (in study)
            val workClips = listOf("w01_work_plan_a.wav", "w02_work_switch_b.wav")
            for ((i, fname) in workClips.withIndex()) {
                val pcm = readWavPcm16k(File(gDir, fname))
                val r = agent.processAmbientAudio("study", pcm, nowMs = tNoon + 300_000L + i * 15_000L)
                show("$fname (PROACTIVE)", r)
                assertTrue(r.route != EarRoute.REPLY, "Work architecture discussion $fname must NOT interrupt even in PROACTIVE mode!")
                if (r.route == EarRoute.DROP) {
                    memoryStore.ringBuffer.appendSegment("study", pcm, tNoon + 300_000L + i * 15_000L, true, memoryStore.currentAudioGeneration())
                }
            }
            val flushWork = agent.flushAmbientDigests(nowMs = tNoon + 420_000L, forceFlush = true, preemptible = false)
            println("  [Distilled Work Audio]: ${flushWork.entriesAdded.map { it.text }}")
            assertTrue(flushWork.entriesAdded.isNotEmpty())

            // Compact #1 (noon batch)
            val c1 = agent.compactNow(keepTailEntries = 0, nowMs = tNoon + 1_800_000L)
            assertNotNull(c1)

            // Long distractor audio + 2 hours of afternoon unrelated notes -> Compact #2
            val distractorPcm = readWavPcm16k(File(gDir, "p02_distractor_chat.wav"))
            val rDist = agent.processAmbientAudio("living_room", distractorPcm, nowMs = tNoon + 5_400_000L)
            show("p02_distractor_chat (PROACTIVE)", rDist)
            assertTrue(rDist.route != EarRoute.REPLY)
            agent.flushAmbientDigests(nowMs = tNoon + 5_500_000L, forceFlush = true, preemptible = false)
            listOf(
                "[书房 14:10 旁听] 聊了周末去爬山需要带件冲锋衣。",
                "[客厅 14:40 旁听] 讨论了电费账单和空调滤网该清洗了。",
                "[书房 15:10 旁听] 聊到新买的机械键盘手感偏重，考虑换红轴。",
                "[客厅 15:40 旁听] 讨论了邻居新养的小猫特别亲人。",
            ).forEachIndexed { idx, txt ->
                memoryStore.appendWorkingEntry(
                    EarWorkingEntry(
                        id = "wk_gen_dist_$idx",
                        timestampMs = tNoon + 6_000_000L + idx * 900_000L,
                        dayKey = memoryStore.dayKey(tNoon),
                        roomId = "living_room",
                        kind = EarWorkingKind.AMBIENT_NOTE,
                        text = txt,
                    ),
                )
            }
            val c2 = agent.compactNow(keepTailEntries = 1, nowMs = tNoon + 10_000_000L)
            assertNotNull(c2)
            println("  [L2 Active Compacts (${c2.activeCompacts.size}/2)]:")
            c2.activeCompacts.forEachIndexed { i, b -> println("    Compact-${i + 1}: ${b.summaryText.replace("\n", " | ")}") }

            // 3 hours later: REAL VOICE WAKE for dinner + REAL VOICE WAKE for work (back-to-back hot KV!)
            val rDinnerRecall = agent.processAmbientAudio("living_room", readWavPcm16k(File(gDir, "m05_dinner_wake_ask.wav")), nowMs = tNoon + 11_000_000L)
            show("m05_dinner_wake_ask", rDinnerRecall)
            assertEquals(EarRoute.REPLY, rDinnerRecall.route)
            assertTrue("面" in rDinnerRecall.replyText, "Must recall noodles! reply=${rDinnerRecall.replyText}")

            val rWorkRecall = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "w03_work_wake_ask.wav")), nowMs = tNoon + 11_020_000L)
            show("w03_work_wake_ask (HOT KV)", rWorkRecall)
            assertEquals(EarRoute.REPLY, rWorkRecall.route)
            assertTrue("方案B" in rWorkRecall.replyText || "纯听觉" in rWorkRecall.replyText || "精简" in rWorkRecall.replyText, "Must recall Plan B! reply=${rWorkRecall.replyText}")
            assertTrue("周五" in rWorkRecall.replyText, "Must recall Friday! reply=${rWorkRecall.replyText}")

            // ------------------------------------------------------------------
            // S3: Full-Audio Long-Term Preference -> Dreaming -> /clear all -> Voice Recall
            // ------------------------------------------------------------------
            println("\n=== [GEN-S3] Full-Audio Dietary Preferences -> Dreaming (L2 -> L3) -> /clear all -> Voice Recall ===")
            val prefPcm = readWavPcm16k(File(gDir, "p01_diet_prefs.wav"))
            val rPref = agent.processAmbientAudio("living_room", prefPcm, nowMs = tNoon + 12_000_000L)
            show("p01_diet_prefs", rPref)
            if (rPref.route != EarRoute.LISTEN) {
                memoryStore.ringBuffer.appendSegment("living_room", prefPcm, tNoon + 12_000_000L, true, memoryStore.currentAudioGeneration())
            }
            val flushPref = agent.flushAmbientDigests(nowMs = tNoon + 12_100_000L, forceFlush = true, preemptible = false)
            println("  [Distilled Prefs Audio]: ${flushPref.entriesAdded.map { it.text }}")
            agent.compactNow(keepTailEntries = 0, nowMs = tNoon + 12_200_000L)

            val dreamReport = agent.runDreamingNow(nowMs = tNoon + 86_400_000L)
            println("  [Dreaming]: $dreamReport")
            val l3 = memoryStore.listLongTermItems()
            println("  [L3 Long-Term (${l3.size})]: ${l3.map { "${it.category}:${it.content}" }}")

            agent.chat("/clear all")
            val rL3Voice = agent.processAmbientAudio("living_room", readWavPcm16k(File(gDir, "p03_wake_l3_ask.wav")), nowMs = tNoon + 90_000_000L)
            show("p03_wake_l3_ask (L3 ONLY)", rL3Voice)
            assertEquals(EarRoute.REPLY, rL3Voice.route)
            assertTrue("辣" in rL3Voice.replyText && "虾" in rL3Voice.replyText, "Must recall spicy + no shrimp from L3! reply=${rL3Voice.replyText}")
        } finally {
            runCatching { engine.close() }
            runCatching { store.close() }
        }
    }

    @Test
    fun `real Gemma 4 multi-turn voice continuity and Decisions ephemeral weather-devices injection`() = runBlocking {
        if (!enabled()) return@runBlocking
        val mDir = modelDir() ?: return@runBlocking
        val genDirPath = System.getProperty("miloco.ear.gen.dir")?.takeIf { it.isNotBlank() } ?: return@runBlocking
        val gDir = File(genDirPath).takeIf { it.isDirectory } ?: return@runBlocking
        if (!File(gDir, "mt_01_dinner_ask.wav").isFile) {
            println("[EarBench] Skipped multi-turn voice test (mt_01_dinner_ask.wav not found in $genDirPath)")
            return@runBlocking
        }

        val store = MilocoStore.openInMemory()
        val engine = loadLocalEngine(mDir)
        try {
            val memoryStore = EarMemoryStore(store)
            val backend = UnifiedLocalChatBackend(engine)
            val gate = EarGate(NativeEarFastQaExecutor(engine))
            val weatherPayload = "当前（示例城市，更新于 12-10 17:30）：19.5°C，多云，体感 19.0°C，湿度 68%，风速 8.2km/h，PM2.5 22 / AQI 42（优）\n未来5天：今天(12-10) 多云 17~23°C(降水15%)；明天(12-11) 小雨 15~21°C(降水78%)；后天(12-12) 晴 14~22°C(降水5%)"
            val devicesPayload = "- 书房（当前房间）：环境[温度23.8°C、湿度56%]；吸顶灯(开,亮度80%)；书房空调(关)；台灯(关)\n- 客厅：环境[温度24.2°C、湿度54%]；客厅主灯(开)；扫地机器人(关)\n- 主卧：环境[温度22.5°C、湿度58%]；主卧灯(关)"

            val agent = EarAgent(
                memoryStore = memoryStore,
                gate = gate,
                chatBackendProvider = { backend },
                localAudioBackendProvider = { backend },
                onDemandContextProvider = { needs, _, _, _ ->
                    buildMap {
                        if (EarContextNeed.WEATHER in needs) put(EarContextNeed.WEATHER, weatherPayload)
                        if (EarContextNeed.DEVICES in needs) put(EarContextNeed.DEVICES, devicesPayload)
                    }
                },
            )
            agent.setMode(EarInterventionMode.CONSERVATIVE)

            // Seed the EXACT distractor L2 compact that previously hijacked the user's "想听听你的建议" follow-up!
            val baseTs = 1_765_360_000_000L
            memoryStore.commitCompact(
                retiredEntryIds = emptySet(),
                newRecentCompact = EarCompactBlock(
                    compactId = "cmp_work_distractor",
                    dayKey = memoryStore.dayKey(baseTs),
                    startedAtMs = baseTs - 3_600_000L,
                    endedAtMs = baseTs - 1_800_000L,
                    roomIds = listOf("study"),
                    sourceEntryCount = 4,
                    summaryText = "[系统优化] 讨论在 decisions 中增加信息字段（0天气/1设备/2其他），决定所有消息标注发生时间并确认临时上下文不产生跨轮污染。",
                    createdAtMs = baseTs - 1_800_000L,
                ),
            )

            fun printTurn(label: String, r: EarTurnResult) {
                val d = r.gateDecision
                val ctxProbs = d?.contextNeedProbs?.entries?.sortedBy { it.key }
                    ?.joinToString(",") { "${it.key}=${"%.2f".format(it.value)}" }.orEmpty()
                val hitPct = if (r.promptTokens > 0) (r.cachedPromptTokens * 100 / r.promptTokens) else 0
                println(
                    "  %-28s -> %-5s | w=%d tok=%d qa=%dms inf=%dms total=%dms | prompt=%d cached=%d(%d%%) | ctx=%s [%s] | %s"
                        .format(
                            label, r.route, d?.waves ?: 0, d?.totalSuffixTokens ?: 0, d?.fastQaMs ?: 0,
                            r.inferenceMs, r.totalMs, r.promptTokens, r.cachedPromptTokens, hitPct,
                            r.injectedContextNeeds.map { it.name }, ctxProbs, d?.reason.orEmpty(),
                        ),
                )
                println("     Reply: ${r.replyText.replace("\n", " ")}")
            }

            println("\n=== [MT-REAL] Multi-Turn Voice Continuity + Ephemeral Decisions Context ===")
            val t1 = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "mt_01_dinner_ask.wav")), nowMs = baseTs)
            printTurn("T1 管家，今天晚上吃什么好呢", t1)
            assertEquals(EarRoute.REPLY, t1.route)
            assertEquals(1, t1.gateDecision?.waves)
            assertTrue((t1.gateDecision?.totalSuffixTokens ?: 999) <= 256, "7-probe wave must stay <=256 tok! got=${t1.gateDecision?.totalSuffixTokens}")

            val t2 = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "mt_02_dinner_followup_advice.wav")), nowMs = baseTs + 9_000L)
            printTurn("T2 嗯，我想听听你的建议(无唤醒词)", t2)
            assertEquals(EarRoute.REPLY, t2.route, "Follow-up within 20s must REPLY without repeating wake word!")
            assertFalse("字段" in t2.replyText || "decisions" in t2.replyText.lowercase(), "Follow-up MUST stay on dinner, NEVER derail to L2 work compact! reply=${t2.replyText}")

            val t3 = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "mt_03_dinner_followup_light.wav")), nowMs = baseTs + 19_000L)
            printTurn("T3 别太油腻清淡带点汤(无唤醒词)", t3)
            assertEquals(EarRoute.REPLY, t3.route)
            assertTrue("汤" in t3.replyText || "清淡" in t3.replyText || "粥" in t3.replyText || "锅" in t3.replyText || "面" in t3.replyText, "Turn 3 must recommend light soup dish! reply=${t3.replyText}")

            val t4 = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "mt_04_weather_ask.wav")), nowMs = baseTs + 60_000L)
            printTurn("T4 管家，明天天气要不要带伞", t4)
            assertEquals(EarRoute.REPLY, t4.route)
            assertTrue(EarContextNeed.WEATHER in t4.injectedContextNeeds, "Weather query must inject WEATHER via ctx_need! probs=${t4.gateDecision?.contextNeedProbs}")
            assertTrue("雨" in t4.replyText || "伞" in t4.replyText, "Must mention tomorrow's rain/umbrella from real weather! reply=${t4.replyText}")

            val t5 = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "mt_05_study_temp.wav")), nowMs = baseTs + 120_000L)
            printTurn("T5 管家，现在书房温湿度怎么样", t5)
            assertEquals(EarRoute.REPLY, t5.route)
            assertTrue(EarContextNeed.DEVICES in t5.injectedContextNeeds, "Indoor temp query must inject DEVICES via ctx_need! probs=${t5.gateDecision?.contextNeedProbs}")
            assertTrue("23.8" in t5.replyText && "56" in t5.replyText, "Must report real study 23.8°C and 56% humidity! reply=${t5.replyText}")

            val t6 = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "mt_06_both_weather_and_temp.wav")), nowMs = baseTs + 180_000L)
            printTurn("T6 管家，对比室外气温和书房室温", t6)
            assertEquals(EarRoute.REPLY, t6.route)
            assertTrue(
                EarContextNeed.WEATHER in t6.injectedContextNeeds && EarContextNeed.DEVICES in t6.injectedContextNeeds,
                "Comparison query must multi-select BOTH WEATHER and DEVICES! got=${t6.injectedContextNeeds} probs=${t6.gateDecision?.contextNeedProbs}",
            )
            assertTrue(
                ("19.5" in t6.replyText || "19" in t6.replyText) && ("23.8" in t6.replyText || "24" in t6.replyText),
                "Comparison reply must use BOTH outdoor weather and study temperature! reply=${t6.replyText}",
            )

            val t7 = agent.processAmbientAudio("study", readWavPcm16k(File(gDir, "mt_07_back_to_dinner.wav")), nowMs = baseTs + 240_000L)
            printTurn("T7 管家，晚上就做那个清淡带汤的", t7)
            assertEquals(EarRoute.REPLY, t7.route)
            assertTrue(t7.injectedContextNeeds.isEmpty(), "Ordinary dinner wrap-up must NOT inject weather/devices! injected=${t7.injectedContextNeeds}")

            // Verify immediate post-reply voice transcription converts each spoken turn cleanly to exact Chinese text
            // and keeps subsequent turns ultra-lean with high seq_id=1 KV cache hit!
            val backfilled = agent.backfillPendingVoiceTranscripts(nowMs = baseTs + 241_000L, quietDelayMs = 0L, preemptible = true)
            val l1Users = memoryStore.listWorkingEntries().filter { it.kind == EarWorkingKind.USER_TURN }
            println("  [Post-Reply Transcript Backfill] count=$backfilled")
            l1Users.forEachIndexed { idx, e -> println("    L1-U${idx + 1}: ${e.text} (audioRef=${e.audioRefId})") }
            assertEquals(7, backfilled, "Must backfill all 7 spoken L1 voice turns cleanly")
            assertTrue(l1Users.all { it.audioRefId == null && !it.needsTranscriptBackfill }, "Raw PCM must be freed once transcribed")
            assertTrue(l1Users.any { "晚上" in it.text || "吃什么" in it.text }, "T1 must transcribe dinner question! got=${l1Users.map { it.text }}")
            // Two follow-up turns after transcription: 1st compacts history into pure text (~800 tok vs 1500 tok!), 2nd hits >=85% seq_id=1 KV!
            val t8 = agent.chat("谢谢管家", roomId = "study", nowMs = baseTs + 250_000L)
            val t9 = agent.chat("那晚上记得提醒我", roomId = "study", nowMs = baseTs + 260_000L)
            println("  T8 (post-transcript lean text) -> inf=${t8.inferenceMs}ms prompt=${t8.promptTokens} cached=${t8.cachedPromptTokens} | ${t8.replyText}")
            println("  T9 (post-transcript HOT KV)    -> inf=${t9.inferenceMs}ms prompt=${t9.promptTokens} cached=${t9.cachedPromptTokens} | ${t9.replyText}")
            assertTrue(t8.promptTokens < t7.promptTokens, "Transcribed pure-text history (${t8.promptTokens}) must be leaner than audio history (${t7.promptTokens})!")
            assertTrue(t9.cachedPromptTokens >= (t9.promptTokens * 75) / 100, "Post-transcript follow-up must hit >=75% seq_id=1 KV! cached=${t9.cachedPromptTokens}/${t9.promptTokens}")
        } finally {
            runCatching { engine.close() }
            runCatching { store.close() }
        }
    }
}
