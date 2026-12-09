package com.miloco.host

import com.miloco.core.domain.SpeechTranscriber
import com.miloco.core.inference.GatewaySpeechTranscriber
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Persistent local offline speech transcriber (100% local, zero cloud audio egress):
 * 1. Priority 1: cached Alibaba `SeACo-Paraformer-Large` + `FSMN-VAD` + `CT-Punc` with native dynamic household
 *    hotword boosting ("管家 关灯 开灯 书房 客厅 主卧 空调 阿明 ..."), auto-bound to the idle GPU with the most
 *    free VRAM (>= 3.5GB, e.g. RTX 3090 cuda:1 so RTX 5090 cuda:0 is untouched) or CPU fallback;
 * 2. Priority 2: cached `faster-whisper-large-v3-turbo` / `large-v3` / `small` with neural VAD + prompt biasing;
 * 3. Priority 3: cached `SenseVoiceSmall` (CPU lightweight fallback).
 */
class LocalSenseVoiceTranscriber(
    private val pythonBinary: String = "python3",
    private val fallbackTranscriber: SpeechTranscriber? = null,
    private val hotwordsProvider: suspend () -> List<String> = { emptyList() },
) : SpeechTranscriber, Closeable {
    override val isOfflineLocal: Boolean = true

    @Volatile
    private var activeEngineName: String = "local-sensevoice(initializing)"

    override val transcriberName: String
        get() = activeEngineName

    private val mutex = Mutex()
    private val parser = Json { ignoreUnknownKeys = true }
    private var workerProcess: Process? = null
    private var workerIn: BufferedWriter? = null
    private var workerOut: BufferedReader? = null
    private var workerScriptFile: File? = null
    private var workerUnavailable: Boolean = false
    private var consecutiveWorkerErrors: Int = 0
    private var forceCpuOnNextSpawn: Boolean = false

    suspend fun warmupAsync() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                ensureWorkerLocked()
            }
        }
    }

    override suspend fun transcribePcm16k(pcmBytes: ByteArray): String {
        if (pcmBytes.size < 3200) return "" // < 100ms
        val dynamicHotwords = runCatching { hotwordsProvider() }.getOrDefault(emptyList())
        val mergedHotwords = (DEFAULT_HOTWORDS + dynamicHotwords)
            .map { it.trim() }
            .filter { it.length in 2..16 }
            .distinct()
            .take(48)
            .joinToString(" ")
        val localResult = mutex.withLock {
            withContext(Dispatchers.IO) {
                if (workerUnavailable) return@withContext null
                if (!ensureWorkerLocked()) return@withContext null
                val tmpWav = Files.createTempFile("miloco-asr-", ".wav").toFile()
                try {
                    val normalizedPcm = AdaptiveSpeechVad.normalizeUtterancePcm16(pcmBytes)
                    tmpWav.writeBytes(GatewaySpeechTranscriber.wrapPcm16Mono16kAsWav(normalizedPcm))
                    val reqLine = buildJsonObject {
                        put("wav_path", tmpWav.absolutePath)
                        put("hotwords", mergedHotwords)
                    }.toString()
                    val writer = workerIn ?: return@withContext null
                    val reader = workerOut ?: return@withContext null
                    writer.write(reqLine)
                    writer.newLine()
                    writer.flush()
                    var respLine: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith(PROTO_PREFIX)) {
                            respLine = line.removePrefix(PROTO_PREFIX)
                            break
                        }
                    }
                    if (respLine == null) {
                        teardownWorkerLocked()
                        return@withContext null
                    }
                    val obj = runCatching { parser.parseToJsonElement(respLine).jsonObject }.getOrNull()
                    obj?.get("engine")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                        activeEngineName = it
                    }
                    val errMsg = obj?.get("error")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val isFatal = obj?.get("fatal")?.jsonPrimitive?.booleanOrNull == true
                    if (errMsg.isNotEmpty()) {
                        System.err.println("[miloco-asr] inference error ($activeEngineName): $errMsg")
                        consecutiveWorkerErrors += 1
                        if ("cuda" in errMsg.lowercase() || "out of memory" in errMsg.lowercase()) {
                            forceCpuOnNextSpawn = true
                        }
                        if (isFatal || consecutiveWorkerErrors >= 3) {
                            teardownWorkerLocked()
                            consecutiveWorkerErrors = 0
                            return@withContext null
                        }
                    } else {
                        consecutiveWorkerErrors = 0
                    }
                    obj?.get("text")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                } catch (_: Throwable) {
                    teardownWorkerLocked()
                    null
                } finally {
                    runCatching { tmpWav.delete() }
                }
            }
        }
        if (localResult != null) return filterHallucinations(localResult)
        return fallbackTranscriber?.let { runCatching { it.transcribePcm16k(pcmBytes) }.getOrDefault("") }.orEmpty()
    }

    private fun ensureWorkerLocked(): Boolean {
        if (workerProcess?.isAlive == true && workerIn != null && workerOut != null) return true
        teardownWorkerLocked()
        return try {
            val script = Files.createTempFile("miloco-asr-worker-", ".py").toFile().apply {
                writeText(PYTHON_ASR_WORKER_SCRIPT)
                deleteOnExit()
            }
            workerScriptFile = script
            val pb = ProcessBuilder(pythonBinary, "-u", script.absolutePath)
                .redirectErrorStream(false)
            if (forceCpuOnNextSpawn) {
                pb.environment()["MILOCO_ASR_DEVICE"] = "cpu"
            }
            val proc = pb.start()
            Thread({
                runCatching {
                    val buf = ByteArray(1024)
                    while (proc.errorStream.read(buf) >= 0) {
                        // drain stderr so FunASR logs never block stdout
                    }
                }
            }, "miloco-asr-stderr").apply { isDaemon = true; start() }

            val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            var readyLine: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith(PROTO_PREFIX)) {
                    readyLine = line.removePrefix(PROTO_PREFIX)
                    break
                }
            }
            if (readyLine == null) {
                proc.destroyForcibly()
                workerUnavailable = true
                activeEngineName = "local-asr(unavailable)"
                return false
            }
            val readyObj = runCatching { parser.parseToJsonElement(readyLine).jsonObject }.getOrNull()
            val status = readyObj?.get("status")?.jsonPrimitive?.contentOrNull
            if (status != "ready") {
                proc.destroyForcibly()
                workerUnavailable = true
                activeEngineName = "local-asr(unavailable)"
                return false
            }
            activeEngineName = readyObj["engine"]?.jsonPrimitive?.contentOrNull ?: "local-sensevoice"
            consecutiveWorkerErrors = 0
            workerProcess = proc
            workerIn = writer
            workerOut = reader
            true
        } catch (_: Throwable) {
            workerUnavailable = true
            activeEngineName = "local-asr(unavailable)"
            false
        }
    }

    private fun teardownWorkerLocked() {
        runCatching { workerIn?.close() }
        runCatching { workerOut?.close() }
        workerProcess?.let { p ->
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(1_000L, TimeUnit.MILLISECONDS)) p.destroyForcibly() }
        }
        workerProcess = null
        workerIn = null
        workerOut = null
    }

    override fun close() {
        teardownWorkerLocked()
        runCatching { workerScriptFile?.delete() }
    }

    companion object {
        private const val PROTO_PREFIX = "MILOCO_ASR_JSON:"
        private val DEFAULT_HOTWORDS = listOf(
            "管家", "关灯", "开灯", "灯带", "吸顶灯", "筒灯", "空调", "除湿", "温度", "湿度",
            "天气", "微蒸烤", "窗帘", "音箱", "提醒", "吃药", "喝水", "回家", "离家", "睡觉",
            "书房", "客厅", "主卧", "次卧", "过道", "厨房", "阳台", "走廊",
        )
        private val EMOJI_OR_SYMBOL_REGEX = Regex("""[\p{So}\p{Cs}\p{Cf}\uFE0E\uFE0F]+""")
        private val NOISE_TOKENS = setOf(
            "嗯", "啊", "哦", "呃", "唉", "哎", "嗯嗯", "嗯啊", "哦哦", "哈哈", "哈哈哈", "呵呵",
            "谢谢观看", "字幕由", "请不吝点赞", "订阅转发",
        )

        internal fun filterHallucinations(raw: String): String {
            val noEmoji = raw.replace(EMOJI_OR_SYMBOL_REGEX, "").trim()
            if (noEmoji.isEmpty()) return ""
            val core = noEmoji.filter { it.isLetterOrDigit() }
            if (core.length <= 1) return ""
            if (NOISE_TOKENS.any { core == it || noEmoji == it }) return ""
            return noEmoji
        }

        private val PYTHON_ASR_WORKER_SCRIPT = """
import json, os, re, sys

real_stdout = sys.stdout
sys.stdout = sys.stderr

def emit(obj):
    real_stdout.write("MILOCO_ASR_JSON:" + json.dumps(obj, ensure_ascii=False) + "\n")
    real_stdout.flush()

def pick_best_device():
    forced = os.environ.get("MILOCO_ASR_DEVICE", "").strip()
    if forced:
        return forced
    try:
        import torch
        if torch.cuda.is_available() and torch.cuda.device_count() > 0:
            count = torch.cuda.device_count()
            # Prefer an idle secondary GPU (index > 0) with >= 6GB free so primary GPU cuda:0 stays free for heavy jobs
            sec_idx, sec_free = -1, 0
            best_idx, best_free = -1, 0
            for i in range(count):
                free_b, _ = torch.cuda.mem_get_info(i)
                if free_b > best_free:
                    best_free = free_b
                    best_idx = i
                if i > 0 and free_b > sec_free:
                    sec_free = free_b
                    sec_idx = i
            if sec_idx > 0 and sec_free >= 6_000_000_000:
                return f"cuda:{sec_idx}"
            if best_idx >= 0 and best_free >= 3_500_000_000:
                return f"cuda:{best_idx}"
    except Exception:
        pass
    return "cpu"

def clean_cjk_spaces(s):
    return re.sub(r'(?<=[\u4e00-\u9fff])\s+(?=[\u4e00-\u9fff])', '', s).strip()

preferred = os.environ.get("MILOCO_ASR_ENGINE", "auto").strip().lower()
device_str = pick_best_device()
engine = None
model = None
postprocess = None

def try_load_seaco():
    global engine, model
    seaco_dir = os.path.expanduser("~/.cache/modelscope/hub/models/iic/speech_seaco_paraformer_large_asr_nat-zh-cn-16k-common-vocab8404-pytorch")
    vad_dir = os.path.expanduser("~/.cache/modelscope/hub/models/iic/speech_fsmn_vad_zh-cn-16k-common-pytorch")
    punc_dir = os.path.expanduser("~/.cache/modelscope/hub/models/iic/punc_ct-transformer_zh-cn-common-vocab272727-pytorch")
    if not (os.path.isdir(seaco_dir) and os.path.isdir(vad_dir)):
        return False
    try:
        from funasr import AutoModel
        model = AutoModel(
            model=seaco_dir,
            vad_model=vad_dir,
            punc_model=punc_dir if os.path.isdir(punc_dir) else None,
            device=device_str,
            disable_update=True,
            disable_pbar=True,
        )
        engine = f"local-seaco-paraformer-large({device_str})"
        return True
    except Exception:
        model = None
        return False

def try_load_whisper():
    global engine, model
    try:
        from faster_whisper import WhisperModel
        is_cuda = device_str.startswith("cuda")
        dev_type = "cuda" if is_cuda else "cpu"
        dev_idx = int(device_str.split(":")[1]) if (is_cuda and ":" in device_str) else 0
        ctype = "float16" if is_cuda else "int8"
        repos = [
            ("mobiuslabsgmbh/faster-whisper-large-v3-turbo", "large-v3-turbo"),
            ("Systran/faster-whisper-large-v3", "large-v3"),
            ("small", "small"),
        ]
        for repo, tag in repos:
            try:
                model = WhisperModel(repo, device=dev_type, device_index=dev_idx, compute_type=ctype, local_files_only=True)
                engine = f"local-faster-whisper-{tag}({device_str})"
                return True
            except Exception:
                model = None
    except Exception:
        model = None
    return False

def try_load_sensevoice():
    global engine, model, postprocess
    sv_dir = os.path.expanduser("~/.cache/modelscope/hub/models/iic/SenseVoiceSmall")
    if not os.path.isdir(sv_dir):
        return False
    try:
        from funasr import AutoModel
        from funasr.utils.postprocess_utils import rich_transcription_postprocess
        model = AutoModel(model=sv_dir, device="cpu", disable_update=True, disable_pbar=True)
        postprocess = rich_transcription_postprocess
        engine = "local-sensevoice-small(cpu)"
        return True
    except Exception:
        model = None
        return False

order = {
    "seaco": [try_load_seaco, try_load_whisper, try_load_sensevoice],
    "whisper": [try_load_whisper, try_load_seaco, try_load_sensevoice],
    "sensevoice": [try_load_sensevoice, try_load_seaco, try_load_whisper],
}.get(preferred, [try_load_seaco, try_load_whisper, try_load_sensevoice])

active_idx = -1
for idx, loader in enumerate(order):
    if loader():
        active_idx = idx
        break

if model is None:
    emit({"status": "unavailable"})
    sys.exit(0)

emit({"status": "ready", "engine": engine})
DEFAULT_PROMPT = "管家，关灯，开灯，书房，客厅，主卧，过道，厨房，空调，温度，湿度，天气，微蒸烤，小爱音箱。"
consec_errors = 0

def run_inference(wav_path, hotwords):
    if engine.startswith("local-seaco-paraformer"):
        kwargs = {"input": wav_path, "batch_size_s": 60}
        if hotwords:
            kwargs["hotword"] = hotwords
        res = model.generate(**kwargs)
        if res and isinstance(res, list) and "text" in res[0]:
            return clean_cjk_spaces(res[0]["text"])
        return ""
    elif engine.startswith("local-faster-whisper"):
        prompt = ("，".join(hotwords.split()) + "。") if hotwords else DEFAULT_PROMPT
        segs, _ = model.transcribe(
            wav_path,
            language="zh",
            beam_size=3,
            vad_filter=True,
            condition_on_previous_text=False,
            no_speech_threshold=0.6,
            initial_prompt=prompt,
        )
        return "".join(s.text for s in segs).strip()
    else:
        res = model.generate(input=wav_path, cache={}, language="zh", use_itn=True)
        if res and isinstance(res, list) and "text" in res[0]:
            return postprocess(res[0]["text"]).strip()
        return ""

def try_switch_fallback(cuda_err):
    global active_idx, device_str, model, engine
    model = None
    try:
        import gc
        gc.collect()
        if cuda_err:
            import torch
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
    except Exception:
        pass
    if cuda_err and device_str != "cpu":
        device_str = "cpu"
        # Retry current backend on CPU first before stepping down to next model
        if 0 <= active_idx < len(order) and order[active_idx]():
            return True
    for nxt in range(active_idx + 1, len(order)):
        if order[nxt]():
            active_idx = nxt
            return True
    return False

for raw_line in sys.stdin:
    raw_line = raw_line.strip()
    if not raw_line:
        continue
    try:
        req = json.loads(raw_line)
        wav_path = req.get("wav_path", "")
        hotwords = (req.get("hotwords") or "").strip()
        text = ""
        if wav_path and os.path.isfile(wav_path):
            text = run_inference(wav_path, hotwords)
        consec_errors = 0
        emit({"text": text, "engine": engine})
    except Exception as e:
        err_str = str(e)
        print(f"[miloco-asr-worker] error on {engine}: {err_str}", file=sys.stderr, flush=True)
        consec_errors += 1
        cuda_err = ("cuda" in err_str.lower()) or ("out of memory" in err_str.lower())
        if cuda_err or consec_errors >= 2:
            if try_switch_fallback(cuda_err):
                consec_errors = 0
                try:
                    retry_text = run_inference(wav_path, hotwords) if (wav_path and os.path.isfile(wav_path)) else ""
                    emit({"text": retry_text, "engine": engine})
                    continue
                except Exception as e2:
                    err_str = str(e2)
            emit({"text": "", "error": err_str, "engine": engine, "fatal": True})
            sys.exit(1)
        emit({"text": "", "error": err_str, "engine": engine})
""".trimIndent()
    }
}
