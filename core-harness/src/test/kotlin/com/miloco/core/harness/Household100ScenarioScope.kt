package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdRoster
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.Member
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.ToolCallTrace
import com.miloco.core.domain.WakeReason
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.fusion.HostSpeakerEchoGuard
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.UnifiedLocalChatBackend
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.MilocoStore
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

internal class HouseholdFixtures(private val dir: File) {
    init { require(dir.isDirectory) { "Missing real fixture directory: $dir" } }

    private fun asset(name: String) = File(dir, name).also {
        require(it.isFile && it.length() > 0) { "Missing or empty fixture: $it" }
    }

    val jpeg = asset("living_room.jpg").readBytes().also {
        require(it.size > 2 && it[0] == 0xff.toByte() && it[1] == 0xd8.toByte() && ImageIO.read(it.inputStream()) != null) {
            "Invalid living_room.jpg"
        }
    }
    val detail = asset("detail.txt").readText().trim().also { require(it == "阿强") { "Unexpected turn1.wav reference detail" } }
    val cameraObjects = asset("camera-object.txt").readLines().map(String::trim).filter(String::isNotEmpty)
        .also { require(it.isNotEmpty()) }
    private val recordings = (listOf("open_study_ac", "open_ac_short", "set_ac_25", "close_study_light",
        "query_study_temp", "passive_smalltalk") + (1..5).map { "turn$it" }).map { "$it.wav" }.associateWith { name ->
        AudioSystem.getAudioInputStream(asset(name)).use { stream ->
            val fmt = stream.format
            require(fmt.encoding == AudioFormat.Encoding.PCM_SIGNED && fmt.channels == 1 && fmt.sampleRate == 16_000f &&
                fmt.sampleSizeInBits == 16 && !fmt.isBigEndian) { "$name must be signed mono PCM16LE at 16 kHz" }
            stream.readBytes().also { require(it.size >= 32 && it.size % 2 == 0) { "Empty or incomplete recording: $name" } }
        }
    }
    init {
        val clips = (1..5).map { pcm("turn$it.wav") }
        require(clips.indices.none { i -> (0 until i).any { j -> clips[i].contentEquals(clips[j]) } }) {
            "The five-turn session requires five distinct recordings"
        }
    }

    fun pcm(name: String) = recordings.getValue(name)

    /** Hash the source containers as supplied, including the reference annotations used only by assertions. */
    val sha256 = (recordings.keys + listOf("living_room.jpg", "detail.txt", "camera-object.txt")).associateWith { name ->
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(asset(name).readBytes()))
    }
}

internal val EpisodeRecord.calls: List<ToolCallTrace> get() = stepTraces.flatMap { it.toolCalls }

internal data class CapturedTurn(
    val input: String,
    val role: MemberRole,
    val channel: ButlerInputChannel,
    val room: String?,
    var episode: EpisodeRecord? = null,
    var trace: DecisionTrace? = null,
    var spoken: List<String> = emptyList(),
)

