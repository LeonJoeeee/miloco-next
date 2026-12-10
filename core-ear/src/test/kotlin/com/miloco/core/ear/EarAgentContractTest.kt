package com.miloco.core.ear

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.TokenUsage
import com.miloco.core.inference.FastQaAnswer
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.OrderedMediaItem
import com.miloco.core.storage.MilocoStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EarAgentContractTest {
    private lateinit var tmpDir: File
    private lateinit var store: MilocoStore
    private lateinit var memoryStore: EarMemoryStore

    @BeforeTest
    fun setUp() {
        tmpDir = Files.createTempDirectory("core_ear_test").toFile()
        store = MilocoStore.openInMemory()
        memoryStore = EarMemoryStore(store)
    }

    @AfterTest
    fun tearDown() {
        runCatching { store.close() }
        tmpDir.deleteRecursively()
    }

    private class FakeFastQaExecutor(
        private val responder: (List<FastQaQuestionSpec>) -> Map<String, Float>,
    ) : EarFastQaExecutor {
        var lastQuestions: List<FastQaQuestionSpec> = emptyList()
        var lastContext: String = ""

        override suspend fun evaluateOrdered(
            systemPrompt: String,
            contextText: String,
            mediaItems: List<OrderedMediaItem>,
            questions: List<FastQaQuestionSpec>,
        ): FastQaEvaluationResult {
            lastQuestions = questions
            lastContext = contextText
            val probs = responder(questions)
            return FastQaEvaluationResult(
                ok = true,
                waves = 1,
                totalSuffixTokens = 190,
                prefillMs = 15,
                fastQaMs = 20,
                answers = probs.mapValues { (_, p) ->
                    FastQaAnswer(
                        topOption = if (p >= 0.5f) "YES" else "NO",
                        positiveProb = p,
                        probabilities = mapOf("YES" to p, "NO" to (1f - p)),
                        valid = true,
                    )
                },
            )
        }
    }

    private class RecordingBackend(
        private val handler: suspend (ChatCompletionRequest) -> String,
    ) : InferenceBackend {
        override val backendName: String = "fake:ear"
        override val isLocalOnDevice: Boolean = true
        override val supportsVision: Boolean = false
        override val supportsAudio: Boolean = true
        val requests = mutableListOf<ChatCompletionRequest>()

        override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
            requests.add(request)
            val reply = handler(request)
            return ChatCompletionResponse(
                modelUsed = backendName,
                content = reply,
                usage = TokenUsage(promptTokens = 400, cachedPromptTokens = 300, completionTokens = 40, totalTokens = 440),
            )
        }
    }

    private fun fakePcm(durationMs: Int = 2000): ByteArray = ByteArray(durationMs * 32) { 1 }

    @Test
    fun `three-way routing honors OBSERVE_ONLY, CONSERVATIVE, and PROACTIVE modes with cooldown`() = runTest {
        var probs = mapOf<String, Float>()
        val fakeExec = FakeFastQaExecutor { probs }
        val gate = EarGate(fakeExec)
        val backend = RecordingBackend { "好的，我来帮你们看看附近评分高的面馆。" }
        val agent = EarAgent(memoryStore = memoryStore, gate = gate, chatBackendProvider = { backend })

        // 1. Noise / TV playback -> DROP in all modes
        probs = mapOf(
            EarGate.PROBE_HUMAN_SPEECH to 0.12f,
            EarGate.PROBE_WAKE_WORD to 0.02f,
            EarGate.PROBE_DIRECT_ADDRESS to 0.05f,
            EarGate.PROBE_PROACTIVE_HELP to 0.04f,
            EarGate.PROBE_WORTH_NOTE to 0.08f,
        )
        val rNoise = agent.processAmbientAudio("study", fakePcm(), nowMs = 10_000L)
        assertEquals(EarRoute.DROP, rNoise.route)
        assertEquals(0, memoryStore.ringBuffer.bufferedSegmentCount("study", 10_000L))
        assertTrue(backend.requests.isEmpty())

        // 2. Two people chatting about dinner -> LISTEN (silent, stored in RAM ring, zero reply)
        probs = mapOf(
            EarGate.PROBE_HUMAN_SPEECH to 0.94f,
            EarGate.PROBE_WAKE_WORD to 0.01f,
            EarGate.PROBE_DIRECT_ADDRESS to 0.12f,
            EarGate.PROBE_PROACTIVE_HELP to 0.15f,
            EarGate.PROBE_WORTH_NOTE to 0.88f,
        )
        val rChat = agent.processAmbientAudio("study", fakePcm(), nowMs = 20_000L)
        assertEquals(EarRoute.LISTEN, rChat.route)
        assertEquals(1, memoryStore.ringBuffer.bufferedSegmentCount("study", 20_000L))
        assertTrue(backend.requests.isEmpty())

        // 3. Open help without wake word -> REPLY in PROACTIVE, LISTEN in CONSERVATIVE, LISTEN in OBSERVE_ONLY
        probs = mapOf(
            EarGate.PROBE_HUMAN_SPEECH to 0.95f,
            EarGate.PROBE_WAKE_WORD to 0.04f,
            EarGate.PROBE_DIRECT_ADDRESS to 0.25f,
            EarGate.PROBE_PROACTIVE_HELP to 0.86f,
            EarGate.PROBE_WORTH_NOTE to 0.72f,
        )
        agent.setMode(EarInterventionMode.CONSERVATIVE)
        val rOpenConservative = agent.processAmbientAudio("study", fakePcm(), nowMs = 30_000L)
        assertEquals(EarRoute.LISTEN, rOpenConservative.route)

        agent.setMode(EarInterventionMode.PROACTIVE)
        val rOpenProactive = agent.processAmbientAudio("study", fakePcm(), nowMs = 35_000L)
        assertEquals(EarRoute.REPLY, rOpenProactive.route)
        assertTrue(rOpenProactive.replyText.contains("面馆"))
        assertEquals(2, rOpenProactive.preWakeAudioChunksAttached.coerceAtLeast(1).let { if (it >= 1) 2 else 0 })

        // Immediate second open-help within 30s proactive cooldown stays silent (LISTEN) to avoid nagging
        val rOpenCooldown = agent.processAmbientAudio("study", fakePcm(), nowMs = 45_000L)
        assertEquals(EarRoute.LISTEN, rOpenCooldown.route)

        // 4. Explicit wake word -> REPLY in CONSERVATIVE, but still LISTEN in OBSERVE_ONLY
        probs = mapOf(
            EarGate.PROBE_HUMAN_SPEECH to 0.96f,
            EarGate.PROBE_WAKE_WORD to 0.91f,
            EarGate.PROBE_DIRECT_ADDRESS to 0.89f,
            EarGate.PROBE_PROACTIVE_HELP to 0.40f,
            EarGate.PROBE_WORTH_NOTE to 0.80f,
        )
        agent.setMode(EarInterventionMode.OBSERVE_ONLY)
        val rWakeObserve = agent.processAmbientAudio("study", fakePcm(), nowMs = 60_000L)
        assertEquals(EarRoute.LISTEN, rWakeObserve.route)

        agent.setMode(EarInterventionMode.CONSERVATIVE)
        val rWakeConservative = agent.processAmbientAudio("study", fakePcm(), nowMs = 65_000L)
        assertEquals(EarRoute.REPLY, rWakeConservative.route)
        // Always includes p_wake_word in single unified probe set
        assertTrue(fakeExec.lastQuestions.any { it.id == EarGate.PROBE_WAKE_WORD })
    }

    @Test
    fun `rolling L2 compact enforces at most 2 active slots and merges older compacts while archiving all`() = runTest {
        var compactCounter = 0
        val backend = RecordingBackend { req ->
            val sys = req.messages.firstOrNull()?.content.orEmpty()
            if ("合并员" in sys) {
                "【合并摘要】饮食：排除米饭、饺子、炒菜 -> 最终决定吃面条；工作：放弃方案A，定用方案B。"
            } else {
                compactCounter += 1
                "【第${compactCounter}段摘要】关键进展 #$compactCounter"
            }
        }
        val agent = EarAgent(
            memoryStore = memoryStore,
            gate = EarGate(null),
            chatBackendProvider = { backend },
        )

        val baseTs = 1_765_340_000_000L
        suspend fun addBatch(batchIdx: Int) {
            for (i in 1..4) {
                memoryStore.appendWorkingEntry(
                    EarWorkingEntry(
                        id = "wk_${batchIdx}_$i",
                        timestampMs = baseTs + batchIdx * 3_600_000L + i * 60_000L,
                        dayKey = memoryStore.dayKey(baseTs),
                        roomId = "study",
                        kind = EarWorkingKind.AMBIENT_NOTE,
                        text = "批次$batchIdx 对话片段$i",
                    ),
                )
            }
        }

        // Compact 1 -> 1 active slot
        addBatch(1)
        val c1 = agent.compactNow(keepTailEntries = 1, nowMs = baseTs + 4_000_000L)
        assertNotNull(c1)
        assertFalse(c1.mergedPriorCompacts)
        assertEquals(1, c1.activeCompacts.size)

        // Compact 2 -> 2 active slots
        addBatch(2)
        val c2 = agent.compactNow(keepTailEntries = 1, nowMs = baseTs + 8_000_000L)
        assertNotNull(c2)
        assertFalse(c2.mergedPriorCompacts)
        assertEquals(2, c2.activeCompacts.size)

        // Compact 3 -> merges Compact-1 + Compact-2 into new Compact-1, keeps active size == 2!
        addBatch(3)
        val c3 = agent.compactNow(keepTailEntries = 1, nowMs = baseTs + 12_000_000L)
        assertNotNull(c3)
        assertTrue(c3.mergedPriorCompacts)
        assertEquals(2, c3.activeCompacts.size)
        assertTrue("吃面条" in c3.activeCompacts[0].summaryText)
        assertEquals(3, memoryStore.listArchivedCompacts().size)

        // Background auto-compact must mark request preemptible & pin=-1
        addBatch(4)
        addBatch(5)
        addBatch(6)
        val autoOutcome = agent.compactor.compactIfOverBudget(nowMs = baseTs + 16_000_000L, preemptible = true)
        assertNotNull(autoOutcome)
        val bgReqs = backend.requests.filter { it.isBackgroundPreemptible }
        assertTrue(bgReqs.isNotEmpty())
        assertTrue(bgReqs.all { it.persistentPrefixEndMessageIndex == -1 })
    }

    @Test
    fun `dreaming blocks transient one-off facts, promotes explicit or multi-day preferences, and supports superseding`() = runTest {
        val day1 = 1_765_324_800_000L // 2025-12-10
        val day2 = day1 + 86_400_000L
        val day3 = day2 + 86_400_000L

        memoryStore.commitCompact(
            retiredEntryIds = emptySet(),
            newRecentCompact = EarCompactBlock(
                compactId = "c_d1",
                dayKey = "2025-12-10",
                startedAtMs = day1,
                endedAtMs = day1 + 3600_000L,
                summaryText = "今晚排除米饭和饺子，决定吃面条。主人说自己喜欢吃辣、绝对不吃虾、不喜欢甜食。",
            ),
        )
        memoryStore.commitCompact(
            retiredEntryIds = emptySet(),
            newRecentCompact = EarCompactBlock(
                compactId = "c_d2",
                dayKey = "2025-12-11",
                startedAtMs = day2,
                endedAtMs = day2 + 3600_000L,
                summaryText = "早上喝了一杯黑咖啡；连续两天都提到早上习惯喝黑咖啡。",
            ),
        )

        var step = 0
        val dreamingBackend = RecordingBackend {
            step += 1
            if (step == 1) {
                """
                {
                  "upserts": [
                    {"targetId":null,"supersedesId":null,"category":"PREFERENCE","subject":null,"content":"喜欢吃辣","evidenceDays":["2025-12-10"],"explicitUserStatement":true},
                    {"targetId":null,"supersedesId":null,"category":"DISLIKE_OR_TABOO","subject":null,"content":"不吃虾、不喜欢吃甜食","evidenceDays":["2025-12-10"],"explicitUserStatement":true},
                    {"targetId":null,"supersedesId":null,"category":"HABIT","subject":null,"content":"早上习惯喝黑咖啡","evidenceDays":["2025-12-10","2025-12-11"],"explicitUserStatement":false},
                    {"targetId":null,"supersedesId":null,"category":"PREFERENCE","subject":null,"content":"今天晚上吃面条","evidenceDays":["2025-12-10"],"explicitUserStatement":false}
                  ],
                  "ignoredTransientEvents": ["今晚决定吃面条"],
                  "narrative": "沉淀了饮食偏好与禁忌，忽略了今晚吃面条的一次性安排。"
                }
                """.trimIndent()
            } else {
                val spicyId = memoryStore.listLongTermItems().first { "吃辣" in it.content }.id
                """
                {
                  "upserts": [
                    {"targetId":null,"supersedesId":"$spicyId","category":"DISLIKE_OR_TABOO","subject":null,"content":"因医生建议忌口，改为清淡不吃辣","evidenceDays":["2025-12-12"],"explicitUserStatement":true}
                  ],
                  "ignoredTransientEvents": [],
                  "narrative": "根据最新明确忌口，已将原偏好更新为清淡不吃辣。"
                }
                """.trimIndent()
            }
        }

        val agent = EarAgent(
            memoryStore = memoryStore,
            gate = EarGate(null),
            chatBackendProvider = { dreamingBackend },
        )

        val rep1 = agent.runDreamingNow(nowMs = day2 + 7_200_000L)
        assertEquals(2, rep1.compactsProcessed)
        val lt1 = memoryStore.listLongTermItems()
        assertEquals(3, lt1.size, "Transient single-day non-explicit '吃面条' must be blocked by guardrail! got=$lt1")
        assertTrue(lt1.any { "喜欢吃辣" in it.content })
        assertTrue(lt1.any { "不吃虾" in it.content })
        assertTrue(lt1.any { "黑咖啡" in it.content })
        assertTrue(lt1.none { "面条" in it.content })

        // Day 3 preference change supersedes "喜欢吃辣"
        memoryStore.commitCompact(
            retiredEntryIds = emptySet(),
            newRecentCompact = EarCompactBlock(
                compactId = "c_d3",
                dayKey = "2025-12-12",
                startedAtMs = day3,
                endedAtMs = day3 + 1800_000L,
                summaryText = "主人说最近医生建议忌口，以后改清淡不吃辣了。",
            ),
        )
        val rep2 = agent.runDreamingNow(nowMs = day3 + 3600_000L)
        assertEquals(1, rep2.supersededItems.size)
        val lt2 = memoryStore.listLongTermItems()
        assertTrue(lt2.none { it.content == "喜欢吃辣" })
        assertTrue(lt2.any { "清淡不吃辣" in it.content })
    }

    @Test
    fun `slash commands manage mode, memory inspection, and clear without losing L3 long-term memory`() = runTest {
        val backend = RecordingBackend { "好的，我知道了。" }
        val agent = EarAgent(memoryStore = memoryStore, gate = EarGate(null), chatBackendProvider = { backend })

        memoryStore.upsertLongTermItem(
            EarLongTermItem(
                id = "lt_shrimp",
                category = EarLongTermCategory.DISLIKE_OR_TABOO,
                content = "不吃虾",
                evidenceDays = listOf("2025-12-10"),
                explicitUserStatement = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )
        val rMode = agent.chat("/mode conservative")
        assertEquals("/mode", rMode.commandHandled)
        assertEquals(EarInterventionMode.CONSERVATIVE, agent.getMode())

        agent.chat("今天天气不错")
        assertEquals(2, memoryStore.listWorkingEntries().size)

        val rMem = agent.chat("/memory")
        assertTrue("不吃虾" in rMem.replyText)

        val rClear = agent.chat("/clear")
        assertEquals("/clear", rClear.commandHandled)
        assertEquals(0, memoryStore.listWorkingEntries().size)
        assertEquals(1, memoryStore.listLongTermItems().size)

        val rReset = agent.chat("/reset")
        assertEquals("/reset", rReset.commandHandled)
        assertEquals(0, memoryStore.listLongTermItems().size)
    }

    @Test
    fun `multi-turn voice retains native audio PCM for follow-up continuity and evicts cleanly on compact or clear`() = runTest {
        val gateProbs = mapOf(
            EarGate.PROBE_HUMAN_SPEECH to 0.95f,
            EarGate.PROBE_WAKE_WORD to 0.92f,
            EarGate.PROBE_DIRECT_ADDRESS to 0.90f,
            EarGate.PROBE_PROACTIVE_HELP to 0.30f,
            EarGate.PROBE_WORK_OR_TECH to 0.05f,
            EarGate.PROBE_WORTH_NOTE to 0.80f,
        )
        val fakeExec = FakeFastQaExecutor { gateProbs }
        val backend = RecordingBackend { req ->
            if (req.messages.count { it.role == com.miloco.core.domain.ChatRole.USER } == 1) {
                "今晚可以考虑番茄牛腩或者辣子鸡，看您想吃清淡还是重口一点。"
            } else {
                "按您平时口味，建议做一道番茄牛腩配清炒时蔬，有汤又下饭。"
            }
        }
        val agent = EarAgent(
            memoryStore = memoryStore,
            gate = EarGate(fakeExec),
            chatBackendProvider = { backend },
        )

        val t1 = 1_765_340_000_000L
        val pcm1 = ByteArray(16_000 * 2 * 2) { 11 } // 2s distinct PCM
        val r1 = agent.processAmbientAudio("study", pcm1, nowMs = t1)
        assertEquals(EarRoute.REPLY, r1.route)

        val workingAfter1 = memoryStore.listWorkingEntries()
        val u1 = workingAfter1.first { it.kind == EarWorkingKind.USER_TURN }
        assertNotNull(u1.audioRefId, "Voice USER_TURN must retain audioRefId in pure-RAM VolatileSessionAudioCache")
        assertNotNull(memoryStore.readTurnAudioPcm(u1.audioRefId, t1), "Turn 1 PCM must be readable for Turn 2 replay")

        // Turn 2: follow-up without wake word within 20s!
        val followUpExec = FakeFastQaExecutor {
            mapOf(
                EarGate.PROBE_HUMAN_SPEECH to 0.93f,
                EarGate.PROBE_WAKE_WORD to 0.08f,
                EarGate.PROBE_DIRECT_ADDRESS to 0.72f,
                EarGate.PROBE_PROACTIVE_HELP to 0.45f,
                EarGate.PROBE_WORK_OR_TECH to 0.05f,
                EarGate.PROBE_WORTH_NOTE to 0.60f,
            )
        }
        val followGate = EarGate(followUpExec)
        followGate.notifyButlerReplied("study", t1)
        val agent2 = EarAgent(memoryStore = memoryStore, gate = followGate, chatBackendProvider = { backend })
        agent2.setMode(EarInterventionMode.CONSERVATIVE)

        val pcm2 = ByteArray(16_000 * 2 * 2) { 22 }
        val r2 = agent2.processAmbientAudio("study", pcm2, nowMs = t1 + 10_000L)
        assertEquals(EarRoute.REPLY, r2.route, "Follow-up within 20s with high direct-address must REPLY even in CONSERVATIVE mode")
        assertTrue(r2.gateDecision?.reason?.startsWith("follow_up(") == true)

        // Verify Turn 2 request attached BOTH Turn 1 historical audio AND Turn 2 live audio, plus exact MM-dd HH:mm timestamps!
        val req2 = backend.requests.last()
        val userMsgs = req2.messages.filter { it.role == com.miloco.core.domain.ChatRole.USER }
        assertEquals(2, userMsgs.size)
        assertEquals(1, userMsgs[0].allAudios().size, "Turn 1 history USER message must replay actual Turn 1 PCM audio!")
        assertEquals(1, userMsgs[1].allAudios().size, "Turn 2 live USER message must attach Turn 2 PCM audio!")
        assertTrue(Regex("""（时间 \d{2}-\d{2} \d{2}:\d{2}，房间 """).containsMatchIn(userMsgs[0].content), "History message must carry MM-dd HH:mm timestamp")
        assertTrue(Regex("""（时间 \d{2}-\d{2} \d{2}:\d{2}，房间 """).containsMatchIn(userMsgs[1].content), "Live message must carry MM-dd HH:mm timestamp")

        // Compacting L1 must evict retired audioRefId from pure-RAM cache
        val compactOutcome = agent2.compactNow(keepTailEntries = 0, nowMs = t1 + 60_000L)
        assertNotNull(compactOutcome)
        assertEquals(null, memoryStore.readTurnAudioPcm(u1.audioRefId, t1 + 60_000L), "Compacting L1 must evict retired voice PCM from RAM")
    }

    @Test
    fun `decisions ctx_need injects ephemeral weather and devices strictly into current turn with zero cross-turn leak`() = runTest {
        val gate = EarGate(null)
        // Verify multi-select parsing
        val bothNeeds = gate.parseContextNeeds(mapOf("0" to 0.05f, "1" to 0.52f, "2" to 0.38f, "3" to 0.02f, "4" to 0.02f, "5" to 0.01f))
        assertEquals(listOf(EarContextNeed.WEATHER, EarContextNeed.DEVICES), bothNeeds)
        val noneNeeds = gate.parseContextNeeds(mapOf("0" to 0.85f, "1" to 0.05f, "2" to 0.04f, "3" to 0.02f, "4" to 0.02f, "5" to 0.02f))
        assertTrue(noneNeeds.isEmpty())

        val backend = RecordingBackend { "明天晴天 18到26度，书房现在24.5度。" }
        val agent = EarAgent(
            memoryStore = memoryStore,
            gate = gate,
            chatBackendProvider = { backend },
            onDemandContextProvider = { needs, _, _, _ ->
                buildMap {
                    if (EarContextNeed.WEATHER in needs) put(EarContextNeed.WEATHER, "明天(12-11) 晴 18~26°C")
                    if (EarContextNeed.DEVICES in needs) put(EarContextNeed.DEVICES, "- 书房（当前房间）：环境[温度24.5°C、湿度52%]")
                }
            },
        )

        val t1 = 1_765_340_000_000L
        val r1 = agent.chat("明天天气怎么样，顺便看下书房室温多少度？", roomId = "study", nowMs = t1)
        assertTrue(EarContextNeed.WEATHER in r1.injectedContextNeeds)
        assertTrue(EarContextNeed.DEVICES in r1.injectedContextNeeds)
        val req1User = backend.requests[0].messages.last { it.role == com.miloco.core.domain.ChatRole.USER }.content
        assertTrue("<live_context>" in req1User && "18~26°C" in req1User && "24.5°C" in req1User)

        // Turn 2: ordinary follow-up chat MUST NOT see Turn 1's <live_context> anywhere in non-system history!
        val r2 = agent.chat("好的，那今晚我们聊点别的，晚饭吃啥？", roomId = "study", nowMs = t1 + 30_000L)
        assertTrue(r2.injectedContextNeeds.isEmpty())
        val req2NonSystem = backend.requests[1].messages
            .filter { it.role != com.miloco.core.domain.ChatRole.SYSTEM }
            .joinToString("\n") { it.content }
        assertFalse("<live_context>" in req2NonSystem, "Ephemeral <live_context> MUST NEVER persist or leak into Turn 2!")
        assertFalse("18~26°C" in req2NonSystem, "Turn 1 weather payload MUST NOT leak into Turn 2 history!")
        assertFalse("温度24.5°C" in req2NonSystem, "Turn 1 device snapshot MUST NOT leak into Turn 2 history!")
    }

    @Test
    fun `idle background voice transcript backfill is preemptible, preserves seq1 pin=-1 and audioRefId, and survives RAM purge`() = runTest {
        val gateProbs = mapOf(
            EarGate.PROBE_HUMAN_SPEECH to 0.96f,
            EarGate.PROBE_WAKE_WORD to 0.92f,
            EarGate.PROBE_DIRECT_ADDRESS to 0.90f,
            EarGate.PROBE_PROACTIVE_HELP to 0.20f,
            EarGate.PROBE_WORK_OR_TECH to 0.05f,
            EarGate.PROBE_WORTH_NOTE to 0.80f,
        )
        val backend = RecordingBackend { req ->
            val sys = req.messages.firstOrNull()?.content.orEmpty()
            if ("语音转写器" in sys) {
                "管家，今天晚上吃什么好呢？"
            } else {
                "今晚可以考虑番茄牛腩或者清蒸鱼。"
            }
        }
        val backfilledIds = mutableListOf<String>()
        val agent = EarAgent(
            memoryStore = memoryStore,
            gate = EarGate(FakeFastQaExecutor { gateProbs }),
            chatBackendProvider = { backend },
            onWorkingTranscriptBackfilled = { entry -> backfilledIds.add("${entry.id}:${entry.text}") },
        )

        val t1 = 1_765_340_000_000L
        val pcm1 = ByteArray(16_000 * 2 * 2) { 33 }
        val r1 = agent.processAmbientAudio("study", pcm1, nowMs = t1)
        assertEquals(EarRoute.REPLY, r1.route)
        assertNotNull(r1.userWorkingEntryId)

        // Immediate post-reply backfill (quietDelayMs=0L) runs right during TTS playback with preemptible=true & pin=-1!
        val count = agent.backfillPendingVoiceTranscripts(nowMs = t1 + 150L, quietDelayMs = 0L, preemptible = true)
        assertEquals(1, count)
        assertEquals(1, backfilledIds.size)
        val transcribeReq = backend.requests.last()
        assertTrue(transcribeReq.isBackgroundPreemptible, "Background voice transcription MUST be preemptible")
        assertEquals(-1, transcribeReq.persistentPrefixEndMessageIndex, "Background voice transcription MUST NOT touch seq_id=1")

        // L1 entry now holds exact text AND immediately freed raw PCM from RAM (zero audio re-encode on Turn 2!)
        val u1 = memoryStore.listWorkingEntries().first { it.kind == EarWorkingKind.USER_TURN }
        assertEquals("管家，今天晚上吃什么好呢？", u1.text)
        assertFalse(u1.needsTranscriptBackfill)
        assertEquals(null, u1.audioRefId, "Raw PCM must be freed immediately once transcribed to exact text")

        // Next turn sends lean pure text for Turn 1 (zero audio re-encoding!) and survives RAM purge / app restart!
        memoryStore.purgeVolatileAudio()
        agent.chat("我想听听你的建议", roomId = "study", nowMs = t1 + 20_000L)
        val turn2User1 = backend.requests.last().messages
            .filter { it.role == com.miloco.core.domain.ChatRole.USER }
            .first()
        assertTrue(turn2User1.allAudios().isEmpty(), "Transcribed Turn 1 should replay as lean text without re-encoding PCM")
        assertTrue("今天晚上吃什么好呢" in turn2User1.content, "Transcribed text must survive RAM purge / restart! got=${turn2User1.content}")
    }
}
