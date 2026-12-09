package com.miloco.host

import com.miloco.core.domain.ThermalStage
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AdaptiveAcousticGate
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Optional Linux desktop host microphone capture (`--mic-device=<alsa_or_pw_device>`):
 * spawns `pw-record` (PipeWire) or `arecord` (ALSA) capturing 16kHz Mono 16-bit LE PCM
 * straight into the shared zero-model [AdaptiveAcousticGate].
 * Stays cleanly disabled when `--mic-device` is not configured (e.g. headless Linux servers without a mic).
 */
class LinuxHostMicCapture(
    private val micDevice: String,
    private val roomId: String = "living_room",
    private val sourceId: String = "linux_host_mic",
    private val acousticGate: AdaptiveAcousticGate,
    private val perceptionPausedProvider: () -> Boolean = { false },
    private val thermalStageProvider: suspend () -> ThermalStage = { ThermalStage.NORMAL },
    private val onAcousticSegment: suspend (roomId: String, sourceId: String, segment: AcousticSegment) -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val activeProc = AtomicReference<Process?>(null)

    fun launch(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        val cmd = resolveCaptureCommand(micDevice)
        if (cmd == null) {
            System.err.println("[MilocoMic] 未检测到 pw-record 或 arecord，跳过本机麦克风采集 (device=$micDevice)")
            return@launch
        }
        println("[MilocoMic] 启动本机声学门控拾音: ${cmd.joinToString(" ")} (room=$roomId)")
        while (isActive && !closed.get()) {
            val proc = runCatching {
                ProcessBuilder(cmd)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            }.getOrNull()
            if (proc == null) {
                delay(5_000L)
                continue
            }
            activeProc.set(proc)
            try {
                val input = proc.inputStream
                val buf = ByteArray(640) // 20ms @ 16kHz s16le mono
                while (isActive && !closed.get()) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    val slice = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    val segments = acousticGate.feedPcm16k(
                        pcmBytes = slice,
                        nowMs = System.currentTimeMillis(),
                        perceptionPaused = perceptionPausedProvider(),
                        thermalStage = thermalStageProvider(),
                        roomId = roomId,
                    )
                    for (seg in segments) {
                        runCatching { onAcousticSegment(roomId, sourceId, seg) }
                    }
                }
            } catch (_: Throwable) {
                // Process closed or interrupted
            } finally {
                runCatching { proc.destroyForcibly() }
                activeProc.compareAndSet(proc, null)
            }
            if (!closed.get()) {
                delay(3_000L)
            }
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { activeProc.getAndSet(null)?.destroyForcibly() }
    }

    companion object {
        private fun binaryExists(name: String): Boolean = runCatching {
            val p = ProcessBuilder("which", name).redirectErrorStream(true).start()
            p.waitFor() == 0
        }.getOrDefault(false)

        internal fun resolveCaptureCommand(device: String): List<String>? {
            val clean = device.trim()
            if (clean.startsWith("pw:", ignoreCase = true) && binaryExists("pw-record")) {
                val target = clean.substring(3).trim()
                return buildList {
                    add("pw-record")
                    add("--format=s16")
                    add("--rate=16000")
                    add("--channels=1")
                    if (target.isNotEmpty() && target != "default") {
                        add("--target=$target")
                    }
                    add("-")
                }
            }
            if (binaryExists("arecord")) {
                return buildList {
                    add("arecord")
                    add("-q")
                    add("-f")
                    add("S16_LE")
                    add("-r")
                    add("16000")
                    add("-c")
                    add("1")
                    add("-t")
                    add("raw")
                    if (clean.isNotEmpty() && clean != "default" && clean != "auto") {
                        add("-D")
                        add(clean)
                    }
                    add("-")
                }
            }
            if (binaryExists("pw-record")) {
                return listOf("pw-record", "--format=s16", "--rate=16000", "--channels=1", "-")
            }
            return null
        }
    }
}