/** A fresh logical household per independent session. The one loaded native model belongs to the worker. */
internal class HouseholdScenarioScope private constructor(
    val native: UnifiedNativeInferenceEngine,
    val fixtures: HouseholdFixtures,
    val profile: ScenarioProfiler,
    val store: MilocoStore,
    val engine: MilocoEngine,
    val driver: SimulatedRichHomeDriver,
) {
    private val alertChannel = RecordingNotificationChannel("local_host_siren_red_flash", worksOfflineLan = true)
    val alerts get() = alertChannel.delivered.map { "${it.severity}: ${it.title} ${it.body}" }
    val state = mutableMapOf<String, Any>()
    val notes = mutableListOf<String>()
    val turns = mutableListOf<CapturedTurn>()
    val lastEpisode: EpisodeRecord get() = requireNotNull(turns.lastOrNull()?.episode) { "Latest input produced no episode" }
    val captureAttempts = mutableListOf<String>()
    val offlineCameras = mutableSetOf<String>()
    var nowMs = System.currentTimeMillis()
        private set
    private val echo = HostSpeakerEchoGuard()
    private val backend = ProfilingInferenceBackend(UnifiedLocalChatBackend(native, engine::currentThermalStage), profile)
    private val router = FastQaDecisionRouter(ProfilingFastQaExecutor(DirectFastQaExecutor(native, engine::currentThermalStage), profile))
    private fun frame(cameraId: String): ByteArray? =
        fixtures.jpeg.takeIf { cameraId in setOf("cam_living", "cam_study", "cam_bedroom") &&
            cameraId !in offlineCameras && !engine.isCameraShutterClosed(cameraId) }

    val harness = ButlerHarness(
        engine = engine, llmBackend = backend, fastQaRouter = router,
        riskRouter = RiskRouter(store, backend, listOf(alertChannel)),
        cameraSource = object : CameraSource {
            override val sourceName = "in-memory-fixture-cameras"
            override suspend fun captureSnapshot(cameraId: String): ByteArray? {
                captureAttempts += cameraId
                return frame(cameraId)
            }
        },
        frameBytesLookup = { ref -> frame(ref.cameraId) },
        echoGuardProvider = { echo },
        speakerAskHandler = { room, prompt ->
            val receipt = driver.speakViaRoomSpeakerDetailed(room, prompt, strictRoomMatch = true)
            if (receipt.spoken) echo.recordSpeakerPlayback(prompt, receipt.actualRoomId, nowMs = nowMs)
            if (receipt.spoken) "" else null
        },
        voiceReplySpeakerHandler = { room, speech ->
            driver.speakViaRoomSpeakerDetailed(room, speech, strictRoomMatch = true).also {
                if (it.spoken) echo.recordSpeakerPlayback(speech, it.actualRoomId, nowMs = nowMs)
            }
        },
    )

    fun note(text: String) { notes += text }

    private suspend fun <T> turn(input: String, role: MemberRole, channel: ButlerInputChannel, room: String?, atMs: Long? = null,
                                 block: suspend (CapturedTurn) -> T): T {
        nowMs = atMs ?: maxOf(System.currentTimeMillis(), nowMs + 30_000)
        val sample = CapturedTurn(input, role, channel, room)
        turns += sample
        val start = driver.spokenRecords.size
        try {
            return block(sample)
        } finally {
            sample.spoken = driver.spokenRecords.drop(start).map { (target, words) -> "$target:$words" }
        }
    }

    suspend fun ask(text: String, role: MemberRole = MemberRole.ADMIN, channel: ButlerInputChannel = ButlerInputChannel.TEXT_CHAT,
                    room: String? = null): EpisodeRecord = turn(text, role, channel, room) { input ->
        harness.askButler(text, role, nowMs = nowMs, inputChannel = channel, sourceRoomId = room).also {
            input.episode = it
            input.trace = it.decisionTrace
        }
    }

    suspend fun audio(file: String, room: String): DecisionTrace =
        // A resident replies after playback (at most 12 s) and within the room's follow-up window.
        // Slow model evaluation on the host must not advance this simulated acoustic clock.
        fastQaTurn(file, room, ButlerInputChannel.AMBIENT_AUDIO, nowMs + 13_000) {
            val pcm = fixtures.pcm(file)
            val rms = AdaptiveAcousticGate.computeRms(pcm)
            val segment = AcousticSegment(pcm, 16_000, pcm.size / 32L, rms, rms, 120.0, AcousticTriggerKind.SPEECH_ACTIVITY, nowMs)
            checkNotNull(engine.ingestAmbientAudioSegment(room, "fixture-microphone", segment, nowMs))
        }

    suspend fun observe(event: PerceptEventInput): DecisionTrace =
        fastQaTurn(event.summary, requireNotNull(event.roomId), ButlerInputChannel.PASSIVE_OBSERVER, event.eventTimeMs) {
            checkNotNull(engine.ingestEvent(event))
        }

    suspend fun pollHardware(label: String, room: String): DecisionTrace =
        fastQaTurn(label, room, ButlerInputChannel.PASSIVE_OBSERVER) {
            check(engine.pollExternalSourcesOnce(nowMs) > 0) { "No device telemetry for $label" }
        }

    suspend fun wake(event: PerceptEvent, hit: SemanticWatchTriggerHit): EpisodeRecord =
        turn(event.summary, MemberRole.ADMIN, ButlerInputChannel.BACKGROUND_WAKE, event.roomId, event.eventTimeMs) { input ->
            harness.runWakeTurn(WakeReason.ImmediateWake(listOf(event.ingestSeq)), triggeredSemanticWatch = hit, nowMs = nowMs).also {
                input.episode = it
                input.trace = it.decisionTrace
            }
        }

    private suspend fun fastQaTurn(label: String, room: String, channel: ButlerInputChannel,
                                   atMs: Long? = null, ingest: suspend () -> Unit) =
        turn(label, MemberRole.MEMBER, channel, room, atMs) { input ->
            val previous = store.listRecentEpisodes(1).firstOrNull()?.episodeId
            checkNotNull(harness.ingestAndProcessFastQaCycle(ingestBlock = ingest, roomIdHint = room, nowMs = nowMs)) {
                "No FastQA decision for $label"
            }.also {
                input.trace = it
                input.episode = store.listRecentEpisodes(1).firstOrNull()?.takeUnless { ep -> ep.episodeId == previous }
            }
        }

    fun assertExecuted(ep: EpisodeRecord, device: String, property: String, value: JsonPrimitive) {
        fun matches(actual: Any?) = actual == value || (value.doubleOrNull != null &&
            (actual as? JsonPrimitive)?.doubleOrNull == value.doubleOrNull)
        val command = driver.executedCommands.find { it.actor == CommandActor.Butler(ep.episodeId) && it.deviceId == device &&
            it.property == property && matches(it.value) }
        check(command != null && ep.calls.any { it.toolName == "control_device" && it.succeeded &&
            it.resultText.startsWith("EXECUTED:") && device in it.resultText && ".$property=${command.value}" in it.resultText }) {
            "Missing executed $device.$property=$value in ${ep.episodeId}: ${ep.calls}"
        }
        check(matches(driver.prop(device, property))) { "Wrong device state $device.$property=${driver.prop(device, property)}" }
    }

    companion object {
        suspend fun create(store: MilocoStore, native: UnifiedNativeInferenceEngine, fixtures: HouseholdFixtures,
                           profile: ScenarioProfiler): HouseholdScenarioScope {
            val driver = SimulatedRichHomeDriver()
            val members = listOf(Member("m_owner", "陈先生", MemberRole.ADMIN), Member("m_wife", "林女士", MemberRole.MEMBER),
                Member("m_child", "乐乐", MemberRole.CHILD))
            store.setKv("topology", SimulatedRichHomeDriver.topology)
            store.setKv("roster", HouseholdRoster(members))
            store.setKv("host_instance_id", "simulated-e2e100")
            store.setKv("egress_policy", EgressPolicy(zeroEgress = true))
            store.setKv(ButlerHarness.KV_HOUSEHOLD_PROFILE, HouseholdProfile(
                members = members.map { HouseholdMemberProfile(it.id, it.name, role = it.role) },
                locationCity = "北京", locationDistrict = "海淀区", locationTimezone = "Asia/Shanghai"))
            // District-level weather sample. No residential location or network provider is used.
            store.setKv(WeatherService.KV_HOUSEHOLD_WEATHER, HouseholdWeatherSnapshot(
                "北京·海淀区", 39.95, 116.30, fetchedAtMs = System.currentTimeMillis() - 60_000,
                currentTempC = 6.0, currentHumidityPct = 38, currentConditionLabel = "晴"))
            val engine = MilocoEngine.createWithDriver(store, driver)
            return HouseholdScenarioScope(native, fixtures, profile, store, engine, driver)
        }
    }
}
