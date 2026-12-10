#include <jni.h>
#include "llama.h"
#include "llama-cpp.h"
#include "ggml.h"
#include "ggml-cpu.h"
#include "ggml-backend.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <limits>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#include "sherpa-onnx-c-api.h"

#ifdef __ANDROID__
#include <android/log.h>
#include <sys/auxv.h>
#include <sys/system_properties.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MilocoNativeUnified", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "MilocoNativeUnified", __VA_ARGS__)
#define ORDERED_CHAT_LOG_PREFIX "[MilocoNative] "
#else
#define LOGI(...) do { fprintf(stderr, "[MilocoNative] "); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LOGW(...) do { fprintf(stderr, "[MilocoNative WARN] "); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define ORDERED_CHAT_LOG_PREFIX "" // LOGI already writes the tag to stderr.
#endif

namespace {

struct CoreInfo {
    int id = 0;
    long capacity = 512;
    long max_freq_khz = 0;
};

struct FastQaQuestion {
    std::string id;
    std::string prompt;
    std::vector<std::string> options;
    float temperature = 1.0f;
};

enum class ChatSegmentType { TEXT = -1, JPEG = 0, PCM16 = 1 };

struct ChatKvSegment {
    ChatSegmentType type = ChatSegmentType::TEXT;
    std::vector<llama_token> tokens;
    std::string media_sha256;
    // Half-open llama position range, including any projector control tokens around media.
    llama_pos start_pos = 0;
    llama_pos end_pos = 0;
};

using ChatSegments = std::vector<ChatKvSegment>;

static llama_pos chat_end_pos(const ChatSegments & segments) {
    return segments.empty() ? 0 : segments.back().end_pos;
}

struct EngineState {
    std::mutex mu;
    bool initialized = false;
    std::string native_lib_dir;

    std::string soc_vendor;
    std::string soc_model;
    std::string active_isa_variant = "cpu-baseline";
    std::string active_accelerator = "CPU";
    bool has_dotprod = false;
    bool has_i8mm = false;
    bool has_fp16 = false;
    bool has_sve2 = false;
    bool has_sme = false;
    bool kleidiai_enabled = false;

    bool hexagon_available = false;
    std::string hexagon_npu_name;
    std::string hexagon_npu_status = "not_probed";
    ggml_backend_dev_t hexagon_dev = nullptr;

    bool opencl_available = false;
    std::string opencl_gpu_name;
    ggml_backend_dev_t opencl_dev = nullptr;

    bool vulkan_available = false;
    std::string vulkan_gpu_name;
    ggml_backend_dev_t vulkan_dev = nullptr;

    bool cuda_available = false;
    std::string cuda_gpu_name;
    ggml_backend_dev_t cuda_dev = nullptr;

    ggml_backend_dev_t cpu_dev = nullptr;
    ggml_backend_dev_t active_offload_dev = nullptr;
    bool active_is_hexagon = false;
    bool active_is_cuda = false;
    int active_gpu_layers = 0;
    bool asr_using_nnapi = false;

    int total_cores = 1;
    std::vector<int> gate_cores;
    std::vector<int> compute_cores;

    // Unified single-model GGUF + multimodal (mtmd) + speculative MTP state
    std::string loaded_gguf_path;
    std::string loaded_mmproj_path;
    std::string loaded_mtp_path;
    std::string loaded_jev_filename;
    std::string loaded_butler_filename;
    std::string loaded_mmproj_filename;
    std::string loaded_mtp_filename;
    int loaded_accel_mode = -1;
    bool is_gemma4_model = false;

    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    mtmd_context * mtmd_ctx = nullptr;
    bool mtmd_supports_audio = false;
    bool mtmd_supports_vision = false;

    llama_model * mtp_model = nullptr;
    llama_context * mtp_ctx = nullptr;
    llama_sampler * mtp_top_k_sampler = nullptr;
    bool mtp_backend_sampling = false;
    bool mtp_shared_kv = false;

    // Shared-KV cache bookmark set by nativeEvaluateFastQaJson and consumed by nativeCompleteFromCachedJson
    int64_t cache_epoch_id = 0;
    llama_pos cached_base_pos = 0;
    bool cached_valid = false;

    // Two-tier chat Prefix KV-Cache state:
    // - `seq_id = 1`: pinned append-only chat prefix, ending at the caller's history boundary,
    //   kept alive across background FastQA / JEV runs (which only clear `seq_id = 0`).
    // - `seq_id = 0`: active execution sequence (live chat turn or FastQA).
    ChatSegments pinned_prefix_segments;
    ChatSegments active_seq0_segments;
    // Legacy text entry points can compare only the leading, contiguous text of each sequence.
    std::vector<llama_token> pinned_chat_prefix_toks;
    bool pinned_prefix_is_think = false;
    std::vector<llama_token> active_chat_kv_toks;
    bool seq0_is_chat = false;
    bool seq0_shares_pinned_prefix = false;

    int32_t loaded_n_ctx = 0;
    uint32_t loaded_n_seq_max = 1;
    std::string kv_cache_type = "f16";
    int32_t last_chat_prompt_tokens = -1;
    int32_t last_chat_cached_tokens = -1;
    int32_t last_chat_reused_media = 0;
    int32_t last_chat_prefix_audio = 0;
    long last_chat_prefill_ms = -1;
    long last_chat_decode_ms = -1;
    int32_t last_chat_generated_tokens = -1;
    int32_t last_chat_cache_source_seq = -1;

    ggml_threadpool_t tp_gate = nullptr;
    ggml_threadpool_t tp_compute = nullptr;
    std::vector<llama_token> wake_token_candidates;
    std::vector<llama_token> sleep_token_candidates;
    long last_jev_forward_ms = -1;
    double last_decode_toks_per_sec = -1.0;

    // Legacy Sherpa-ONNX dynamic C-API handles (optional)
    void * sherpa_dl = nullptr;
    const SherpaOnnxOfflineRecognizer * sherpa_rec = nullptr;
    std::string loaded_asr_onnx_path;
    std::string loaded_asr_tokens_path;
    std::string loaded_asr_filename;
    bool current_call_is_background = false;
};

EngineState g_state;

static std::atomic<int> g_live_waiters{0};
static std::atomic<bool> g_cancel_background_requested{false};

struct ScopedLiveWaiter {
    ScopedLiveWaiter() { g_live_waiters.fetch_add(1, std::memory_order_acq_rel); }
    ~ScopedLiveWaiter() { g_live_waiters.fetch_sub(1, std::memory_order_acq_rel); }
};

struct ScopedBackgroundCall {
    explicit ScopedBackgroundCall(bool active) { g_state.current_call_is_background = active; }
    ~ScopedBackgroundCall() { g_state.current_call_is_background = false; }
};

static inline bool should_abort_background() {
    return g_state.current_call_is_background &&
        (g_live_waiters.load(std::memory_order_acquire) > 0 ||
         g_cancel_background_requested.load(std::memory_order_acquire));
}

static long read_sysfs_long(const std::string & path, long fallback) {
    std::ifstream f(path);
    if (!f.is_open()) return fallback;
    long v = fallback;
    f >> v;
    return f.fail() ? fallback : v;
}

static std::string json_escape(const std::string & s) {
    std::ostringstream out;
    for (unsigned char c : s) {
        switch (c) {
            case '"': out << "\\\""; break;
            case '\\': out << "\\\\"; break;
            case '\b': out << "\\b"; break;
            case '\f': out << "\\f"; break;
            case '\n': out << "\\n"; break;
            case '\r': out << "\\r"; break;
            case '\t': out << "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out << buf;
                } else {
                    out << static_cast<char>(c);
                }
        }
    }
    return out.str();
}

static std::string basename_of(const std::string & p) {
    auto pos = p.find_last_of("/\\");
    return (pos == std::string::npos) ? p : p.substr(pos + 1);
}

// RFC-3629 standard UTF-8 <-> Java UTF-16 conversion helpers.
// JNI's GetStringUTFChars / NewStringUTF use Modified UTF-8 (CESU-8), which corrupts
// 4-byte supplementary-plane UTF-8 characters (e.g. Emoji like 🌡️/🔌 -> "ðŸŒ¡️") and
// triggers JNI CheckJNI aborts on Android ART. Always convert via UTF-16 jchar arrays!
static std::string jstring_to_std(JNIEnv * env, jstring js) {
    if (!js) return "";
    const jsize len = env->GetStringLength(js);
    if (len <= 0) return "";
    const jchar * chars = env->GetStringChars(js, nullptr);
    if (!chars) return "";
    auto release = [env, js](const jchar * data) { env->ReleaseStringChars(js, data); };
    std::unique_ptr<const jchar, decltype(release)> char_guard(chars, release);
    std::string out;
    out.reserve(static_cast<size_t>(len) * 3 / 2);
    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF) {
            if (i + 1 < len && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
                uint32_t lo = chars[++i];
                cp = 0x10000 + (((cp - 0xD800) << 10) | (lo - 0xDC00));
            } else {
                cp = 0xFFFD;
            }
        } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
            cp = 0xFFFD;
        }
        if (cp <= 0x7F) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FF) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    return out;
}

static jstring std_to_jstring(JNIEnv * env, const std::string & s) {
    if (s.empty()) {
        return env->NewString(nullptr, 0);
    }
    std::vector<jchar> utf16;
    utf16.reserve(s.size());
    const unsigned char * p = reinterpret_cast<const unsigned char *>(s.data());
    const size_t n = s.size();
    size_t i = 0;
    while (i < n) {
        uint32_t cp = 0xFFFD;
        unsigned char b0 = p[i];
        if (b0 < 0x80) {
            cp = b0;
            i += 1;
        } else if ((b0 & 0xE0) == 0xC0 && i + 1 < n && (p[i + 1] & 0xC0) == 0x80) {
            uint32_t v = ((b0 & 0x1Fu) << 6) | (p[i + 1] & 0x3Fu);
            cp = (v >= 0x80) ? v : 0xFFFD;
            i += 2;
        } else if ((b0 & 0xF0) == 0xE0 && i + 2 < n &&
                   (p[i + 1] & 0xC0) == 0x80 && (p[i + 2] & 0xC0) == 0x80) {
            uint32_t v = ((b0 & 0x0Fu) << 12) | ((p[i + 1] & 0x3Fu) << 6) | (p[i + 2] & 0x3Fu);
            cp = (v >= 0x800 && !(v >= 0xD800 && v <= 0xDFFF)) ? v : 0xFFFD;
            i += 3;
        } else if ((b0 & 0xF8) == 0xF0 && i + 3 < n &&
                   (p[i + 1] & 0xC0) == 0x80 && (p[i + 2] & 0xC0) == 0x80 && (p[i + 3] & 0xC0) == 0x80) {
            uint32_t v = ((b0 & 0x07u) << 18) | ((p[i + 1] & 0x3Fu) << 12) |
                         ((p[i + 2] & 0x3Fu) << 6) | (p[i + 3] & 0x3Fu);
            cp = (v >= 0x10000 && v <= 0x10FFFF) ? v : 0xFFFD;
            i += 4;
        } else {
            i += 1;
        }
        if (cp <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 | (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 | (cp & 0x3FF)));
        }
    }
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

// Minimal self-contained JSON parser for FastQA question specs:
// [{"id":"...","prompt":"...","options":["YES","NO"],"temperature":1.0}, ...]
struct MiniJsonParser {
    const std::string & s;
    size_t pos = 0;

    void skip_ws() {
        while (pos < s.size() && std::isspace(static_cast<unsigned char>(s[pos]))) ++pos;
    }

    bool consume(char ch) {
        skip_ws();
        if (pos < s.size() && s[pos] == ch) {
            ++pos;
            return true;
        }
        return false;
    }

    bool parse_string(std::string & out) {
        skip_ws();
        if (pos >= s.size() || s[pos] != '"') return false;
        ++pos;
        out.clear();
        while (pos < s.size()) {
            char c = s[pos++];
            if (c == '"') return true;
            if (c == '\\') {
                if (pos >= s.size()) return false;
                char esc = s[pos++];
                switch (esc) {
                    case '"': out.push_back('"'); break;
                    case '\\': out.push_back('\\'); break;
                    case '/': out.push_back('/'); break;
                    case 'b': out.push_back('\b'); break;
                    case 'f': out.push_back('\f'); break;
                    case 'n': out.push_back('\n'); break;
                    case 'r': out.push_back('\r'); break;
                    case 't': out.push_back('\t'); break;
                    case 'u': {
                        if (pos + 4 > s.size()) return false;
                        unsigned int cp = 0;
                        for (int k = 0; k < 4; ++k) {
                            char h = s[pos++];
                            cp <<= 4;
                            if (h >= '0' && h <= '9') cp |= static_cast<unsigned int>(h - '0');
                            else if (h >= 'a' && h <= 'f') cp |= static_cast<unsigned int>(h - 'a' + 10);
                            else if (h >= 'A' && h <= 'F') cp |= static_cast<unsigned int>(h - 'A' + 10);
                            else return false;
                        }
                        if (cp < 0x80) {
                            out.push_back(static_cast<char>(cp));
                        } else if (cp < 0x800) {
                            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
                            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                        } else {
                            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
                            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                        }
                        break;
                    }
                    default:
                        out.push_back(esc);
                        break;
                }
            } else {
                out.push_back(c);
            }
        }
        return false;
    }

    bool parse_number(float & out) {
        skip_ws();
        size_t start = pos;
        if (pos < s.size() && (s[pos] == '-' || s[pos] == '+')) ++pos;
        while (pos < s.size() && (std::isdigit(static_cast<unsigned char>(s[pos])) || s[pos] == '.' || s[pos] == 'e' || s[pos] == 'E' || s[pos] == '-' || s[pos] == '+')) {
            ++pos;
        }
        if (pos == start) return false;
        out = std::strtof(s.c_str() + start, nullptr);
        return true;
    }

    bool skip_value() {
        skip_ws();
        if (pos >= s.size()) return false;
        char c = s[pos];
        if (c == '"') {
            std::string dummy;
            return parse_string(dummy);
        }
        if (c == '{') {
            ++pos;
            if (consume('}')) return true;
            while (true) {
                std::string k;
                if (!parse_string(k) || !consume(':') || !skip_value()) return false;
                if (consume('}')) return true;
                if (!consume(',')) return false;
            }
        }
        if (c == '[') {
            ++pos;
            if (consume(']')) return true;
            while (true) {
                if (!skip_value()) return false;
                if (consume(']')) return true;
                if (!consume(',')) return false;
            }
        }
        while (pos < s.size() && s[pos] != ',' && s[pos] != '}' && s[pos] != ']' && !std::isspace(static_cast<unsigned char>(s[pos]))) {
            ++pos;
        }
        return true;
    }

    bool parse_questions(std::vector<FastQaQuestion> & out) {
        out.clear();
        if (!consume('[')) return false;
        if (consume(']')) return true;
        while (true) {
            if (!consume('{')) return false;
            FastQaQuestion q;
            if (!consume('}')) {
                while (true) {
                    std::string key;
                    if (!parse_string(key) || !consume(':')) return false;
                    if (key == "id") {
                        if (!parse_string(q.id)) return false;
                    } else if (key == "prompt") {
                        if (!parse_string(q.prompt)) return false;
                    } else if (key == "temperature") {
                        if (!parse_number(q.temperature)) return false;
                        if (!(q.temperature > 0.0f)) q.temperature = 1.0f;
                    } else if (key == "options") {
                        if (!consume('[')) return false;
                        if (!consume(']')) {
                            while (true) {
                                std::string opt;
                                if (!parse_string(opt)) return false;
                                if (!opt.empty()) q.options.push_back(opt);
                                if (consume(']')) break;
                                if (!consume(',')) return false;
                            }
                        }
                    } else {
                        if (!skip_value()) return false;
                    }
                    if (consume('}')) break;
                    if (!consume(',')) return false;
                }
            }
            if (q.options.empty()) {
                q.options = {"YES", "NO"};
            }
            if (!q.id.empty() && !q.prompt.empty()) {
                out.push_back(std::move(q));
            }
            if (consume(']')) return true;
            if (!consume(',')) return false;
        }
    }
};

static void discover_soc_and_topology_locked() {
#ifdef __ANDROID__
    char prop[PROP_VALUE_MAX] = {0};
    if (__system_property_get("ro.soc.manufacturer", prop) > 0) g_state.soc_vendor = prop;
    memset(prop, 0, sizeof(prop));
    if (__system_property_get("ro.soc.model", prop) > 0) g_state.soc_model = prop;
    if (g_state.soc_model.empty()) {
        if (__system_property_get("ro.board.platform", prop) > 0) g_state.soc_model = prop;
    }
    if (g_state.soc_vendor.empty()) {
        if (__system_property_get("ro.product.manufacturer", prop) > 0) g_state.soc_vendor = prop;
    }
#else
    g_state.soc_vendor = "LinuxHost";
    g_state.soc_model = "x86_64";
#endif

    std::vector<CoreInfo> cores;
    for (int i = 0; i < 64; ++i) {
        std::string dir = "/sys/devices/system/cpu/cpu" + std::to_string(i);
        std::ifstream probe(dir + "/online");
        if (i > 0 && !probe.is_open()) {
            std::ifstream topo(dir + "/topology/core_id");
            if (!topo.is_open()) break;
        }
        long online = read_sysfs_long(dir + "/online", 1);
        if (online == 0) continue;
        CoreInfo ci;
        ci.id = i;
        ci.capacity = read_sysfs_long(dir + "/cpu_capacity", 512);
        ci.max_freq_khz = read_sysfs_long(dir + "/cpufreq/cpuinfo_max_freq", 0);
        cores.push_back(ci);
    }
    if (cores.empty()) {
        cores.push_back({0, 1024, 0});
    }
    g_state.total_cores = static_cast<int>(cores.size());

    std::vector<CoreInfo> big_cores;
    for (const auto & c : cores) {
        bool is_little = (c.capacity > 0 && c.capacity < 380) && (c.max_freq_khz == 0 || c.max_freq_khz < 2350000);
        if (!is_little) big_cores.push_back(c);
    }
    if (big_cores.size() < 2) big_cores = cores;

    std::sort(big_cores.begin(), big_cores.end(), [](const CoreInfo & a, const CoreInfo & b) {
        if (a.max_freq_khz != b.max_freq_khz) return a.max_freq_khz < b.max_freq_khz;
        if (a.capacity != b.capacity) return a.capacity < b.capacity;
        return a.id < b.id;
    });

    g_state.gate_cores.clear();
    size_t gate_n = std::min<size_t>(4, big_cores.size());
    for (size_t i = 0; i < gate_n; ++i) {
        g_state.gate_cores.push_back(big_cores[i].id);
    }

    g_state.compute_cores.clear();
#ifdef __ANDROID__
    size_t comp_n = std::min<size_t>(6, big_cores.size());
#else
    size_t comp_n = std::min<size_t>(12, std::max<size_t>(4, big_cores.size() / 2));
    if (comp_n > big_cores.size()) comp_n = big_cores.size();
#endif
    for (size_t i = big_cores.size() - comp_n; i < big_cores.size(); ++i) {
        g_state.compute_cores.push_back(big_cores[i].id);
    }
}

using backend_score_fn_t = int (*)();
using backend_init_fn_t = ggml_backend_reg_t (*)();
using threadpool_params_init_fn_t = void (*)(struct ggml_threadpool_params *, int);
using threadpool_new_fn_t = struct ggml_threadpool * (*)(struct ggml_threadpool_params *);

static void * open_backend_so(const char * so_name, const std::string & lib_dir) {
    void * h = nullptr;
    if (!lib_dir.empty()) {
        std::string full = lib_dir + "/" + so_name;
        h = dlopen(full.c_str(), RTLD_NOW | RTLD_LOCAL);
    }
    if (!h) {
        h = dlopen(so_name, RTLD_NOW | RTLD_LOCAL);
    }
    return h;
}

static void init_backends_locked(const std::string & lib_dir) {
    if (g_state.initialized) return;
    g_state.native_lib_dir = lib_dir;
    discover_soc_and_topology_locked();

    void * cpu_handle = nullptr;

#ifdef __ANDROID__
    const char * cpu_candidates[] = {
        "libggml-cpu-android_armv9.2_2.so",
        "libggml-cpu-android_armv9.2_1.so",
        "libggml-cpu-android_armv9.0_1.so",
        "libggml-cpu-android_armv8.6_1.so",
        "libggml-cpu-android_armv8.2_2.so",
        "libggml-cpu-android_armv8.2_1.so",
        "libggml-cpu-android_armv8.0_1.so",
    };
    int best_score = -1;
    std::string best_so_name;

    for (const char * cand : cpu_candidates) {
        void * h = open_backend_so(cand, lib_dir);
        if (!h) continue;
        auto score_fn = reinterpret_cast<backend_score_fn_t>(dlsym(h, "ggml_backend_score"));
        int s = score_fn ? score_fn() : 1;
        LOGI("Probed CPU backend %s -> score=%d", cand, s);
        if (s > 0 && s > best_score) {
            if (cpu_handle) dlclose(cpu_handle);
            best_score = s;
            cpu_handle = h;
            best_so_name = cand;
        } else {
            dlclose(h);
        }
    }

    if (cpu_handle) {
        auto init_fn = reinterpret_cast<backend_init_fn_t>(dlsym(cpu_handle, "ggml_backend_init"));
        if (init_fn) {
            ggml_backend_reg_t reg = init_fn();
            if (reg) {
                ggml_backend_register(reg);
                if (ggml_backend_reg_dev_count(reg) > 0) {
                    g_state.cpu_dev = ggml_backend_reg_dev_get(reg, 0);
                }
                g_state.active_isa_variant = best_so_name;
                g_state.kleidiai_enabled = true;
            }
        }
    }

    if (!lib_dir.empty()) {
        setenv("GGML_HEXAGON_LIBHTP_DIR", lib_dir.c_str(), 1);
        std::string dsp_path = lib_dir + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp";
        setenv("CDSP_LIBRARY_PATH", dsp_path.c_str(), 1);
        setenv("ADSP_LIBRARY_PATH", dsp_path.c_str(), 1);
    }
    setenv("GGML_HEXAGON_POWER_MODE", "burst", 0);
    setenv("GGML_HEXAGON_HMX_MIN_NROWS", "2", 0);
    setenv("GGML_HEXAGON_HMX_PIPE_MIN", "2", 0);

    if (void * hex_h = open_backend_so("libggml-hexagon.so", lib_dir)) {
        auto hex_init = reinterpret_cast<backend_init_fn_t>(dlsym(hex_h, "ggml_backend_init"));
        if (hex_init) {
            ggml_backend_reg_t hex_reg = hex_init();
            if (hex_reg && ggml_backend_reg_dev_count(hex_reg) > 0) {
                ggml_backend_register(hex_reg);
                ggml_backend_dev_t dev0 = ggml_backend_reg_dev_get(hex_reg, 0);
                g_state.hexagon_available = true;
                g_state.hexagon_dev = dev0;
                const char * dname = dev0 ? ggml_backend_dev_name(dev0) : "HTP0";
                const char * ddesc = dev0 ? ggml_backend_dev_description(dev0) : "Qualcomm Hexagon HTP NPU";
                g_state.hexagon_npu_name = std::string(dname ? dname : "HTP0") + " (" + std::string(ddesc ? ddesc : "Hexagon") + ")";
                g_state.hexagon_npu_status = "ready";
                LOGI("Registered Qualcomm Hexagon NPU backend: %s", g_state.hexagon_npu_name.c_str());
            } else {
                g_state.hexagon_npu_status = "driver_or_sandbox_unavailable";
                dlclose(hex_h);
            }
        } else {
            dlclose(hex_h);
        }
    } else {
        g_state.hexagon_npu_status = "library_not_present";
    }

    if (void * ocl_h = open_backend_so("libggml-opencl.so", lib_dir)) {
        auto ocl_init = reinterpret_cast<backend_init_fn_t>(dlsym(ocl_h, "ggml_backend_init"));
        if (ocl_init) {
            ggml_backend_reg_t ocl_reg = ocl_init();
            if (ocl_reg && ggml_backend_reg_dev_count(ocl_reg) > 0) {
                ggml_backend_register(ocl_reg);
                ggml_backend_dev_t dev0 = ggml_backend_reg_dev_get(ocl_reg, 0);
                g_state.opencl_available = true;
                g_state.opencl_dev = dev0;
                const char * desc = dev0 ? ggml_backend_dev_description(dev0) : "Adreno OpenCL GPU";
                g_state.opencl_gpu_name = desc ? desc : "Adreno OpenCL GPU";
                LOGI("Registered Adreno OpenCL GPU backend: %s", g_state.opencl_gpu_name.c_str());
            }
        }
    }

    if (void * vk_h = open_backend_so("libggml-vulkan.so", lib_dir)) {
        auto vk_init = reinterpret_cast<backend_init_fn_t>(dlsym(vk_h, "ggml_backend_init"));
        if (vk_init) {
            ggml_backend_reg_t vk_reg = vk_init();
            if (vk_reg && ggml_backend_reg_dev_count(vk_reg) > 0) {
                ggml_backend_register(vk_reg);
                ggml_backend_dev_t dev0 = ggml_backend_reg_dev_get(vk_reg, 0);
                g_state.vulkan_available = true;
                g_state.vulkan_dev = dev0;
                const char * desc = dev0 ? ggml_backend_dev_description(dev0) : "Vulkan GPU";
                g_state.vulkan_gpu_name = desc ? desc : "Vulkan GPU";
                LOGI("Registered Vulkan GPU backend: %s", g_state.vulkan_gpu_name.c_str());
            }
        }
    }

    if (g_state.hexagon_available) {
        g_state.active_accelerator = "Hexagon NPU (" + g_state.hexagon_npu_name + ")";
    } else if (g_state.opencl_available) {
        g_state.active_accelerator = "Adreno OpenCL (" + g_state.opencl_gpu_name + ")";
    } else if (g_state.vulkan_available) {
        g_state.active_accelerator = "Vulkan GPU (" + g_state.vulkan_gpu_name + ")";
    } else {
        g_state.active_accelerator = "CPU (" + g_state.active_isa_variant + ")";
    }

    unsigned long hwcap = getauxval(AT_HWCAP);
    unsigned long hwcap2 = getauxval(AT_HWCAP2);
    g_state.has_fp16    = (hwcap & (1UL << 10)) != 0 || best_so_name.find("armv8.2_2") != std::string::npos || best_so_name.find("armv8.6") != std::string::npos || best_so_name.find("armv9") != std::string::npos;
    g_state.has_dotprod = (hwcap & (1UL << 20)) != 0 || best_so_name.find("armv8.2") != std::string::npos || best_so_name.find("armv8.6") != std::string::npos || best_so_name.find("armv9") != std::string::npos;
    g_state.has_i8mm    = (hwcap2 & (1UL << 13)) != 0 || best_so_name.find("armv8.6") != std::string::npos || best_so_name.find("armv9") != std::string::npos;
    g_state.has_sve2    = (hwcap2 & (1UL << 1)) != 0 || best_so_name.find("armv9.0") != std::string::npos || best_so_name.find("armv9.2_2") != std::string::npos;
    g_state.has_sme     = (hwcap2 & (1UL << 23)) != 0 || best_so_name.find("armv9.2") != std::string::npos;
#else
    // Linux x86_64 dynamic plugin probing: CPU plugin (with ISA score guard) + optional NVIDIA CUDA plugin
    cpu_handle = open_backend_so("libggml-cpu.so", lib_dir);
    if (cpu_handle) {
        auto score_fn = reinterpret_cast<backend_score_fn_t>(dlsym(cpu_handle, "ggml_backend_score"));
        int cpu_score = score_fn ? score_fn() : 1;
        auto init_fn = reinterpret_cast<backend_init_fn_t>(dlsym(cpu_handle, "ggml_backend_init"));
        if (cpu_score > 0 && init_fn) {
            ggml_backend_reg_t reg = init_fn();
            if (reg) {
                ggml_backend_register(reg);
                if (ggml_backend_reg_dev_count(reg) > 0) {
                    g_state.cpu_dev = ggml_backend_reg_dev_get(reg, 0);
                }
            }
        } else {
            LOGW("libggml-cpu.so rejected by ggml_backend_score()=%d (host CPU lacks required ISA features)", cpu_score);
            dlclose(cpu_handle);
            cpu_handle = nullptr;
        }
    } else if (!lib_dir.empty()) {
        ggml_backend_load_all_from_path(lib_dir.c_str());
    } else {
        ggml_backend_load_all();
    }
    g_state.active_isa_variant = "linux-x86_64-cpu";

    const char * disable_cuda_env = std::getenv("MILOCO_DISABLE_CUDA");
    bool cuda_disabled = (disable_cuda_env && std::strcmp(disable_cuda_env, "1") == 0);
    if (!cuda_disabled) {
        if (void * cuda_h = open_backend_so("libggml-cuda.so", lib_dir)) {
            auto cuda_init = reinterpret_cast<backend_init_fn_t>(dlsym(cuda_h, "ggml_backend_init"));
            if (cuda_init) {
                ggml_backend_reg_t cuda_reg = cuda_init();
                size_t ndev = cuda_reg ? ggml_backend_reg_dev_count(cuda_reg) : 0;
                if (cuda_reg && ndev > 0) {
                    ggml_backend_register(cuda_reg);
                    size_t chosen_idx = 0;
                    const char * dev_idx_env = std::getenv("MILOCO_CUDA_DEVICE");
                    if (dev_idx_env && dev_idx_env[0] != '\0') {
                        long parsed = std::strtol(dev_idx_env, nullptr, 10);
                        if (parsed >= 0 && static_cast<size_t>(parsed) < ndev) {
                            chosen_idx = static_cast<size_t>(parsed);
                        }
                    }
                    ggml_backend_dev_t dev = ggml_backend_reg_dev_get(cuda_reg, chosen_idx);
                    if (dev) {
                        g_state.cuda_available = true;
                        g_state.cuda_dev = dev;
                        const char * dname = ggml_backend_dev_name(dev);
                        const char * ddesc = ggml_backend_dev_description(dev);
                        g_state.cuda_gpu_name = std::string(dname ? dname : "CUDA0") + " (" + std::string(ddesc ? ddesc : "NVIDIA CUDA") + ")";
                        LOGI("Registered Linux NVIDIA CUDA backend: %s (count=%zu)", g_state.cuda_gpu_name.c_str(), ndev);
                    }
                } else {
                    LOGW("libggml-cuda.so loaded but 0 NVIDIA CUDA devices visible; falling back to x86 CPU");
                    dlclose(cuda_h);
                }
            } else {
                dlclose(cuda_h);
            }
        }
    }

    if (g_state.cuda_available) {
        g_state.active_accelerator = "NVIDIA CUDA (" + g_state.cuda_gpu_name + ")";
    } else {
        g_state.active_accelerator = "CPU (" + g_state.active_isa_variant + ")";
    }
#endif

    llama_backend_init();

#ifdef __ANDROID__
    threadpool_params_init_fn_t tp_params_init_fn = nullptr;
    threadpool_new_fn_t tp_new_fn = nullptr;
    if (cpu_handle) {
        tp_params_init_fn = reinterpret_cast<threadpool_params_init_fn_t>(dlsym(cpu_handle, "ggml_threadpool_params_init"));
        tp_new_fn = reinterpret_cast<threadpool_new_fn_t>(dlsym(cpu_handle, "ggml_threadpool_new"));
    }
    if (!tp_params_init_fn) {
        tp_params_init_fn = reinterpret_cast<threadpool_params_init_fn_t>(dlsym(RTLD_DEFAULT, "ggml_threadpool_params_init"));
    }
    if (tp_params_init_fn && tp_new_fn && !g_state.gate_cores.empty()) {
        ggml_threadpool_params p;
        tp_params_init_fn(&p, static_cast<int>(g_state.gate_cores.size()));
        memset(p.cpumask, 0, sizeof(p.cpumask));
        for (int cid : g_state.gate_cores) {
            if (cid >= 0 && cid < GGML_MAX_N_THREADS) p.cpumask[cid] = true;
        }
        p.strict_cpu = true;
        p.poll = 50;
        g_state.tp_gate = tp_new_fn(&p);
    }
    if (tp_params_init_fn && tp_new_fn && !g_state.compute_cores.empty()) {
        ggml_threadpool_params p;
        tp_params_init_fn(&p, static_cast<int>(g_state.compute_cores.size()));
        memset(p.cpumask, 0, sizeof(p.cpumask));
        for (int cid : g_state.compute_cores) {
            if (cid >= 0 && cid < GGML_MAX_N_THREADS) p.cpumask[cid] = true;
        }
        p.strict_cpu = true;
        p.poll = 50;
        g_state.tp_compute = tp_new_fn(&p);
    }
#endif

    g_state.initialized = true;
}

static bool detect_is_gemma4_vocab(const llama_vocab * vocab) {
    if (!vocab) return false;
    llama_token toks[4];
    int n1 = llama_tokenize(vocab, "<|turn>", 7, toks, 4, false, true);
    int n2 = llama_tokenize(vocab, "<|channel>", 10, toks, 4, false, true);
    return (n1 == 1 && n2 == 1);
}

static void collect_candidate_tokens(const llama_vocab * vocab, const std::string & word, std::vector<llama_token> & out) {
    out.clear();
    if (!vocab || word.empty()) return;
    std::string lw(word);
    for (char & c : lw) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));

    const std::pair<std::string, bool> variants[3] = {
        {word, false},
        {std::string(" ") + word, true},
        {lw, false},
    };
    for (const auto & kv : variants) {
        llama_token toks[8];
        int n = llama_tokenize(vocab, kv.first.c_str(), static_cast<int32_t>(kv.first.size()), toks, 8, false, false);
        if (n >= 1 && (!kv.second || n == 1)) {
            llama_token t0 = toks[0];
            if (std::find(out.begin(), out.end(), t0) == out.end()) {
                out.push_back(t0);
            }
        }
    }
}

static void forget_seq0_locked() {
    g_state.cached_valid = false;
    g_state.cached_base_pos = 0;
    g_state.seq0_is_chat = false;
    g_state.seq0_shares_pinned_prefix = false;
    g_state.active_chat_kv_toks.clear();
    g_state.active_seq0_segments.clear();
}

static void forget_pin_locked() {
    g_state.pinned_chat_prefix_toks.clear();
    g_state.pinned_prefix_segments.clear();
    g_state.pinned_prefix_is_think = false;
    g_state.seq0_shares_pinned_prefix = false;
}

static ChatSegments legacy_text_segments(const std::vector<llama_token> & tokens) {
    if (tokens.empty()) return {};
    return {{ChatSegmentType::TEXT, tokens, {}, 0, static_cast<llama_pos>(tokens.size())}};
}

static void set_legacy_pin_locked(const std::vector<llama_token> & tokens, size_t count, bool think) {
    g_state.pinned_chat_prefix_toks.assign(tokens.begin(), tokens.begin() + count);
    g_state.pinned_prefix_segments = legacy_text_segments(g_state.pinned_chat_prefix_toks);
    g_state.pinned_prefix_is_think = think;
    g_state.seq0_shares_pinned_prefix = true;
}

static void unload_gguf_locked() {
    g_state.cached_valid = false;
    g_state.cached_base_pos = 0;

    if (g_state.mtp_ctx) {
        if (g_state.mtp_top_k_sampler) {
            llama_set_sampler(g_state.mtp_ctx, 0, nullptr);
        }
        llama_free(g_state.mtp_ctx);
        g_state.mtp_ctx = nullptr;
    }
    if (g_state.mtp_top_k_sampler) {
        llama_sampler_free(g_state.mtp_top_k_sampler);
        g_state.mtp_top_k_sampler = nullptr;
    }
    g_state.mtp_backend_sampling = false;
    if (g_state.mtp_model) {
        llama_model_free(g_state.mtp_model);
        g_state.mtp_model = nullptr;
    }
    g_state.mtp_shared_kv = false;

    if (g_state.mtmd_ctx) {
        mtmd_free(g_state.mtmd_ctx);
        g_state.mtmd_ctx = nullptr;
    }
    g_state.mtmd_supports_audio = false;
    g_state.mtmd_supports_vision = false;

    if (g_state.ctx) {
        llama_detach_threadpool(g_state.ctx);
        llama_free(g_state.ctx);
        g_state.ctx = nullptr;
    }
    if (g_state.model) {
        llama_model_free(g_state.model);
        g_state.model = nullptr;
    }

    g_state.loaded_gguf_path.clear();
    g_state.loaded_mmproj_path.clear();
    g_state.loaded_mtp_path.clear();
    g_state.loaded_jev_filename.clear();
    g_state.loaded_butler_filename.clear();
    g_state.loaded_mmproj_filename.clear();
    g_state.loaded_mtp_filename.clear();
    g_state.loaded_accel_mode = -1;
    g_state.is_gemma4_model = false;
    g_state.active_offload_dev = nullptr;
    g_state.active_is_hexagon = false;
    g_state.active_is_cuda = false;
    g_state.active_gpu_layers = 0;
    g_state.wake_token_candidates.clear();
    g_state.sleep_token_candidates.clear();
    forget_seq0_locked();
    forget_pin_locked();
    g_state.loaded_n_ctx = 0;
    g_state.loaded_n_seq_max = 1;
    g_state.kv_cache_type = "f16";
    g_state.last_chat_prompt_tokens = -1;
    g_state.last_chat_cached_tokens = -1;
    g_state.last_chat_reused_media = 0;
    g_state.last_chat_prefix_audio = 0;
    g_state.last_chat_prefill_ms = -1;
    g_state.last_chat_decode_ms = -1;
    g_state.last_chat_generated_tokens = -1;
    g_state.last_chat_cache_source_seq = -1;
}

static long read_mem_total_mb() {
    std::ifstream f("/proc/meminfo");
    if (!f.is_open()) return 8192;
    std::string key;
    long kb = 0;
    while (f >> key >> kb) {
        if (key == "MemTotal:") {
            return kb / 1024L;
        }
        f.ignore(std::numeric_limits<std::streamsize>::max(), '\n');
    }
    return 8192;
}

static bool can_resume_chat_seq(llama_memory_t mem, llama_seq_id seq, llama_pos common_pos,
                                llama_pos stored_end, llama_pos n_swa) {
    if (common_pos <= 0 || common_pos > stored_end || !mem) return false;
    const llama_pos swa_min = llama_memory_seq_pos_min(mem, seq);
    const llama_pos last_pos = llama_memory_seq_pos_max(mem, seq);
    if (swa_min < 0 || last_pos < common_pos - 1) return false;
    if (n_swa == 0) return true;
    if (common_pos == stored_end && last_pos == common_pos - 1) {
        // At the physical tail, Gemma masks keys with query_pos - key_pos >= n_swa.
        // Validate even this tail: speculative decoding may have removed a draft.
        return swa_min <= std::max<llama_pos>(0, common_pos - n_swa + 1);
    }
    return swa_min == 0 || (common_pos >= n_swa && swa_min <= common_pos - n_swa);
}

static bool trim_resumable_seq(llama_memory_t mem, llama_seq_id seq, llama_pos keep_end) {
    if (!mem) return false;
    const llama_pos actual_end = llama_memory_seq_pos_max(mem, seq) + 1;
    if (!can_resume_chat_seq(mem, seq, keep_end, actual_end, g_state.is_gemma4_model ? 512 : 0)) return false;
    return keep_end == actual_end || llama_memory_seq_rm(mem, seq, keep_end, -1);
}

static void clear_seq0_only_locked() {
    llama_memory_t mem = g_state.ctx ? llama_get_memory(g_state.ctx) : nullptr;
    if (mem) {
        llama_memory_seq_rm(mem, 0, -1, -1);
    }
    forget_seq0_locked();
}

static void clear_all_kv_locked() {
    llama_memory_t mem = g_state.ctx ? llama_get_memory(g_state.ctx) : nullptr;
    if (mem) {
        llama_memory_clear(mem, false);
    }
    forget_seq0_locked();
    forget_pin_locked();
}

static bool ensure_gguf_loaded_locked(
    const std::string & target_gguf_path,
    const std::string & target_mmproj_path,
    const std::string & target_mtp_path,
    bool is_butler_capable,
    int accel_mode // 0=AUTO_BEST, 1=HEXAGON_NPU, 2=ADRENO_GPU, 3=CPU_ONLY, 4=CUDA_GPU
) {
    if (target_gguf_path.empty()) {
        unload_gguf_locked();
        return false;
    }
    if (g_state.model && g_state.ctx &&
        g_state.loaded_gguf_path == target_gguf_path &&
        g_state.loaded_mmproj_path == target_mmproj_path &&
        g_state.loaded_mtp_path == target_mtp_path &&
        g_state.loaded_accel_mode == accel_mode) {
        return true;
    }

    unload_gguf_locked();

    struct AccelCandidate {
        std::string label;
        ggml_backend_dev_t dev;
        bool is_hexagon;
        bool is_cuda;
    };
    std::vector<AccelCandidate> candidates;
    if (accel_mode == 0) {
        if (g_state.hexagon_available && g_state.hexagon_dev) {
            candidates.push_back({"Hexagon NPU (" + g_state.hexagon_npu_name + ")", g_state.hexagon_dev, true, false});
        }
        if (g_state.cuda_available && g_state.cuda_dev) {
            candidates.push_back({"NVIDIA CUDA (" + g_state.cuda_gpu_name + ")", g_state.cuda_dev, false, true});
        }
        if (g_state.opencl_available && g_state.opencl_dev) {
            candidates.push_back({"Adreno OpenCL (" + g_state.opencl_gpu_name + ")", g_state.opencl_dev, false, false});
        }
        if (g_state.vulkan_available && g_state.vulkan_dev) {
            candidates.push_back({"Vulkan GPU (" + g_state.vulkan_gpu_name + ")", g_state.vulkan_dev, false, false});
        }
    } else if (accel_mode == 1) {
        if (g_state.hexagon_available && g_state.hexagon_dev) {
            candidates.push_back({"Hexagon NPU (" + g_state.hexagon_npu_name + ")", g_state.hexagon_dev, true, false});
        }
        if (g_state.cuda_available && g_state.cuda_dev) {
            candidates.push_back({"NVIDIA CUDA (" + g_state.cuda_gpu_name + ")", g_state.cuda_dev, false, true});
        }
        if (g_state.opencl_available && g_state.opencl_dev) {
            candidates.push_back({"Adreno OpenCL (" + g_state.opencl_gpu_name + ")", g_state.opencl_dev, false, false});
        }
    } else if (accel_mode == 2) {
        if (g_state.opencl_available && g_state.opencl_dev) {
            candidates.push_back({"Adreno OpenCL (" + g_state.opencl_gpu_name + ")", g_state.opencl_dev, false, false});
        }
        if (g_state.cuda_available && g_state.cuda_dev) {
            candidates.push_back({"NVIDIA CUDA (" + g_state.cuda_gpu_name + ")", g_state.cuda_dev, false, true});
        }
        if (g_state.vulkan_available && g_state.vulkan_dev) {
            candidates.push_back({"Vulkan GPU (" + g_state.vulkan_gpu_name + ")", g_state.vulkan_dev, false, false});
        }
    } else if (accel_mode == 4) {
        if (g_state.cuda_available && g_state.cuda_dev) {
            candidates.push_back({"NVIDIA CUDA (" + g_state.cuda_gpu_name + ")", g_state.cuda_dev, false, true});
        }
    }
    candidates.push_back({"CPU (" + g_state.active_isa_variant + ")", nullptr, false, false});

    llama_model * m = nullptr;
    llama_context * c = nullptr;
    std::string chosen_label = "CPU";
    ggml_backend_dev_t chosen_dev = nullptr;
    bool chosen_is_hexagon = false;
    bool chosen_is_cuda = false;
    llama_flash_attn_type chosen_flash_attn = LLAMA_FLASH_ATTN_TYPE_AUTO;
    ggml_type chosen_type_k = GGML_TYPE_F16;
    ggml_type chosen_type_v = GGML_TYPE_F16;
    uint32_t chosen_n_seq_max = 1;
    bool chosen_kv_unified = false;

    const long mem_total_mb = read_mem_total_mb();
    const int threads = static_cast<int>(g_state.compute_cores.empty() ? 4 : g_state.compute_cores.size());
    for (const auto & cand : candidates) {
        llama_model_params mparams = llama_model_default_params();
        ggml_backend_dev_t dev_list[2] = { cand.dev ? cand.dev : g_state.cpu_dev, nullptr };
        if (cand.dev != nullptr) {
            mparams.devices = dev_list;
            mparams.n_gpu_layers = 99;
            mparams.load_mode = cand.is_hexagon ? LLAMA_LOAD_MODE_NONE : LLAMA_LOAD_MODE_AUTO;
        } else {
            mparams.devices = g_state.cpu_dev ? dev_list : nullptr;
            mparams.n_gpu_layers = 0;
            mparams.load_mode = LLAMA_LOAD_MODE_AUTO;
        }

        llama_model * trial_m = llama_model_load_from_file(target_gguf_path.c_str(), mparams);
        if (!trial_m) {
            LOGW("GGUF load failed on %s for %s, trying next backend...", cand.label.c_str(), target_gguf_path.c_str());
            if (cand.is_hexagon) g_state.hexagon_npu_status = "model_fallback_to_gpu";
            continue;
        }

        const int32_t train_ctx = std::max<int32_t>(2048, llama_model_n_ctx_train(trial_m));
        const bool trial_is_gemma4 = detect_is_gemma4_vocab(llama_model_get_vocab(trial_m));

        // Build adaptive descending n_ctx ladder:
        // Gemma 4 E4B uses 4 global KV layers + 20 SWA-512 layers, so 128K Q8_0 KV is only ~1.10 GiB!
        std::vector<int32_t> ctx_ladder;
        if (is_butler_capable && trial_is_gemma4) {
#ifdef __ANDROID__
            const int32_t max_target = (mem_total_mb >= 11000) ? 131072 : ((mem_total_mb >= 7000) ? 32768 : 8192);
#else
            const int32_t max_target = 131072;
#endif
            const int32_t raw_steps[] = { 131072, 65536, 32768, 16384, 8192, 4096 };
            for (int32_t step : raw_steps) {
                int32_t clamped = std::min(step, std::min(max_target, train_ctx));
                if (clamped >= 4096 && (ctx_ladder.empty() || ctx_ladder.back() != clamped)) {
                    ctx_ladder.push_back(clamped);
                }
            }
        } else if (is_butler_capable) {
            const int32_t raw_steps[] = { 16384, 8192, 4096 };
            for (int32_t step : raw_steps) {
                int32_t clamped = std::min(step, train_ctx);
                if (clamped >= 2048 && (ctx_ladder.empty() || ctx_ladder.back() != clamped)) {
                    ctx_ladder.push_back(clamped);
                }
            }
        } else {
            ctx_ladder = { std::min(4096, train_ctx), 2048 };
        }
        if (ctx_ladder.empty()) ctx_ladder.push_back(4096);

        llama_context * trial_c = nullptr;
        llama_flash_attn_type trial_fa = LLAMA_FLASH_ATTN_TYPE_AUTO;
        ggml_type trial_tk = GGML_TYPE_F16;
        ggml_type trial_tv = GGML_TYPE_F16;
        uint32_t trial_n_seq = is_butler_capable ? 10u : 1u;
        bool trial_unified = is_butler_capable;

        for (int32_t cand_ctx : ctx_ladder) {
            // Try Q8_0 KV + FlashAttn first for butler models (halves 128K KV RAM: ~1.10 GiB vs ~2.08 GiB);
            // fall back cleanly to F16 KV if a backend rejects quantized V cache.
            struct KvAttempt {
                llama_flash_attn_type fa;
                ggml_type tk;
                ggml_type tv;
                uint32_t n_seq;
            };
            std::vector<KvAttempt> kv_attempts;
            if (is_butler_capable) {
                // Reserve seq_id=0 (live), seq_id=1 (pinned chat prefix), seq_id=2..9 (up to 8 Tree MTP leaves)
                kv_attempts.push_back({ LLAMA_FLASH_ATTN_TYPE_ENABLED, GGML_TYPE_Q8_0, GGML_TYPE_Q8_0, 10u });
                kv_attempts.push_back({ LLAMA_FLASH_ATTN_TYPE_ENABLED, GGML_TYPE_Q8_0, GGML_TYPE_Q8_0, 2u });
                kv_attempts.push_back({ LLAMA_FLASH_ATTN_TYPE_ENABLED, GGML_TYPE_F16, GGML_TYPE_F16, 10u });
                kv_attempts.push_back({ LLAMA_FLASH_ATTN_TYPE_ENABLED, GGML_TYPE_F16, GGML_TYPE_F16, 2u });
                kv_attempts.push_back({ LLAMA_FLASH_ATTN_TYPE_AUTO, GGML_TYPE_F16, GGML_TYPE_F16, 2u });
            } else {
                kv_attempts.push_back({ LLAMA_FLASH_ATTN_TYPE_AUTO, GGML_TYPE_F16, GGML_TYPE_F16, 1u });
            }
            for (const auto & kva : kv_attempts) {
                llama_context_params cparams = llama_context_default_params();
                cparams.n_ctx = static_cast<uint32_t>(cand_ctx);
                cparams.n_batch = 512;
                cparams.n_ubatch = 256;
                cparams.n_seq_max = kva.n_seq;
                cparams.kv_unified = trial_unified;
                cparams.swa_full = false;
                cparams.flash_attn_type = kva.fa;
                cparams.type_k = kva.tk;
                cparams.type_v = kva.tv;
                cparams.n_outputs_max = is_butler_capable ? 32u : 1u;
                cparams.n_outputs_max_per_seq = cparams.n_outputs_max;
                cparams.n_threads = threads;
                cparams.n_threads_batch = threads;

                trial_c = llama_init_from_model(trial_m, cparams);
                if (trial_c) {
                    trial_fa = kva.fa;
                    trial_tk = kva.tk;
                    trial_tv = kva.tv;
                    trial_n_seq = kva.n_seq;
                    break;
                }
            }
            if (trial_c) break;
            LOGW("llama_init_from_model failed on %s at n_ctx=%d; stepping down...", cand.label.c_str(), cand_ctx);
        }

        if (!trial_c) {
            LOGW("llama_init_from_model failed on %s across all n_ctx steps, trying next backend...", cand.label.c_str());
            llama_model_free(trial_m);
            if (cand.is_hexagon) g_state.hexagon_npu_status = "ctx_fallback_to_gpu";
            continue;
        }

        m = trial_m;
        c = trial_c;
        chosen_label = cand.label;
        chosen_dev = cand.dev;
        chosen_is_hexagon = cand.is_hexagon;
        chosen_is_cuda = cand.is_cuda;
        chosen_flash_attn = trial_fa;
        chosen_type_k = trial_tk;
        chosen_type_v = trial_tv;
        chosen_n_seq_max = trial_n_seq;
        chosen_kv_unified = trial_unified;
        if (cand.is_hexagon) g_state.hexagon_npu_status = "active";
        break;
    }

    if (!m || !c) {
        LOGW("Failed to load GGUF model on all backends: %s", target_gguf_path.c_str());
        return false;
    }

    const llama_vocab * vocab = llama_model_get_vocab(m);
    g_state.is_gemma4_model = detect_is_gemma4_vocab(vocab);
    g_state.loaded_n_ctx = static_cast<int32_t>(llama_n_ctx(c));
    g_state.loaded_n_seq_max = chosen_n_seq_max;
    g_state.kv_cache_type = (chosen_type_k == GGML_TYPE_Q8_0 && chosen_type_v == GGML_TYPE_Q8_0) ? "q8_0" : "f16";
    collect_candidate_tokens(vocab, "WAKE", g_state.wake_token_candidates);
    collect_candidate_tokens(vocab, "SLEEP", g_state.sleep_token_candidates);
    g_state.wake_token_candidates.erase(
        std::remove_if(g_state.wake_token_candidates.begin(), g_state.wake_token_candidates.end(), [&](llama_token t) {
            return std::find(g_state.sleep_token_candidates.begin(), g_state.sleep_token_candidates.end(), t) != g_state.sleep_token_candidates.end();
        }),
        g_state.wake_token_candidates.end()
    );

    g_state.model = m;
    g_state.ctx = c;
    g_state.loaded_gguf_path = target_gguf_path;
    g_state.loaded_mmproj_path = target_mmproj_path;
    g_state.loaded_mtp_path = target_mtp_path;
    g_state.loaded_accel_mode = accel_mode;
    g_state.active_accelerator = chosen_label;
    g_state.active_offload_dev = chosen_dev;
    g_state.active_is_hexagon = chosen_is_hexagon;
    g_state.active_is_cuda = chosen_is_cuda;
    g_state.active_gpu_layers = chosen_dev ? llama_model_n_layer(m) : 0;

    std::string base = basename_of(target_gguf_path);
    g_state.loaded_jev_filename = base;
    g_state.loaded_butler_filename = is_butler_capable ? base : "";

    // Load multimodal projector (`mmproj`) for native audio + vision if provided
    if (!target_mmproj_path.empty()) {
        mtmd_context_params mp = mtmd_context_params_default();
        mp.use_gpu = (chosen_dev != nullptr);
        mp.device = chosen_dev;
        mp.n_threads = threads;
        mp.warmup = false;
        mp.image_max_tokens = 280;
        mtmd_context * mctx = mtmd_init_from_file(target_mmproj_path.c_str(), m, mp);
        if (!mctx && mp.use_gpu) {
            LOGW("mtmd_init_from_file failed on offload device %s; retrying on CPU...", chosen_label.c_str());
            mp.use_gpu = false;
            mp.device = nullptr;
            mctx = mtmd_init_from_file(target_mmproj_path.c_str(), m, mp);
        }
        if (mctx) {
            g_state.mtmd_ctx = mctx;
            g_state.mtmd_supports_audio = mtmd_support_audio(mctx);
            g_state.mtmd_supports_vision = mtmd_support_vision(mctx);
            g_state.loaded_mmproj_filename = basename_of(target_mmproj_path);
            LOGI("Loaded mtmd mmproj '%s' (audio=%d, vision=%d)", g_state.loaded_mmproj_filename.c_str(),
                 g_state.mtmd_supports_audio ? 1 : 0, g_state.mtmd_supports_vision ? 1 : 0);
        } else {
            LOGW("Failed to load mtmd mmproj: %s", target_mmproj_path.c_str());
        }
    }

    // Load MTP speculative draft sidecar ONLY on NPU (`HTP0`) or NVIDIA `CUDA` (never pure CPU!)
    if (!target_mtp_path.empty() && chosen_dev != nullptr && (chosen_is_hexagon || chosen_is_cuda)) {
        llama_model_params mtp_mp = llama_model_default_params();
        ggml_backend_dev_t mtp_devs[2] = { chosen_dev, nullptr };
        mtp_mp.devices = mtp_devs;
        mtp_mp.n_gpu_layers = 99;
        mtp_mp.load_mtp = true;
        mtp_mp.load_mode = chosen_is_hexagon ? LLAMA_LOAD_MODE_NONE : LLAMA_LOAD_MODE_AUTO;
        llama_model * mtp_m = llama_model_load_from_file(target_mtp_path.c_str(), mtp_mp);
        if (mtp_m) {
            llama_context_params mtp_cp = llama_context_default_params();
            mtp_cp.ctx_type = LLAMA_CONTEXT_TYPE_MTP;
            mtp_cp.n_ctx = llama_n_ctx(c);
            mtp_cp.n_batch = 16;
            mtp_cp.n_ubatch = 16;
            mtp_cp.n_seq_max = 1;
            mtp_cp.kv_unified = chosen_kv_unified;
            mtp_cp.swa_full = false;
            mtp_cp.flash_attn_type = chosen_flash_attn;
            mtp_cp.type_k = chosen_type_k;
            mtp_cp.type_v = chosen_type_v;
            mtp_cp.n_outputs_max = 4;
            mtp_cp.n_outputs_max_per_seq = 4;
            mtp_cp.n_threads = threads;
            mtp_cp.n_threads_batch = threads;
            mtp_cp.ctx_other = c;
            llama_context * mtp_c = llama_init_from_model(mtp_m, mtp_cp);
            if (mtp_c && llama_get_ctx_other(mtp_c) == c) {
                llama_set_embeddings_nextn(c, true, true);
                llama_set_embeddings_nextn(mtp_c, true, true);
                // Attach on-NPU/GPU top_k(4) backend sampler to eliminate 262K-vocab CPU softmax scans during drafting
                llama_sampler * mtp_smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
                llama_sampler_chain_add(mtp_smpl, llama_sampler_init_top_k(4));
                if (llama_set_sampler(mtp_c, 0, mtp_smpl)) {
                    g_state.mtp_top_k_sampler = mtp_smpl;
                    g_state.mtp_backend_sampling = true;
                } else {
                    llama_sampler_free(mtp_smpl);
                    g_state.mtp_top_k_sampler = nullptr;
                    g_state.mtp_backend_sampling = false;
                }
                g_state.mtp_model = mtp_m;
                g_state.mtp_ctx = mtp_c;
                g_state.mtp_shared_kv = true;
                g_state.loaded_mtp_filename = basename_of(target_mtp_path);
                LOGI("Loaded shared-KV MTP sidecar '%s' on %s (n_ctx=%d, kv=%s, tree_seqs=%u, mtp_topk_backend=%d)",
                     g_state.loaded_mtp_filename.c_str(), chosen_label.c_str(),
                     g_state.loaded_n_ctx, g_state.kv_cache_type.c_str(),
                     chosen_n_seq_max, g_state.mtp_backend_sampling ? 1 : 0);
            } else {
                if (mtp_c) llama_free(mtp_c);
                llama_model_free(mtp_m);
                LOGW("MTP sidecar failed shared-KV init on %s; continuing without MTP", chosen_label.c_str());
            }
        } else {
            LOGW("Failed to load MTP sidecar: %s", target_mtp_path.c_str());
        }
    }

    LOGI("Loaded GGUF '%s' on %s (layers=%d, n_ctx=%d, kv=%s, n_seq=%u, gemma4=%d, mtmd=%d, mtp=%d)",
         base.c_str(), chosen_label.c_str(), llama_model_n_layer(m),
         g_state.loaded_n_ctx, g_state.kv_cache_type.c_str(), chosen_n_seq_max,
         g_state.is_gemma4_model ? 1 : 0, g_state.mtmd_ctx ? 1 : 0, g_state.mtp_ctx ? 1 : 0);
    return true;
}

static bool batch_fill_tokens(
    llama_batch_ext * batch,
    const llama_token * tokens,
    int32_t n_tokens,
    llama_pos pos_0,
    bool want_last_logits = true,
    bool want_all_logits = false
) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n_tokens; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        if (idx < 0) return false;
        const llama_pos pos = pos_0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
        if (want_all_logits) {
            llama_batch_ext_set_output_logits(batch, idx, true);
        }
    }
    if (!want_all_logits && n_tokens > 0 && want_last_logits) {
        llama_batch_ext_set_output_logits(batch, n_tokens - 1, true);
    }
    return true;
}

static bool eval_tokens_chunked(
    llama_context * ctx,
    const llama_token * tokens,
    int32_t n_toks,
    llama_pos start_pos,
    bool want_last_logits,
    llama_pos & out_end_pos
) {
    llama_batch_ext_ptr batch(llama_batch_ext_init(ctx));
    if (!batch) return false;
    const int32_t n_batch_cap = std::max<int32_t>(1, static_cast<int32_t>(llama_n_batch(ctx)));
    int32_t off = 0;
    llama_pos pos = start_pos;
    while (off < n_toks) {
        if (should_abort_background()) return false;
        int32_t chunk = std::min(n_batch_cap, n_toks - off);
        bool is_last = (off + chunk >= n_toks);
        if (!batch_fill_tokens(batch.get(), tokens + off, chunk, pos, want_last_logits && is_last) ||
            llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) return false;
        off += chunk;
        pos += chunk;
    }
    out_end_pos = pos;
    return true;
}

static bool eval_tokens_chunked(llama_context * ctx, const std::vector<llama_token> & tokens,
                                llama_pos start_pos, bool want_last_logits, llama_pos & end_pos) {
    return eval_tokens_chunked(ctx, tokens.data(), static_cast<int32_t>(tokens.size()),
                               start_pos, want_last_logits, end_pos);
}

static void configure_threads_locked(bool throttled, bool compute_heavy) {
    if (!g_state.ctx) return;
    if (throttled && g_state.tp_gate) {
        llama_attach_threadpool(g_state.ctx, g_state.tp_gate, g_state.tp_gate);
        int n_thr = std::min<int>(3, static_cast<int>(g_state.gate_cores.size()));
        llama_set_n_threads(g_state.ctx, std::max(1, n_thr), std::max(1, n_thr));
    } else if (compute_heavy && g_state.tp_compute) {
        llama_attach_threadpool(g_state.ctx, g_state.tp_compute, g_state.tp_compute);
        int n_thr = static_cast<int>(g_state.compute_cores.size());
        llama_set_n_threads(g_state.ctx, std::max(1, n_thr), std::max(1, n_thr));
    } else if (g_state.tp_gate) {
        llama_attach_threadpool(g_state.ctx, g_state.tp_gate, g_state.tp_gate);
        int n_thr = static_cast<int>(g_state.gate_cores.size());
        llama_set_n_threads(g_state.ctx, std::max(1, n_thr), std::max(1, n_thr));
    } else {
        int n_thr = static_cast<int>(compute_heavy ? g_state.compute_cores.size() : g_state.gate_cores.size());
        if (throttled) n_thr = std::min(4, n_thr);
        llama_set_n_threads(g_state.ctx, std::max(1, n_thr), std::max(1, n_thr));
    }
}

static bool tokenize_string(const llama_vocab * vocab, const std::string & text, bool add_special, bool parse_special, std::vector<llama_token> & out) {
    int32_t need = -llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()), nullptr, 0, add_special, parse_special);
    if (need <= 0) need = static_cast<int32_t>(text.size()) + 16;
    out.resize(static_cast<size_t>(need) + 8);
    int32_t n = llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()), out.data(), static_cast<int32_t>(out.size()), add_special, parse_special);
    if (n < 0) return false;
    out.resize(static_cast<size_t>(n));
    return true;
}

static std::string strip_media_marker(const std::string & input, const char * marker) {
    if (!marker || marker[0] == '\0') return input;
    const std::string m(marker);
    if (input.find(m) == std::string::npos) return input;
    std::string out;
    out.reserve(input.size());
    size_t pos = 0;
    while (pos < input.size()) {
        size_t found = input.find(m, pos);
        if (found == std::string::npos) {
            out.append(input, pos, input.size() - pos);
            break;
        }
        out.append(input, pos, found - pos);
        pos = found + m.size();
    }
    return out;
}

static std::string build_context_prefix_text(
    const std::string & sys_prompt,
    const std::string & context_text,
    size_t n_media_markers,
    const char * marker
) {
    std::ostringstream ss;
    const std::string safe_ctx = strip_media_marker(context_text, marker);
    if (g_state.is_gemma4_model) {
        ss << "<|turn>system\n" << sys_prompt << "<turn|>\n";
        ss << "<|turn>user\n";
    } else {
        ss << "<|im_start|>system\n" << sys_prompt << "<|im_end|>\n";
        ss << "<|im_start|>user\n";
    }
    for (size_t i = 0; i < n_media_markers; ++i) {
        ss << marker << "\n";
    }
    ss << safe_ctx;
    return ss.str();
}

static std::string build_ordered_context_prefix_text(
    const std::string & sys_prompt,
    const std::string & context_text,
    const std::vector<std::string> & media_labels,
    const char * marker
) {
    std::ostringstream ss;
    const std::string safe_ctx = strip_media_marker(context_text, marker);
    if (g_state.is_gemma4_model) {
        ss << "<|turn>system\n" << sys_prompt << "<turn|>\n";
        ss << "<|turn>user\n";
    } else {
        ss << "<|im_start|>system\n" << sys_prompt << "<|im_end|>\n";
        ss << "<|im_start|>user\n";
    }
    // Emit ordered labeled media BEFORE text context, matching Gemma 4's native multimodal
    // template (`<|turn>user\n<media>...\n<text>`) while preserving exact media order & labels.
    for (size_t i = 0; i < media_labels.size(); ++i) {
        const std::string safe_label = strip_media_marker(media_labels[i], marker);
        if (!safe_label.empty()) {
            ss << safe_label << "\n";
        }
        ss << marker << "\n";
    }
    if (!safe_ctx.empty()) {
        ss << safe_ctx;
    }
    return ss.str();
}

static std::string build_turn_suffix_text(const llama_vocab * vocab, const std::string & user_prompt) {
    std::ostringstream ss;
    if (g_state.is_gemma4_model) {
        ss << "\n\n" << user_prompt << "<turn|>\n";
        ss << "<|turn>model\n";
    } else {
        ss << "\n\n" << user_prompt << "<|im_end|>\n";
        ss << "<|im_start|>assistant\n";
        llama_token tp[4];
        if (llama_tokenize(vocab, "<think>", 7, tp, 4, false, true) == 1) {
            ss << "<think>\n\n</think>\n";
        }
    }
    return ss.str();
}

// Helper RAII container for mtmd_bitmap* pointers
struct BitmapListGuard {
    std::vector<mtmd_bitmap *> items;
    ~BitmapListGuard() {
        for (auto * b : items) {
            if (b) mtmd_bitmap_free(b);
        }
    }
};

// Gemma 4's Conformer audio encoder subsamples at 40ms/token with a local conv receptive field.
// Tight VAD/TTS cuts (<240ms trailing silence) truncate right context on the final syllable.
static constexpr size_t kMinAudioTrailingSilenceSamples = 3840; // 240ms @ 16 kHz
static constexpr float kAudioSilenceThreshold = 300.0f / 32768.0f;

static void ensure_audio_trailing_silence(std::vector<float> & samples) {
    if (samples.empty()) return;
    size_t trailing_silent = 0;
    for (size_t i = samples.size(); i > 0 && trailing_silent < kMinAudioTrailingSilenceSamples; --i) {
        if (std::fabs(samples[i - 1]) > kAudioSilenceThreshold) break;
        ++trailing_silent;
    }
    if (trailing_silent < kMinAudioTrailingSilenceSamples) {
        samples.resize(samples.size() + (kMinAudioTrailingSilenceSamples - trailing_silent), 0.0f);
    }
}

static bool extract_media_bitmaps(
    JNIEnv * env,
    jobjectArray jImageJpegs,
    jbyteArray jAudioPcm16k,
    BitmapListGuard & out,
    std::string & err_out
) {
    if (jImageJpegs != nullptr) {
        jsize n_imgs = env->GetArrayLength(jImageJpegs);
        if (n_imgs > 0 && (!g_state.mtmd_ctx || !g_state.mtmd_supports_vision)) {
            err_out = "mmproj_vision_not_loaded";
            return false;
        }
        mtmd_helper_init_opt opt = mtmd_helper_init_opt_default();
        for (jsize i = 0; i < n_imgs; ++i) {
            auto jba = static_cast<jbyteArray>(env->GetObjectArrayElement(jImageJpegs, i));
            if (!jba) continue;
            jsize len = env->GetArrayLength(jba);
            if (len > 0) {
                std::vector<unsigned char> buf(static_cast<size_t>(len));
                env->GetByteArrayRegion(jba, 0, len, reinterpret_cast<jbyte *>(buf.data()));
                mtmd_helper_bitmap_wrapper w = mtmd_helper_bitmap_init_from_buf(
                    g_state.mtmd_ctx, buf.data(), buf.size(), false, opt
                );
                if (!w.bitmap) {
                    env->DeleteLocalRef(jba);
                    err_out = "image_decode_failed";
                    return false;
                }
                out.items.push_back(w.bitmap);
            }
            env->DeleteLocalRef(jba);
        }
    }

    if (jAudioPcm16k != nullptr) {
        jsize n_bytes = env->GetArrayLength(jAudioPcm16k);
        if (n_bytes >= 2) {
            if (!g_state.mtmd_ctx || !g_state.mtmd_supports_audio) {
                err_out = "mmproj_audio_not_loaded";
                return false;
            }
            size_t n_samples = static_cast<size_t>(n_bytes / 2);
            std::vector<int16_t> pcm16(n_samples);
            env->GetByteArrayRegion(jAudioPcm16k, 0, static_cast<jsize>(n_samples * 2), reinterpret_cast<jbyte *>(pcm16.data()));
            std::vector<float> pcmf32(n_samples);
            for (size_t i = 0; i < n_samples; ++i) {
                pcmf32[i] = static_cast<float>(pcm16[i]) / 32768.0f;
            }
            ensure_audio_trailing_silence(pcmf32);
            mtmd_bitmap * ab = mtmd_bitmap_init_from_audio(pcmf32.size(), pcmf32.data());
            if (!ab) {
                err_out = "audio_bitmap_init_failed";
                return false;
            }
            out.items.push_back(ab);
        }
    }
    return true;
}

static bool eval_multimodal_prefix_locked(
    const std::string & prefix_text,
    const std::vector<mtmd_bitmap *> & bitmaps,
    llama_pos & out_base_pos,
    std::string & err_out
) {
    // Clear ONLY seq_id = 0 so pinned chat Prefix KV-Cache in seq_id = 1 survives background FastQA!
    clear_seq0_only_locked();

    auto run_eval = [&](llama_pos & pos_out, std::string & local_err) -> bool {
        if (!bitmaps.empty()) {
            if (!g_state.mtmd_ctx) {
                local_err = "mmproj_not_loaded";
                return false;
            }
            mtmd_input_chunks * chunks = mtmd_input_chunks_init();
            mtmd_input_text inp_txt;
            inp_txt.text = prefix_text.c_str();
            inp_txt.text_len = prefix_text.size();
            inp_txt.add_special = true;
            inp_txt.parse_special = true;

            std::vector<const mtmd_bitmap *> cbitmaps(bitmaps.begin(), bitmaps.end());
            int32_t tok_rc = mtmd_tokenize(g_state.mtmd_ctx, chunks, &inp_txt, cbitmaps.data(), cbitmaps.size());
            if (tok_rc != 0) {
                mtmd_input_chunks_free(chunks);
                local_err = "mtmd_tokenize_failed_" + std::to_string(tok_rc);
                return false;
            }
            llama_pos new_n_past = 0;
            int32_t eval_rc = mtmd_helper_eval_chunks(
                g_state.mtmd_ctx,
                g_state.ctx,
                chunks,
                /*n_past=*/0,
                /*seq_id=*/0,
                static_cast<int32_t>(llama_n_batch(g_state.ctx)),
                /*logits_last=*/false,
                &new_n_past
            );
            mtmd_input_chunks_free(chunks);
            if (eval_rc != 0) {
                local_err = "mtmd_eval_chunks_failed_" + std::to_string(eval_rc);
                return false;
            }
            pos_out = new_n_past;
            return true;
        }

        const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
        std::vector<llama_token> toks;
        if (!tokenize_string(vocab, prefix_text, true, true, toks) || toks.empty()) {
            local_err = "prefix_tokenize_failed";
            return false;
        }
        const int32_t max_prefix = static_cast<int32_t>(llama_n_ctx(g_state.ctx)) - 256;
        if (static_cast<int32_t>(toks.size()) > max_prefix && max_prefix > 128) {
            int32_t head_keep = max_prefix / 3;
            int32_t tail_keep = max_prefix - head_keep;
            std::vector<llama_token> trimmed;
            trimmed.reserve(static_cast<size_t>(max_prefix));
            trimmed.insert(trimmed.end(), toks.begin(), toks.begin() + head_keep);
            trimmed.insert(trimmed.end(), toks.end() - tail_keep, toks.end());
            toks = std::move(trimmed);
        }
        if (!eval_tokens_chunked(g_state.ctx, toks, 0, false, pos_out)) {
            local_err = "prefix_eval_failed";
            return false;
        }
        return true;
    };

    if (run_eval(out_base_pos, err_out)) {
        return true;
    }
    if (!g_state.pinned_prefix_segments.empty()) {
        LOGW("FastQA prefix eval failed (%s) with pinned chat seq_id=1; clearing full KV and retrying once", err_out.c_str());
        clear_all_kv_locked();
        err_out.clear();
        return run_eval(out_base_pos, err_out);
    }
    return false;
}

static llama_token greedy_argmax_token(const float * logits, int32_t n_vocab, float * out_max_logit = nullptr, float * out_top1_prob = nullptr) {
    if (n_vocab <= 0) return 0;
    llama_token best_id = 0;
    float best_val = logits[0];
    int32_t i = 1;
    // 4-way unrolled scan for Arm64 NEON / x86 AVX auto-vectorization
    for (; i + 3 < n_vocab; i += 4) {
        const float v0 = logits[i];
        const float v1 = logits[i + 1];
        const float v2 = logits[i + 2];
        const float v3 = logits[i + 3];
        if (v0 > best_val) { best_val = v0; best_id = i; }
        if (v1 > best_val) { best_val = v1; best_id = i + 1; }
        if (v2 > best_val) { best_val = v2; best_id = i + 2; }
        if (v3 > best_val) { best_val = v3; best_id = i + 3; }
    }
    for (; i < n_vocab; ++i) {
        if (logits[i] > best_val) {
            best_val = logits[i];
            best_id = i;
        }
    }
    if (out_max_logit) *out_max_logit = best_val;
    if (out_top1_prob) {
        double sum = 0.0;
        for (int32_t j = 0; j < n_vocab; ++j) {
            float d = logits[j] - best_val;
            if (d > -20.0f) sum += std::exp(static_cast<double>(d));
        }
        *out_top1_prob = (sum > 0.0) ? static_cast<float>(1.0 / sum) : 1.0f;
    }
    return best_id;
}

static int extract_mtp_top_k(
    llama_context * mtp_ctx,
    int32_t idx,
    int32_t n_vocab,
    int k_want,
    llama_token * out_ids,
    float * out_logits
) {
    if (g_state.mtp_backend_sampling) {
        const llama_token * cands = llama_get_sampled_candidates_ith(mtp_ctx, idx);
        const float * clogs = llama_get_sampled_logits_ith(mtp_ctx, idx);
        const uint32_t cnt = cands ? llama_get_sampled_candidates_count_ith(mtp_ctx, idx) : 0;
        if (cands && clogs && cnt > 0) {
            const int n = std::min<int>(k_want, static_cast<int>(cnt));
            for (int j = 0; j < n; ++j) {
                out_ids[j] = cands[j];
                out_logits[j] = clogs[j];
            }
            // Backend OP_TOP_K does not guarantee descending logit order across CUDA/Hexagon; sort tiny top-k (k <= 4).
            for (int a = 0; a < n; ++a) {
                for (int b = a + 1; b < n; ++b) {
                    if (out_logits[b] > out_logits[a]) {
                        std::swap(out_logits[a], out_logits[b]);
                        std::swap(out_ids[a], out_ids[b]);
                    }
                }
            }
            return n;
        }
    }
    const float * lg = llama_get_logits_ith(mtp_ctx, idx);
    if (!lg || n_vocab <= 0) return 0;
    const int k = std::min<int>(k_want, std::min<int>(4, n_vocab));
    for (int j = 0; j < k; ++j) {
        out_ids[j] = 0;
        out_logits[j] = -std::numeric_limits<float>::infinity();
    }
    for (int32_t v = 0; v < n_vocab; ++v) {
        const float val = lg[v];
        if (val <= out_logits[k - 1]) continue;
        int pos = k - 1;
        while (pos > 0 && val > out_logits[pos - 1]) {
            out_logits[pos] = out_logits[pos - 1];
            out_ids[pos] = out_ids[pos - 1];
            --pos;
        }
        out_logits[pos] = val;
        out_ids[pos] = v;
    }
    return k;
}

struct MtpTreeNode {
    llama_token tok = 0;
    int parent = -1;
    int depth = 0;
    float score = 1.0f;
    std::vector<float> h_in;
    std::vector<int> children;
    std::vector<llama_seq_id> seq_ids;
    int32_t batch_idx = -1;
};

struct TreeSeqCleanupGuard {
    llama_memory_t mem = nullptr;
    std::vector<llama_seq_id> * extra_seqs = nullptr;
    ~TreeSeqCleanupGuard() {
        if (mem && extra_seqs) {
            for (llama_seq_id sid : *extra_seqs) {
                if (sid >= 2) {
                    llama_memory_seq_rm(mem, sid, -1, -1);
                }
            }
        }
    }
};

static bool has_completed_tool_call_stop(const std::string & generated) {
    // Never stop on a tool-call closing marker that appears inside an unclosed thinking block
    auto last_g4_open = generated.rfind("<|channel>thought");
    if (last_g4_open != std::string::npos) {
        auto close_after = generated.find("<channel|>", last_g4_open);
        if (close_after == std::string::npos) return false;
    }
    auto last_think_open = generated.rfind("<think>");
    if (last_think_open != std::string::npos) {
        auto close_after = generated.find("</think>", last_think_open);
        if (close_after == std::string::npos) return false;
    }

    // Check for a tool-call closing tag AFTER any closed thinking block
    size_t visible_start = 0;
    auto last_ch_close = generated.rfind("<channel|>");
    if (last_ch_close != std::string::npos) {
        visible_start = std::max(visible_start, last_ch_close + 10);
    }
    auto last_th_close = generated.rfind("</think>");
    if (last_th_close != std::string::npos) {
        visible_start = std::max(visible_start, last_th_close + 8);
    }
    return (generated.find("</tool_call>", visible_start) != std::string::npos) ||
           (generated.find("<tool_call|>", visible_start) != std::string::npos);
}

struct GenerationOutcome {
    std::string text;
    int generated_tokens = 0;
    long decode_ms = 0;
    double toks_per_sec = 0.0;
    llama_token first_token_id = -1;
    float first_token_logit = 0.0f;
    bool used_mtp = false;
    int mtp_drafted = 0;
    int mtp_accepted = 0;
    std::vector<llama_token> committed_kv_tokens;
    bool kv_consistent = true;
};

// Runs greedy generation starting from the already-computed logits at `pos` (after prefix decode).
// Uses Gemma 4 shared-KV MTP speculative decoding when available & enabled.
static GenerationOutcome run_greedy_generation_locked(
    llama_pos pos,
    int max_gen,
    bool allow_mtp
) {
    GenerationOutcome out;
    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    const int32_t n_vocab = llama_vocab_n_tokens(vocab);
    const int32_t max_ctx = static_cast<int32_t>(llama_n_ctx(g_state.ctx));
    const bool use_mtp = allow_mtp && (g_state.mtp_ctx != nullptr) && g_state.mtp_shared_kv && g_state.active_offload_dev != nullptr;
    const size_t n_embd = use_mtp ? static_cast<size_t>(llama_model_n_embd_out(g_state.model)) : 0;

    llama_batch_ext_ptr target_batch(llama_batch_ext_init(g_state.ctx));
    llama_batch_ext_ptr draft_batch(use_mtp ? llama_batch_ext_init(g_state.mtp_ctx) : nullptr);
    llama_batch_ext * batch_tgt = target_batch.get();
    llama_batch_ext * batch_dft = draft_batch.get();
    if (!batch_tgt) {
        out.kv_consistent = false;
        return out;
    }

    const float * init_logits = llama_get_logits_ith(g_state.ctx, -1);
    if (!init_logits) {
        out.kv_consistent = false;
        return out;
    }

    auto append_token = [&](llama_token tok) -> bool {
        if (llama_vocab_is_eog(vocab, tok)) return false;
        out.generated_tokens += 1;
        char piece[256];
        int n_bytes = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, true);
        if (n_bytes > 0) {
            out.text.append(piece, static_cast<size_t>(n_bytes));
        }
        return !has_completed_tool_call_stop(out.text);
    };

    auto t_gen_start = std::chrono::steady_clock::now();

    llama_token curr_tok = greedy_argmax_token(init_logits, n_vocab, &out.first_token_logit);
    out.first_token_id = curr_tok;
    if (!append_token(curr_tok)) {
        auto t_gen_end = std::chrono::steady_clock::now();
        out.decode_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_gen_end - t_gen_start).count();
        return out;
    }

    std::vector<float> cur_h;
    bool mtp_live = use_mtp && (batch_dft != nullptr) && (n_embd > 0);
    if (mtp_live) {
        const float * h0 = llama_get_embeddings_nextn_ith(g_state.ctx, -1);
        if (h0) {
            cur_h.assign(h0, h0 + n_embd);
            out.used_mtp = true;
        } else {
            mtp_live = false;
        }
    }

    // Tapered Dynamic Confidence Tree MTP parameters (proven optimal at 128K on Hexagon HTP0 & CUDA):
    // seq_id=0: live main branch; seq_id=1: RESERVED for pinned chat prefix; seq_id=2..9: temporary tree leaves.
    static constexpr int k_tree_width_sched[] = { 1, 3, 3, 3, 2, 2, 2, 1, 1 };
    static constexpr int k_tree_max_depth = static_cast<int>(sizeof(k_tree_width_sched) / sizeof(k_tree_width_sched[0]));
    static constexpr int k_tree_max_nodes = 20;
    static constexpr int k_tree_top_k_branch = 3;
    static constexpr float k_tree_min_branch_p = 0.12f;
    static constexpr float k_tree_min_cum_score = 0.05f;
    static constexpr float k_tree_stop_frontier = 0.10f;
    const int hw_tree_max_leaves = (g_state.loaded_n_seq_max >= 4u)
        ? std::min<int>(8, static_cast<int>(g_state.loaded_n_seq_max) - 2)
        : 1;
    // Tree MTP pays off dramatically when target verify latency >> draft step latency (e.g. mobile Hexagon NPU ~99ms vs 1.5ms).
    // On desktop CUDA (target verify ~6ms), short on-GPU linear MTP avoids extra draft/seq_cp latency and hits 200+ tok/s.
    const char * env_tree_mtp = std::getenv("MILOCO_TREE_MTP");
    const bool allow_tree_mtp = (hw_tree_max_leaves >= 2) &&
        ((env_tree_mtp && env_tree_mtp[0]) ? (env_tree_mtp[0] == '1') : g_state.active_is_hexagon);
    const int k_linear_max_draft = g_state.active_is_cuda ? 5 : 10;

    // Conservative bound on KV cells occupied exclusively by pinned seq_id=1 (outside live seq_id=0)
    const int pinned_extra_cells = g_state.seq0_shares_pinned_prefix
        ? 0
        : chat_end_pos(g_state.pinned_prefix_segments);

    llama_memory_t mem_tgt = llama_get_memory(g_state.ctx);
    const bool dbg_mtp = (std::getenv("MILOCO_DEBUG_FASTQA") != nullptr && std::getenv("MILOCO_DEBUG_FASTQA")[0] == '1');

    while (out.generated_tokens < max_gen && pos + 1 < max_ctx) {
        if (should_abort_background()) {
            out.kv_consistent = false;
            break;
        }
        const int rem_gen = max_gen - out.generated_tokens;
        const int avail_ctx = max_ctx - static_cast<int>(pos) - pinned_extra_cells - 2;
        // Scale leaf budget at very long contexts to keep llama_memory_seq_cp O(pos * leaves) metadata scan < ~2ms
        const int tree_max_leaves = !allow_tree_mtp ? 1
            : (pos >= 65536 ? 1 : (pos >= 24576 ? std::min(4, hw_tree_max_leaves) : hw_tree_max_leaves));
        const bool use_tree_mtp = (tree_max_leaves >= 2) && (avail_ctx >= 4);
        const int node_budget = std::min(k_tree_max_nodes, std::max(0, avail_ctx));

        if (mtp_live && use_tree_mtp && rem_gen >= 2 && node_budget >= 4) {
            const int depth_cap = std::min(k_tree_max_depth, std::min(rem_gen, avail_ctx));
            std::vector<MtpTreeNode> pool;
            pool.reserve(k_tree_max_nodes * 2);

            MtpTreeNode root;
            root.tok = curr_tok;
            root.parent = -1;
            root.depth = 0;
            root.score = 1.0f;
            root.h_in = cur_h;
            pool.push_back(std::move(root));

            std::vector<int> frontier = { 0 };
            for (int d = 0; d < depth_cap && !frontier.empty(); ++d) {
                if (d >= 4 && pool[frontier[0]].score < k_tree_stop_frontier) {
                    break;
                }
                llama_batch_ext_clear(batch_dft);
                bool batch_ok = true;
                for (size_t fi = 0; fi < frontier.size(); ++fi) {
                    const auto & nd = pool[frontier[fi]];
                    int32_t idx = llama_batch_ext_add_token(batch_dft, 0, nd.tok);
                    if (idx < 0) { batch_ok = false; break; }
                    // Shared-KV Gemma 4 MTP uses target frontier `pos` for every draft step
                    llama_batch_ext_set_pos(batch_dft, idx, &pos);
                    llama_batch_ext_set_output_logits(batch_dft, idx, true);
                    llama_embd embd_state = { nd.h_in.data(), 1, n_embd };
                    if (!llama_batch_ext_set_embd_state(batch_dft, idx, embd_state)) {
                        batch_ok = false;
                        break;
                    }
                }
                if (!batch_ok) {
                    if (dbg_mtp) fprintf(stderr, "[MTP DBG] tree set_embd_state failed at d=%d pos=%d\n", d, (int)pos);
                    mtp_live = false;
                    break;
                }
                int mtp_rc = llama_process(g_state.mtp_ctx, LLAMA_PROCESS_TYPE_DECODE, batch_dft);
                if (mtp_rc != 0) {
                    if (dbg_mtp) fprintf(stderr, "[MTP DBG] tree llama_process(mtp) failed rc=%d at d=%d pos=%d\n", mtp_rc, d, (int)pos);
                    mtp_live = false;
                    break;
                }

                std::vector<int> next_candidates;
                for (size_t fi = 0; fi < frontier.size(); ++fi) {
                    const int parent_id = frontier[fi];
                    const int32_t idx = static_cast<int32_t>(fi);
                    const float * d_next_h = llama_get_embeddings_nextn_ith(g_state.mtp_ctx, idx);
                    if (!d_next_h) continue;

                    llama_token top_ids[4];
                    float top_logits[4];
                    const int cnt = extract_mtp_top_k(g_state.mtp_ctx, idx, n_vocab, 4, top_ids, top_logits);
                    if (cnt <= 0) continue;

                    const int k_use = std::min(cnt, k_tree_top_k_branch);
                    float max_l = top_logits[0];
                    for (int k = 1; k < cnt; ++k) max_l = std::max(max_l, top_logits[k]);
                    float sum_e = 0.0f;
                    float probs[4] = { 0.0f, 0.0f, 0.0f, 0.0f };
                    for (int k = 0; k < cnt; ++k) {
                        probs[k] = std::exp(top_logits[k] - max_l);
                        sum_e += probs[k];
                    }
                    if (sum_e > 0.0f) {
                        for (int k = 0; k < cnt; ++k) probs[k] /= sum_e;
                    }

                    const float p_score = pool[parent_id].score;
                    for (int k = 0; k < k_use; ++k) {
                        const llama_token ctok = top_ids[k];
                        if (llama_vocab_is_eog(vocab, ctok)) continue;
                        if (k > 0 && probs[k] < k_tree_min_branch_p) continue;
                        const float cscore = p_score * probs[k];
                        if (k > 0 && cscore < k_tree_min_cum_score) continue;

                        MtpTreeNode child;
                        child.tok = ctok;
                        child.parent = parent_id;
                        child.depth = d + 1;
                        child.score = cscore;
                        child.h_in.assign(d_next_h, d_next_h + n_embd);
                        const int cid = static_cast<int>(pool.size());
                        pool.push_back(std::move(child));
                        next_candidates.push_back(cid);
                    }
                }

                std::sort(next_candidates.begin(), next_candidates.end(), [&](int a, int b) {
                    return pool[a].score > pool[b].score;
                });
                const int next_w = (d + 1 < k_tree_max_depth) ? k_tree_width_sched[d + 1] : 1;
                if (static_cast<int>(next_candidates.size()) > next_w) {
                    next_candidates.resize(static_cast<size_t>(next_w));
                }
                frontier = std::move(next_candidates);
            }

            if (pool.size() > 1) {
                // Prune pool to top `k_tree_max_nodes` & `tree_max_leaves`, preserving tree connectedness
                std::vector<int> order;
                order.reserve(pool.size() - 1);
                for (int i = 1; i < static_cast<int>(pool.size()); ++i) order.push_back(i);
                std::sort(order.begin(), order.end(), [&](int a, int b) {
                    if (pool[a].score != pool[b].score) return pool[a].score > pool[b].score;
                    return pool[a].depth < pool[b].depth;
                });

                std::vector<bool> keep(pool.size(), false);
                keep[0] = true;
                int kept_nodes = 1;
                int leaf_count = 1;
                std::vector<int> child_cnt(pool.size(), 0);
                for (int id : order) {
                    if (kept_nodes >= node_budget) break;
                    const int par = pool[id].parent;
                    if (!keep[par]) continue;
                    const int new_leaves = leaf_count + (child_cnt[par] == 0 ? 0 : 1);
                    if (new_leaves > tree_max_leaves) continue;
                    keep[id] = true;
                    child_cnt[par] += 1;
                    kept_nodes += 1;
                    leaf_count = new_leaves;
                }

                std::vector<MtpTreeNode> tree;
                tree.reserve(static_cast<size_t>(kept_nodes));
                std::vector<int> old_to_new(pool.size(), -1);
                int max_depth_in_tree = 0;
                for (size_t i = 0; i < pool.size(); ++i) {
                    if (!keep[i]) continue;
                    MtpTreeNode nd;
                    nd.tok = pool[i].tok;
                    nd.parent = (pool[i].parent >= 0) ? old_to_new[pool[i].parent] : -1;
                    nd.depth = pool[i].depth;
                    nd.score = pool[i].score;
                    if (nd.depth > max_depth_in_tree) max_depth_in_tree = nd.depth;
                    const int nid = static_cast<int>(tree.size());
                    old_to_new[i] = nid;
                    if (nd.parent >= 0) tree[nd.parent].children.push_back(nid);
                    tree.push_back(std::move(nd));
                }

                if (tree.size() > 1) {
                    // Assign leaf seq_ids: leaf 0 -> seq 0, extra leaves -> seq 2..9 (NEVER touch seq 1 pinned prefix!)
                    std::vector<llama_seq_id> active_extra_seqs;
                    TreeSeqCleanupGuard seq_guard { mem_tgt, &active_extra_seqs };

                    int next_leaf_idx = 0;
                    for (int i = 0; i < static_cast<int>(tree.size()); ++i) {
                        if (tree[i].children.empty()) {
                            llama_seq_id sid = (next_leaf_idx == 0) ? 0 : static_cast<llama_seq_id>(1 + next_leaf_idx);
                            next_leaf_idx += 1;
                            tree[i].seq_ids.push_back(sid);
                            if (sid != 0) active_extra_seqs.push_back(sid);
                        }
                    }
                    for (int i = static_cast<int>(tree.size()) - 1; i >= 1; --i) {
                        const int par = tree[i].parent;
                        for (llama_seq_id s : tree[i].seq_ids) {
                            tree[par].seq_ids.push_back(s);
                        }
                    }

                    for (llama_seq_id sid : active_extra_seqs) {
                        llama_memory_seq_cp(mem_tgt, 0, sid, -1, -1);
                    }

                    llama_batch_ext_clear(batch_tgt);
                    bool tgt_batch_ok = true;
                    for (int i = 0; i < static_cast<int>(tree.size()); ++i) {
                        const auto & nd = tree[i];
                        int32_t idx = llama_batch_ext_add_token(batch_tgt, nd.seq_ids[0], nd.tok);
                        if (idx < 0) { tgt_batch_ok = false; break; }
                        for (size_t si = 1; si < nd.seq_ids.size(); ++si) {
                            if (!llama_batch_ext_add_seq(batch_tgt, idx, nd.seq_ids[si])) {
                                tgt_batch_ok = false;
                                break;
                            }
                        }
                        if (!tgt_batch_ok) break;
                        const llama_pos p = pos + nd.depth;
                        llama_batch_ext_set_pos(batch_tgt, idx, &p);
                        llama_batch_ext_set_output_logits(batch_tgt, idx, true);
                        tree[i].batch_idx = idx;
                    }

                    if (!tgt_batch_ok || llama_process(g_state.ctx, LLAMA_PROCESS_TYPE_DECODE, batch_tgt) != 0) {
                        out.kv_consistent = false;
                        break;
                    }

                    out.mtp_drafted += max_depth_in_tree;

                    // Lazy winning-path walk: only argmax visited nodes along the accepted branch
                    int cur = 0;
                    int accepted = 0;
                    llama_token next_tok = -1;
                    bool keep_going = true;
                    while (true) {
                        const float * lg = llama_get_logits_ith(g_state.ctx, tree[cur].batch_idx);
                        if (!lg) { keep_going = false; out.kv_consistent = false; break; }
                        const llama_token pred = greedy_argmax_token(lg, n_vocab);
                        int matched_child = -1;
                        for (int c : tree[cur].children) {
                            if (tree[c].tok == pred) { matched_child = c; break; }
                        }
                        if (matched_child >= 0) {
                            cur = matched_child;
                            accepted += 1;
                            out.mtp_accepted += 1;
                            if (!append_token(pred) || out.generated_tokens >= max_gen) {
                                keep_going = false;
                                next_tok = pred;
                                break;
                            }
                        } else {
                            next_tok = pred;
                            if (!append_token(pred) || out.generated_tokens >= max_gen) {
                                keep_going = false;
                            }
                            break;
                        }
                    }

                    if (!out.kv_consistent) {
                        break;
                    }

                    // Reconstruct exact winning path [root .. cur] for committed_kv_tokens synchronization
                    std::vector<llama_token> win_path;
                    win_path.reserve(static_cast<size_t>(tree[cur].depth + 1));
                    for (int n_walk = cur; n_walk >= 0; n_walk = tree[n_walk].parent) {
                        win_path.push_back(tree[n_walk].tok);
                    }
                    std::reverse(win_path.begin(), win_path.end());
                    for (llama_token wt : win_path) {
                        out.committed_kv_tokens.push_back(wt);
                    }

                    const llama_seq_id win_seq = tree[cur].seq_ids[0];
                    const llama_pos keep_end = pos + tree[cur].depth + 1;

                    // Remove losing tree branches (NEVER touch seq_id = 1!)
                    if (win_seq != 0) {
                        llama_memory_seq_rm(mem_tgt, 0, -1, -1);
                    }
                    for (llama_seq_id sid : active_extra_seqs) {
                        if (sid != win_seq) {
                            llama_memory_seq_rm(mem_tgt, sid, -1, -1);
                        }
                    }
                    if (!trim_resumable_seq(mem_tgt, win_seq, keep_end)) {
                        out.kv_consistent = false;
                        break;
                    }
                    if (win_seq != 0) {
                        llama_memory_seq_cp(mem_tgt, win_seq, 0, -1, -1);
                        llama_memory_seq_rm(mem_tgt, win_seq, -1, -1);
                    }
                    // All extra seq_ids have been cleaned up; disarm RAII guard
                    active_extra_seqs.clear();

                    pos = keep_end;
                    curr_tok = next_tok;

                    if (!keep_going) break;
                    if (mtp_live) {
                        const float * h_acc = llama_get_embeddings_nextn_ith(g_state.ctx, tree[cur].batch_idx);
                        if (h_acc) {
                            cur_h.assign(h_acc, h_acc + n_embd);
                        } else {
                            mtp_live = false;
                        }
                    }
                    continue;
                }
            }
        }

        // Fallback: upgraded fast linear MTP (on-NPU top_k(4), zero 262K CPU exp() scan) when n_seq_max < 4
        std::vector<llama_token> drafts;
        if (mtp_live && !use_tree_mtp && rem_gen >= 2 && avail_ctx >= 2) {
            const int lin_cap = std::min(k_linear_max_draft, std::min(rem_gen, avail_ctx));
            llama_token d_in = curr_tok;
            std::vector<float> d_h = cur_h;
            float cum_p = 1.0f;
            for (int d = 0; d < lin_cap; ++d) {
                llama_batch_ext_clear(batch_dft);
                int32_t idx = llama_batch_ext_add_token(batch_dft, 0, d_in);
                if (idx < 0) break;
                llama_batch_ext_set_pos(batch_dft, idx, &pos);
                llama_batch_ext_set_output_logits(batch_dft, idx, true);
                llama_embd embd_state = { d_h.data(), 1, n_embd };
                if (!llama_batch_ext_set_embd_state(batch_dft, idx, embd_state)) {
                    mtp_live = false;
                    break;
                }
                int mtp_rc = llama_process(g_state.mtp_ctx, LLAMA_PROCESS_TYPE_DECODE, batch_dft);
                if (mtp_rc != 0) {
                    mtp_live = false;
                    break;
                }
                const float * d_next_h = llama_get_embeddings_nextn_ith(g_state.mtp_ctx, idx);
                if (!d_next_h) break;
                llama_token top_ids[4];
                float top_logits[4];
                const int cnt = extract_mtp_top_k(g_state.mtp_ctx, idx, n_vocab, 4, top_ids, top_logits);
                if (cnt <= 0) break;
                const llama_token d_tok = top_ids[0];
                if (llama_vocab_is_eog(vocab, d_tok)) break;

                float sum_e = 1.0f;
                for (int k = 1; k < cnt; ++k) sum_e += std::exp(top_logits[k] - top_logits[0]);
                cum_p *= (1.0f / sum_e);
                drafts.push_back(d_tok);
                if (d >= 3 && cum_p < 0.12f) break;
                d_in = d_tok;
                d_h.assign(d_next_h, d_next_h + n_embd);
            }
        }

        if (!drafts.empty()) {
            out.mtp_drafted += static_cast<int>(drafts.size());
            std::vector<llama_token> verify_toks;
            verify_toks.reserve(1 + drafts.size());
            verify_toks.push_back(curr_tok);
            verify_toks.insert(verify_toks.end(), drafts.begin(), drafts.end());

            if (!batch_fill_tokens(batch_tgt, verify_toks.data(), static_cast<int32_t>(verify_toks.size()), pos, true, /*want_all_logits=*/true) ||
                llama_process(g_state.ctx, LLAMA_PROCESS_TYPE_DECODE, batch_tgt) != 0) {
                out.kv_consistent = false;
                break;
            }

            int accepted = 0;
            llama_token next_tok = -1;
            bool keep_going = true;
            for (int j = 0; j < static_cast<int>(verify_toks.size()); ++j) {
                const float * lg = llama_get_logits_ith(g_state.ctx, j);
                if (!lg) { out.kv_consistent = false; break; }
                llama_token pred = greedy_argmax_token(lg, n_vocab);
                if (j < static_cast<int>(drafts.size()) && pred == drafts[static_cast<size_t>(j)]) {
                    accepted += 1;
                    out.mtp_accepted += 1;
                    if (!append_token(pred) || out.generated_tokens >= max_gen) {
                        keep_going = false;
                        next_tok = pred;
                        break;
                    }
                } else {
                    next_tok = pred;
                    if (!append_token(pred) || out.generated_tokens >= max_gen) {
                        keep_going = false;
                    }
                    break;
                }
            }

            if (!out.kv_consistent) break;
            const llama_pos keep_end = pos + accepted + 1;
            if (accepted < static_cast<int>(drafts.size())) {
                if (!trim_resumable_seq(mem_tgt, 0, keep_end)) {
                    out.kv_consistent = false;
                    break;
                }
            }
            for (int k = 0; k <= accepted; ++k) {
                out.committed_kv_tokens.push_back(verify_toks[static_cast<size_t>(k)]);
            }
            pos = keep_end;
            curr_tok = next_tok;

            if (!keep_going) break;
            if (mtp_live) {
                const float * h_acc = llama_get_embeddings_nextn_ith(g_state.ctx, accepted);
                if (h_acc) {
                    cur_h.assign(h_acc, h_acc + n_embd);
                } else {
                    mtp_live = false;
                }
            }
        } else {
            if (!batch_fill_tokens(batch_tgt, &curr_tok, 1, pos, true) ||
                llama_process(g_state.ctx, LLAMA_PROCESS_TYPE_DECODE, batch_tgt) != 0) {
                out.kv_consistent = false;
                break;
            }
            out.committed_kv_tokens.push_back(curr_tok);
            pos += 1;
            const float * lg = llama_get_logits_ith(g_state.ctx, -1);
            if (!lg) { out.kv_consistent = false; break; }
            curr_tok = greedy_argmax_token(lg, n_vocab);
            if (!append_token(curr_tok)) break;
            if (mtp_live) {
                const float * h_step = llama_get_embeddings_nextn_ith(g_state.ctx, -1);
                if (h_step) {
                    cur_h.assign(h_step, h_step + n_embd);
                } else {
                    mtp_live = false;
                }
            }
        }
    }

    auto t_gen_end = std::chrono::steady_clock::now();
    out.decode_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_gen_end - t_gen_start).count();
    if (out.generated_tokens > 0 && out.decode_ms > 0) {
        out.toks_per_sec = (static_cast<double>(out.generated_tokens) * 1000.0) / static_cast<double>(out.decode_ms);
        g_state.last_decode_toks_per_sec = out.toks_per_sec;
    }

    return out;
}

static std::string build_hardware_profile_json_locked() {
    std::ostringstream js;
    js << "{";
    js << "\"nativeLibraryLoaded\":true,";
    js << "\"engineLabel\":\"llama.cpp-unified-gemma4-mtmd-mtp\",";
    js << "\"socVendor\":\"" << json_escape(g_state.soc_vendor) << "\",";
    js << "\"socModel\":\"" << json_escape(g_state.soc_model) << "\",";
    js << "\"activeIsaVariant\":\"" << json_escape(g_state.active_isa_variant) << "\",";
    js << "\"activeAccelerator\":\"" << json_escape(g_state.active_accelerator) << "\",";
    js << "\"hasArmDotProd\":" << (g_state.has_dotprod ? "true" : "false") << ",";
    js << "\"hasArmI8mm\":" << (g_state.has_i8mm ? "true" : "false") << ",";
    js << "\"hasArmFp16\":" << (g_state.has_fp16 ? "true" : "false") << ",";
    js << "\"hasArmSve2\":" << (g_state.has_sve2 ? "true" : "false") << ",";
    js << "\"hasArmSme\":" << (g_state.has_sme ? "true" : "false") << ",";
    js << "\"kleidiAiEnabled\":" << (g_state.kleidiai_enabled ? "true" : "false") << ",";
    js << "\"hexagonNpuAvailable\":" << (g_state.hexagon_available ? "true" : "false") << ",";
    js << "\"hexagonNpuName\":\"" << json_escape(g_state.hexagon_npu_name) << "\",";
    js << "\"hexagonNpuStatus\":\"" << json_escape(g_state.hexagon_npu_status) << "\",";
    js << "\"openclGpuAvailable\":" << (g_state.opencl_available ? "true" : "false") << ",";
    js << "\"openclGpuName\":\"" << json_escape(g_state.opencl_gpu_name) << "\",";
    js << "\"vulkanGpuAvailable\":" << (g_state.vulkan_available ? "true" : "false") << ",";
    js << "\"vulkanGpuName\":\"" << json_escape(g_state.vulkan_gpu_name) << "\",";
    js << "\"cudaGpuAvailable\":" << (g_state.cuda_available ? "true" : "false") << ",";
    js << "\"cudaGpuName\":\"" << json_escape(g_state.cuda_gpu_name) << "\",";
    js << "\"activeGpuLayers\":" << g_state.active_gpu_layers << ",";
    js << "\"mtmdAudioReady\":" << (g_state.mtmd_supports_audio ? "true" : "false") << ",";
    js << "\"mtmdVisionReady\":" << (g_state.mtmd_supports_vision ? "true" : "false") << ",";
    js << "\"mtpSpeculativeReady\":" << (g_state.mtp_ctx != nullptr ? "true" : "false") << ",";
    js << "\"asrUsingNnapi\":" << (g_state.asr_using_nnapi ? "true" : "false") << ",";
    js << "\"totalCpuCores\":" << g_state.total_cores << ",";

    js << "\"gatePinnedCores\":[";
    for (size_t i = 0; i < g_state.gate_cores.size(); ++i) {
        if (i > 0) js << ",";
        js << g_state.gate_cores[i];
    }
    js << "],";

    js << "\"computePinnedCores\":[";
    for (size_t i = 0; i < g_state.compute_cores.size(); ++i) {
        if (i > 0) js << ",";
        js << g_state.compute_cores[i];
    }
    js << "],";

    auto emit_opt_str = [&](const char * k, const std::string & v) {
        if (!v.empty()) {
            js << "\"" << k << "\":\"" << json_escape(v) << "\",";
        } else {
            js << "\"" << k << "\":null,";
        }
    };
    emit_opt_str("loadedJevModelFile", g_state.loaded_jev_filename);
    emit_opt_str("loadedButlerModelFile", g_state.loaded_butler_filename);
    emit_opt_str("loadedMmprojModelFile", g_state.loaded_mmproj_filename);
    emit_opt_str("loadedMtpModelFile", g_state.loaded_mtp_filename);
    emit_opt_str("loadedOfflineAsrModelFile", g_state.loaded_asr_filename);

    if (g_state.last_jev_forward_ms >= 0) {
        js << "\"lastJevForwardMs\":" << g_state.last_jev_forward_ms << ",";
    } else {
        js << "\"lastJevForwardMs\":null,";
    }
    if (g_state.last_decode_toks_per_sec > 0.0) {
        char tps_buf[32];
        snprintf(tps_buf, sizeof(tps_buf), "%.1f", g_state.last_decode_toks_per_sec);
        js << "\"lastDecodeTokensPerSec\":" << tps_buf << ",";
    } else {
        js << "\"lastDecodeTokensPerSec\":null,";
    }
    js << "\"loadedContextTokens\":" << g_state.loaded_n_ctx << ",";
    js << "\"kvCacheType\":\"" << json_escape(g_state.kv_cache_type) << "\",";
    if (g_state.last_chat_prompt_tokens >= 0) {
        js << "\"lastChatPromptTokens\":" << g_state.last_chat_prompt_tokens << ",";
    } else {
        js << "\"lastChatPromptTokens\":null,";
    }
    if (g_state.last_chat_cached_tokens >= 0) {
        js << "\"lastChatCachedTokens\":" << g_state.last_chat_cached_tokens << ",";
    } else {
        js << "\"lastChatCachedTokens\":null,";
    }
    js << "\"lastChatPrefixAudio\":" << g_state.last_chat_prefix_audio << ",";
    js << "\"lastChatReusedMedia\":" << g_state.last_chat_reused_media << ",";
    js << "\"chatPinnedAudio\":" << std::count_if(g_state.pinned_prefix_segments.begin(), g_state.pinned_prefix_segments.end(),
        [](const ChatKvSegment & s) { return s.type == ChatSegmentType::PCM16; }) << ",";
    js << "\"chatPinnedThink\":" << (g_state.pinned_prefix_is_think ? "true" : "false") << ",";
    js << "\"chatSeq0IsChat\":" << (g_state.seq0_is_chat ? "true" : "false") << ",";
    if (g_state.last_chat_decode_ms >= 0) {
        js << "\"lastChatDecodeMs\":" << g_state.last_chat_decode_ms << ",";
        js << "\"lastChatGeneratedTokens\":" << g_state.last_chat_generated_tokens << ",";
    }
    if (g_state.last_chat_cache_source_seq >= 0) {
        js << "\"lastChatCacheSourceSeq\":" << g_state.last_chat_cache_source_seq << ",";
    }
    if (g_state.last_chat_prefill_ms >= 0) {
        js << "\"lastChatPrefillMs\":" << g_state.last_chat_prefill_ms;
    } else {
        js << "\"lastChatPrefillMs\":null";
    }
    js << "}";
    return js.str();
}

// Legacy Sherpa-ONNX dynamic loader (optional backward compatibility)
using fn_create_rec_t = const SherpaOnnxOfflineRecognizer * (*)(const SherpaOnnxOfflineRecognizerConfig *);
using fn_destroy_rec_t = void (*)(const SherpaOnnxOfflineRecognizer *);
using fn_create_stream_t = const SherpaOnnxOfflineStream * (*)(const SherpaOnnxOfflineRecognizer *);
using fn_destroy_stream_t = void (*)(const SherpaOnnxOfflineStream *);
using fn_accept_wave_t = void (*)(const SherpaOnnxOfflineStream *, int32_t, const float *, int32_t);
using fn_decode_stream_t = void (*)(const SherpaOnnxOfflineRecognizer *, const SherpaOnnxOfflineStream *);
using fn_get_result_t = const SherpaOnnxOfflineRecognizerResult * (*)(const SherpaOnnxOfflineStream *);
using fn_destroy_result_t = void (*)(const SherpaOnnxOfflineRecognizerResult *);

static void reload_sherpa_locked(const std::string & onnx_path, const std::string & tokens_path) {
    if (!g_state.sherpa_dl) {
        g_state.sherpa_dl = open_backend_so("libsherpa-onnx-c-api.so", g_state.native_lib_dir);
    }
    if (!g_state.sherpa_dl) return;

    auto destroy_rec = reinterpret_cast<fn_destroy_rec_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxDestroyOfflineRecognizer"));
    auto create_rec = reinterpret_cast<fn_create_rec_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxCreateOfflineRecognizer"));
    if (!create_rec || !destroy_rec) return;

    if (onnx_path.empty() || tokens_path.empty()) {
        if (g_state.sherpa_rec) {
            destroy_rec(g_state.sherpa_rec);
            g_state.sherpa_rec = nullptr;
        }
        g_state.loaded_asr_onnx_path.clear();
        g_state.loaded_asr_tokens_path.clear();
        g_state.loaded_asr_filename.clear();
        g_state.asr_using_nnapi = false;
        return;
    }

    if (g_state.sherpa_rec && g_state.loaded_asr_onnx_path == onnx_path && g_state.loaded_asr_tokens_path == tokens_path) {
        return;
    }
    if (g_state.sherpa_rec) {
        destroy_rec(g_state.sherpa_rec);
        g_state.sherpa_rec = nullptr;
    }

    int threads = static_cast<int>(g_state.gate_cores.empty() ? 4 : g_state.gate_cores.size());
    SherpaOnnxOfflineRecognizerConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.feat_config.sample_rate = 16000;
    cfg.feat_config.feature_dim = 80;
    cfg.model_config.paraformer.model = onnx_path.c_str();
    cfg.model_config.tokens = tokens_path.c_str();
    cfg.model_config.num_threads = threads;
    cfg.decoding_method = "greedy_search";

#ifdef __ANDROID__
    cfg.model_config.provider = "nnapi";
    const SherpaOnnxOfflineRecognizer * rec = create_rec(&cfg);
    if (rec) {
        g_state.sherpa_rec = rec;
        g_state.asr_using_nnapi = true;
    } else
#endif
    {
        cfg.model_config.provider = "cpu";
        g_state.sherpa_rec = create_rec(&cfg);
        g_state.asr_using_nnapi = false;
    }

    if (g_state.sherpa_rec) {
        g_state.loaded_asr_onnx_path = onnx_path;
        g_state.loaded_asr_tokens_path = tokens_path;
        g_state.loaded_asr_filename = basename_of(onnx_path);
    }
}

} // namespace

// =========================================================================
// Unified JNI exports for `com.miloco.core.inference.UnifiedNativeInferenceEngine`
// Shared identically across Android `:app` and Linux `:server-host`!
// =========================================================================

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeInitAndProfileJson(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jNativeLibDir
) {
    std::lock_guard<std::mutex> lock(g_state.mu);
    init_backends_locked(jstring_to_std(env, jNativeLibDir));
    std::string prof = build_hardware_profile_json_locked();
    return std_to_jstring(env, prof);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeReloadModelsJson(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jPrimaryGgufPath,
    jstring jMmprojPath,
    jstring jMtpPath,
    jboolean jIsButlerCapable,
    jstring jAsrOnnxPath,
    jstring jAsrTokensPath,
    jint jAccelMode
) {
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.initialized) init_backends_locked("");

    ensure_gguf_loaded_locked(
        jstring_to_std(env, jPrimaryGgufPath),
        jstring_to_std(env, jMmprojPath),
        jstring_to_std(env, jMtpPath),
        jIsButlerCapable == JNI_TRUE,
        static_cast<int>(jAccelMode)
    );
    reload_sherpa_locked(jstring_to_std(env, jAsrOnnxPath), jstring_to_std(env, jAsrTokensPath));

    std::string prof = build_hardware_profile_json_locked();
    return std_to_jstring(env, prof);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeEvaluateJevLogit(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jSummaryText,
    jboolean jHasVisualDiff,
    jboolean jThrottled
) {
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx) return -1.0f;

    std::string summary = jstring_to_std(env, jSummaryText);
    configure_threads_locked(jThrottled == JNI_TRUE, false);

    std::string sys_msg =
        "你是家庭门禁判别器。若状态包含烟火燃气漏水告警、到家、开门解锁、语音、人工接管、温度CO2功率突变或画面显著变化，只输出 WAKE；若为常规平稳心跳或无新增事件，只输出 SLEEP。";
    std::string usr_msg = "状态：" + summary + "\n画面变化：" + (jHasVisualDiff == JNI_TRUE ? "true" : "false");

    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    std::string prompt;
    if (g_state.is_gemma4_model) {
        prompt = "<|turn>system\n" + sys_msg + "<turn|>\n<|turn>user\n" + usr_msg + "<turn|>\n<|turn>model\n";
    } else {
        prompt = "<|im_start|>system\n" + sys_msg + "<|im_end|>\n<|im_start|>user\n" + usr_msg + "<|im_end|>\n<|im_start|>assistant\n";
        llama_token tp[4];
        if (llama_tokenize(vocab, "<think>", 7, tp, 4, false, true) == 1) {
            prompt += "<think>\n\n</think>\n";
        }
    }

    std::vector<llama_token> toks;
    if (!tokenize_string(vocab, prompt, true, true, toks) || toks.empty()) return -1.0f;
    const int32_t max_jev_ctx = std::min<int32_t>(480, static_cast<int32_t>(llama_n_ctx(g_state.ctx)) - 8);
    if (static_cast<int32_t>(toks.size()) > max_jev_ctx) {
        int32_t head_keep = std::min<int32_t>(96, max_jev_ctx / 3);
        int32_t tail_keep = max_jev_ctx - head_keep;
        std::vector<llama_token> trimmed;
        trimmed.reserve(static_cast<size_t>(max_jev_ctx));
        trimmed.insert(trimmed.end(), toks.begin(), toks.begin() + head_keep);
        trimmed.insert(trimmed.end(), toks.end() - tail_keep, toks.end());
        toks = std::move(trimmed);
    }

    auto t0 = std::chrono::steady_clock::now();
    clear_seq0_only_locked();
    llama_pos end_pos = 0;
    if (!eval_tokens_chunked(g_state.ctx, toks, 0, true, end_pos)) {
        if (!g_state.pinned_prefix_segments.empty()) {
            clear_all_kv_locked();
            end_pos = 0;
            if (!eval_tokens_chunked(g_state.ctx, toks, 0, true, end_pos)) return -1.0f;
        } else {
            return -1.0f;
        }
    }

    const float * logits = llama_get_logits_ith(g_state.ctx, -1);
    if (!logits || g_state.wake_token_candidates.empty() || g_state.sleep_token_candidates.empty()) return -1.0f;

    float z_wake = -1e9f;
    for (llama_token tid : g_state.wake_token_candidates) z_wake = std::max(z_wake, logits[tid]);
    float z_sleep = -1e9f;
    for (llama_token tid : g_state.sleep_token_candidates) z_sleep = std::max(z_sleep, logits[tid]);

    auto t1 = std::chrono::steady_clock::now();
    g_state.last_jev_forward_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();

    float diff = std::max(-12.0f, std::min(12.0f, z_wake - z_sleep));
    float prob = 1.0f / (1.0f + std::exp(-diff));
    return std::max(0.01f, std::min(0.99f, prob));
}

static bool extract_ordered_fastqa_bitmaps(
    JNIEnv * env,
    jintArray jMediaTypes,
    jobjectArray jMediaPayloads,
    BitmapListGuard & out,
    std::string & err_out
) {
    if (!jMediaTypes && !jMediaPayloads) return true;
    if (!jMediaTypes || !jMediaPayloads) {
        err_out = "ordered_media_array_mismatch";
        return false;
    }
    const jsize n_types = env->GetArrayLength(jMediaTypes);
    const jsize n_payloads = env->GetArrayLength(jMediaPayloads);
    if (n_types != n_payloads) {
        err_out = "ordered_media_length_mismatch";
        return false;
    }
    if (n_types == 0) return true;

    std::vector<jint> types(static_cast<size_t>(n_types));
    env->GetIntArrayRegion(jMediaTypes, 0, n_types, types.data());
    mtmd_helper_init_opt img_opt = mtmd_helper_init_opt_default();

    for (jsize i = 0; i < n_types; ++i) {
        auto jba = static_cast<jbyteArray>(env->GetObjectArrayElement(jMediaPayloads, i));
        if (!jba) {
            err_out = "ordered_media_null_payload";
            return false;
        }
        const jsize len = env->GetArrayLength(jba);
        if (types[i] == 0) {
            if (!g_state.mtmd_ctx || !g_state.mtmd_supports_vision) {
                env->DeleteLocalRef(jba);
                err_out = "mmproj_vision_not_loaded";
                return false;
            }
            if (len <= 0) {
                env->DeleteLocalRef(jba);
                err_out = "empty_image_payload";
                return false;
            }
            std::vector<unsigned char> buf(static_cast<size_t>(len));
            env->GetByteArrayRegion(jba, 0, len, reinterpret_cast<jbyte *>(buf.data()));
            env->DeleteLocalRef(jba);
            mtmd_helper_bitmap_wrapper w = mtmd_helper_bitmap_init_from_buf(
                g_state.mtmd_ctx, buf.data(), buf.size(), false, img_opt
            );
            if (!w.bitmap) {
                err_out = "image_decode_failed";
                return false;
            }
            out.items.push_back(w.bitmap);
        } else if (types[i] == 1) {
            if (!g_state.mtmd_ctx || !g_state.mtmd_supports_audio) {
                env->DeleteLocalRef(jba);
                err_out = "mmproj_audio_not_loaded";
                return false;
            }
            if (len < 2 || (len % 2) != 0) {
                env->DeleteLocalRef(jba);
                err_out = "invalid_audio_pcm_length";
                return false;
            }
            const size_t n_samples = static_cast<size_t>(len / 2);
            std::vector<int16_t> pcm16(n_samples);
            env->GetByteArrayRegion(jba, 0, len, reinterpret_cast<jbyte *>(pcm16.data()));
            env->DeleteLocalRef(jba);
            std::vector<float> pcmf32(n_samples);
            for (size_t s = 0; s < n_samples; ++s) {
                pcmf32[s] = static_cast<float>(pcm16[s]) / 32768.0f;
            }
            ensure_audio_trailing_silence(pcmf32);
            mtmd_bitmap * ab = mtmd_bitmap_init_from_audio(pcmf32.size(), pcmf32.data());
            if (!ab) {
                err_out = "audio_bitmap_init_failed";
                return false;
            }
            out.items.push_back(ab);
        } else {
            env->DeleteLocalRef(jba);
            err_out = "unsupported_media_type";
            return false;
        }
    }
    return true;
}

static std::string evaluate_fastqa_prefix_locked(
    const std::string & prefix_text,
    const std::vector<mtmd_bitmap *> & bitmaps,
    const std::vector<FastQaQuestion> & questions
) {
    auto t_prefill_start = std::chrono::steady_clock::now();
    llama_pos base_pos = 0;
    std::string eval_err;
    if (!eval_multimodal_prefix_locked(prefix_text, bitmaps, base_pos, eval_err)) {
        return "{\"ok\":false,\"error\":\"" + json_escape(eval_err) + "\"}";
    }
    auto t_prefill_end = std::chrono::steady_clock::now();
    long prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_prefill_end - t_prefill_start).count();

    g_state.cache_epoch_id += 1;
    g_state.cached_base_pos = base_pos;
    g_state.cached_valid = true;

    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    llama_memory_t mem = llama_get_memory(g_state.ctx);
    bool kv_rollback_ok = true;

    auto t_qa_start = std::chrono::steady_clock::now();
    std::ostringstream ans_js;
    ans_js << "{";
    bool first_q = true;
    const bool debug_fastqa = (std::getenv("MILOCO_DEBUG_FASTQA") != nullptr && std::getenv("MILOCO_DEBUG_FASTQA")[0] == '1');

    auto emit_probe_json = [&](const FastQaQuestion & q, const std::vector<llama_token> & probe_toks, const float * logits) {
        // Collect disjoint candidate first-tokens per option
        std::vector<std::vector<llama_token>> opt_cands(q.options.size());
        for (size_t k = 0; k < q.options.size(); ++k) {
            collect_candidate_tokens(vocab, q.options[k], opt_cands[k]);
        }
        // Remove any shared token appearing in multiple options to avoid tie ambiguity
        for (size_t a = 0; a < opt_cands.size(); ++a) {
            for (size_t b = a + 1; b < opt_cands.size(); ++b) {
                for (auto it = opt_cands[a].begin(); it != opt_cands[a].end(); ) {
                    auto f = std::find(opt_cands[b].begin(), opt_cands[b].end(), *it);
                    if (f != opt_cands[b].end()) {
                        opt_cands[b].erase(f);
                        it = opt_cands[a].erase(it);
                    } else {
                        ++it;
                    }
                }
            }
        }

        // Fail-closed candidate validation: every declared option MUST retain >= 1 disjoint first-token candidate!
        bool valid_probe = (q.options.size() >= 2);
        for (size_t k = 0; k < q.options.size(); ++k) {
            if (opt_cands[k].empty()) {
                valid_probe = false;
                break;
            }
        }
        if (!valid_probe) {
            if (!first_q) ans_js << ",";
            first_q = false;
            ans_js << "\"" << json_escape(q.id) << "\":{\"valid\":false,\"topOption\":\"UNKNOWN\",\"positiveProb\":0.00000,\"probabilities\":{}}";
            return;
        }

        std::vector<float> z(q.options.size(), -1e9f);
        float z_max = -1e9f;
        for (size_t k = 0; k < q.options.size(); ++k) {
            for (llama_token tid : opt_cands[k]) {
                z[k] = std::max(z[k], logits[tid]);
            }
            z_max = std::max(z_max, z[k]);
        }

        if (debug_fastqa) {
            int32_t nv = llama_vocab_n_tokens(vocab);
            std::vector<std::pair<float, llama_token>> top;
            top.reserve(6);
            for (int32_t i = 0; i < nv; ++i) {
                if (top.size() < 5 || logits[i] > top.back().first) {
                    top.emplace_back(logits[i], i);
                    std::sort(top.begin(), top.end(), [](const auto & a, const auto & b) { return a.first > b.first; });
                    if (top.size() > 5) top.pop_back();
                }
            }
            const llama_pos probe_end = base_pos + static_cast<llama_pos>(probe_toks.size());
            fprintf(stderr, "[FastQA DBG] q=%s base_pos=%d probe_end=%d tail_toks=[", q.id.c_str(), (int)base_pos, (int)probe_end);
            size_t tstart = probe_toks.size() > 8 ? probe_toks.size() - 8 : 0;
            for (size_t ti = tstart; ti < probe_toks.size(); ++ti) {
                fprintf(stderr, "%s%d", ti > tstart ? "," : "", (int)probe_toks[ti]);
            }
            fprintf(stderr, "]");
            for (size_t k = 0; k < q.options.size(); ++k) {
                fprintf(stderr, " opt[%s](n=%zu)=%.3f", q.options[k].c_str(), opt_cands[k].size(), z[k]);
            }
            fprintf(stderr, " top5=[");
            for (size_t i = 0; i < top.size(); ++i) {
                char piece[64] = {0};
                int nb = llama_token_to_piece(vocab, top[i].second, piece, sizeof(piece) - 1, 0, true);
                if (nb < 0) nb = 0;
                piece[nb] = '\0';
                fprintf(stderr, "%s(%d:'%s'=%.2f)", i ? "," : "", (int)top[i].second, piece, top[i].first);
            }
            fprintf(stderr, "]\n");
        }

        std::vector<double> probs(q.options.size(), 0.0);
        double sum_exp = 0.0;
        const double inv_t = 1.0 / static_cast<double>(std::max(0.05f, q.temperature));
        for (size_t k = 0; k < q.options.size(); ++k) {
            double scaled = std::max(-30.0, std::min(0.0, static_cast<double>(z[k] - z_max) * inv_t));
            probs[k] = std::exp(scaled);
            sum_exp += probs[k];
        }
        size_t best_k = 0;
        for (size_t k = 0; k < q.options.size(); ++k) {
            probs[k] = (sum_exp > 0.0) ? (probs[k] / sum_exp) : (1.0 / static_cast<double>(q.options.size()));
            if (probs[k] > probs[best_k]) best_k = k;
        }

        if (!first_q) ans_js << ",";
        first_q = false;
        ans_js << "\"" << json_escape(q.id) << "\":{\"valid\":true,";
        ans_js << "\"topOption\":\"" << json_escape(q.options[best_k]) << "\",";
        char pbuf[32];
        snprintf(pbuf, sizeof(pbuf), "%.5f", probs[0]);
        ans_js << "\"positiveProb\":" << pbuf << ",";
        ans_js << "\"probabilities\":{";
        for (size_t k = 0; k < q.options.size(); ++k) {
            if (k > 0) ans_js << ",";
            snprintf(pbuf, sizeof(pbuf), "%.5f", probs[k]);
            ans_js << "\"" << json_escape(q.options[k]) << "\":" << pbuf;
        }
        ans_js << "}}";
    };

    struct PreparedProbe {
        size_t q_idx = 0;
        std::vector<llama_token> toks;
    };
    std::vector<PreparedProbe> prepared;
    prepared.reserve(questions.size());
    size_t total_suffix_tokens = 0;
    for (size_t qi = 0; qi < questions.size(); ++qi) {
        std::string suffix_text = build_turn_suffix_text(vocab, questions[qi].prompt);
        std::vector<llama_token> probe_toks;
        if (!tokenize_string(vocab, suffix_text, false, true, probe_toks) || probe_toks.empty()) {
            continue;
        }
        total_suffix_tokens += probe_toks.size();
        PreparedProbe pp;
        pp.q_idx = qi;
        pp.toks = std::move(probe_toks);
        prepared.push_back(std::move(pp));
    }

    const char * env_ser = std::getenv("MILOCO_SERIAL_FASTQA");
    const bool force_serial = (env_ser != nullptr && env_ser[0] == '1');
    const uint32_t ubatch_cap = std::max<uint32_t>(1u, std::min<uint32_t>(llama_n_ubatch(g_state.ctx), llama_n_batch(g_state.ctx)));
    const uint32_t max_parallel_seqs = (!force_serial && mem != nullptr && g_state.loaded_n_seq_max >= 3u)
        ? std::min<uint32_t>(g_state.loaded_n_seq_max - 2u, 8u)
        : 0u;
    const int64_t max_ctx = static_cast<int64_t>(llama_n_ctx(g_state.ctx));
    const int64_t pinned_extra_cells = g_state.seq0_shares_pinned_prefix
        ? 0
        : static_cast<int64_t>(chat_end_pos(g_state.pinned_prefix_segments));

    struct FastQaSeqGuard {
        llama_memory_t m;
        std::vector<llama_seq_id> sids;
        void cleanup() {
            if (m) {
                for (llama_seq_id sid : sids) {
                    llama_memory_seq_rm(m, sid, -1, -1);
                }
            }
            sids.clear();
        }
        ~FastQaSeqGuard() { cleanup(); }
    };

    llama_batch_ext_ptr parallel_batch(max_parallel_seqs > 0u ? llama_batch_ext_init(g_state.ctx) : nullptr);
    bool parallel_allowed = (max_parallel_seqs > 0u && parallel_batch != nullptr);
    size_t max_parallel_probes_used = 1;
    size_t wave_total_count = 0;
    std::string serial_fallback_reason;
    if (force_serial) {
        serial_fallback_reason = "forced_serial_env";
    } else if (g_state.loaded_n_seq_max < 3u) {
        serial_fallback_reason = "single_slot_ctx";
    } else if (!parallel_batch) {
        serial_fallback_reason = "batch_alloc_failed";
    }

    size_t cursor = 0;
    while (cursor < prepared.size()) {
        size_t wave_count = 0;
        size_t wave_tokens = 0;
        if (parallel_allowed && kv_rollback_ok) {
            while (cursor + wave_count < prepared.size() && wave_count < max_parallel_seqs) {
                const size_t tlen = prepared[cursor + wave_count].toks.size();
                if (wave_tokens + tlen > ubatch_cap) {
                    if (wave_count == 0 && serial_fallback_reason.empty()) serial_fallback_reason = "ubatch_exceeded";
                    break;
                }
                if (static_cast<int64_t>(base_pos) + pinned_extra_cells + static_cast<int64_t>(wave_tokens + tlen) + 16 > max_ctx) {
                    if (wave_count == 0 && serial_fallback_reason.empty()) serial_fallback_reason = "ctx_budget_exceeded";
                    break;
                }
                wave_tokens += tlen;
                wave_count += 1;
            }
        }

        if (wave_count >= 1) {
            FastQaSeqGuard seq_guard{mem, {}};
            seq_guard.sids.reserve(wave_count);
            llama_batch_ext_clear(parallel_batch.get());
            std::vector<int32_t> last_batch_idx(wave_count, -1);
            bool batch_ok = true;

            for (size_t j = 0; j < wave_count; ++j) {
                const llama_seq_id sid = static_cast<llama_seq_id>(2 + j);
                llama_memory_seq_rm(mem, sid, -1, -1);
                llama_memory_seq_cp(mem, 0, sid, -1, -1);
                seq_guard.sids.push_back(sid);

                const auto & toks = prepared[cursor + j].toks;
                for (size_t ti = 0; ti < toks.size(); ++ti) {
                    const int32_t idx = llama_batch_ext_add_token(parallel_batch.get(), sid, toks[ti]);
                    if (idx < 0) { batch_ok = false; break; }
                    const llama_pos p = base_pos + static_cast<llama_pos>(ti);
                    llama_batch_ext_set_pos(parallel_batch.get(), idx, &p);
                    const bool is_last = (ti + 1 == toks.size());
                    llama_batch_ext_set_output_logits(parallel_batch.get(), idx, is_last);
                    if (is_last) last_batch_idx[j] = idx;
                }
                if (!batch_ok) break;
            }

            if (batch_ok && llama_process(g_state.ctx, LLAMA_PROCESS_TYPE_DECODE, parallel_batch.get()) == 0) {
                std::vector<const float *> wave_logits(wave_count, nullptr);
                bool all_logits_ok = true;
                for (size_t j = 0; j < wave_count; ++j) {
                    wave_logits[j] = (last_batch_idx[j] >= 0) ? llama_get_logits_ith(g_state.ctx, last_batch_idx[j]) : nullptr;
                    if (!wave_logits[j]) { all_logits_ok = false; break; }
                }
                if (all_logits_ok) {
                    wave_total_count += 1;
                    max_parallel_probes_used = std::max(max_parallel_probes_used, wave_count);
                    for (size_t j = 0; j < wave_count; ++j) {
                        const auto & pp = prepared[cursor + j];
                        emit_probe_json(questions[pp.q_idx], pp.toks, wave_logits[j]);
                    }
                    seq_guard.cleanup();
                    cursor += wave_count;
                    continue;
                }
            }

            seq_guard.cleanup();
            LOGW("Parallel FastQA wave (%zu probes, %zu toks) failed; falling back to serial evaluation", wave_count, wave_tokens);
            parallel_allowed = false;
            serial_fallback_reason = "parallel_decode_failed";
            if (!trim_resumable_seq(mem, 0, base_pos)) {
                kv_rollback_ok = false;
                g_state.cached_valid = false;
            }
        }

        // Serial evaluation path
        const auto & pp = prepared[cursor];
        const auto & q = questions[pp.q_idx];
        if (!kv_rollback_ok) {
            std::string retry_err;
            if (!eval_multimodal_prefix_locked(prefix_text, bitmaps, base_pos, retry_err)) {
                g_state.cached_valid = false;
                return "{\"ok\":false,\"error\":\"fallback_prefix_eval_failed\"}";
            }
            kv_rollback_ok = true;
            g_state.cached_base_pos = base_pos;
            g_state.cached_valid = true;
        }

        llama_pos probe_end = base_pos;
        if (!eval_tokens_chunked(g_state.ctx, pp.toks, base_pos, true, probe_end)) {
            g_state.cached_valid = false;
            return "{\"ok\":false,\"error\":\"probe_eval_failed\"}";
        }

        const float * logits = llama_get_logits_ith(g_state.ctx, -1);
        if (!logits) {
            g_state.cached_valid = false;
            return "{\"ok\":false,\"error\":\"probe_logits_null\"}";
        }

        wave_total_count += 1;
        emit_probe_json(q, pp.toks, logits);

        if (!trim_resumable_seq(mem, 0, base_pos)) {
            kv_rollback_ok = false;
            g_state.cached_valid = false;
        }
        cursor += 1;
    }
    ans_js << "}";

    auto t_qa_end = std::chrono::steady_clock::now();
    long fast_qa_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_qa_end - t_qa_start).count();
    g_state.last_jev_forward_ms = prefill_ms + fast_qa_ms;

    std::ostringstream out;
    out << "{";
    out << "\"ok\":true,";
    out << "\"cacheEpochId\":" << g_state.cache_epoch_id << ",";
    out << "\"basePos\":" << base_pos << ",";
    out << "\"kvRollbackOk\":" << (kv_rollback_ok ? "true" : "false") << ",";
    out << "\"mediaCount\":" << bitmaps.size() << ",";
    out << "\"prefillMs\":" << prefill_ms << ",";
    out << "\"fastQaMs\":" << fast_qa_ms << ",";
    out << "\"parallelProbesMax\":" << max_parallel_probes_used << ",";
    out << "\"waves\":" << wave_total_count << ",";
    out << "\"totalSuffixTokens\":" << total_suffix_tokens << ",";
    out << "\"serialFallbackReason\":\"" << json_escape(serial_fallback_reason) << "\",";
    out << "\"accelerator\":\"" << json_escape(g_state.active_accelerator) << "\",";
    out << "\"answers\":" << ans_js.str();
    out << "}";
    return out.str();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeEvaluateFastQaJson(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jSystemPrompt,
    jstring jContextText,
    jobjectArray jImageJpegs,
    jbyteArray jAudioPcm16k,
    jstring jQuestionsJson,
    jboolean jThrottled
) {
    ScopedLiveWaiter live_waiter;
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"model_not_loaded\"}");
    }

    std::string sys_prompt = jstring_to_std(env, jSystemPrompt);
    std::string ctx_text = jstring_to_std(env, jContextText);
    std::string q_json = jstring_to_std(env, jQuestionsJson);

    std::vector<FastQaQuestion> questions;
    MiniJsonParser parser{q_json, 0};
    if (!parser.parse_questions(questions)) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"invalid_questions_json\"}");
    }

    configure_threads_locked(jThrottled == JNI_TRUE, true);

    BitmapListGuard bitmaps;
    std::string media_err;
    if (!extract_media_bitmaps(env, jImageJpegs, jAudioPcm16k, bitmaps, media_err)) {
        std::string res = "{\"ok\":false,\"error\":\"" + json_escape(media_err) + "\"}";
        return std_to_jstring(env, res);
    }

    const char * marker = g_state.mtmd_ctx ? mtmd_get_marker(g_state.mtmd_ctx) : mtmd_default_marker();
    std::string prefix_text = build_context_prefix_text(sys_prompt, ctx_text, bitmaps.items.size(), marker);
    std::string res = evaluate_fastqa_prefix_locked(prefix_text, bitmaps.items, questions);
    return std_to_jstring(env, res);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeEvaluateFastQaOrderedJson(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jSystemPrompt,
    jstring jContextText,
    jintArray jMediaTypes,
    jobjectArray jMediaLabels,
    jobjectArray jMediaPayloads,
    jstring jQuestionsJson,
    jboolean jThrottled
) {
    ScopedLiveWaiter live_waiter;
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"model_not_loaded\"}");
    }

    std::string sys_prompt = jstring_to_std(env, jSystemPrompt);
    std::string ctx_text = jstring_to_std(env, jContextText);
    std::string q_json = jstring_to_std(env, jQuestionsJson);

    std::vector<FastQaQuestion> questions;
    MiniJsonParser parser{q_json, 0};
    if (!parser.parse_questions(questions)) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"invalid_questions_json\"}");
    }

    std::vector<std::string> media_labels;
    if (jMediaLabels != nullptr) {
        const jsize n_labels = env->GetArrayLength(jMediaLabels);
        media_labels.reserve(static_cast<size_t>(n_labels));
        for (jsize i = 0; i < n_labels; ++i) {
            auto js = static_cast<jstring>(env->GetObjectArrayElement(jMediaLabels, i));
            media_labels.push_back(js ? jstring_to_std(env, js) : std::string());
            if (js) env->DeleteLocalRef(js);
        }
    }

    configure_threads_locked(jThrottled == JNI_TRUE, true);

    BitmapListGuard bitmaps;
    std::string media_err;
    if (!extract_ordered_fastqa_bitmaps(env, jMediaTypes, jMediaPayloads, bitmaps, media_err)) {
        std::string res = "{\"ok\":false,\"error\":\"" + json_escape(media_err) + "\"}";
        return std_to_jstring(env, res);
    }
    if (media_labels.size() != bitmaps.items.size()) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"ordered_media_label_count_mismatch\"}");
    }

    const char * marker = g_state.mtmd_ctx ? mtmd_get_marker(g_state.mtmd_ctx) : mtmd_default_marker();
    std::string prefix_text = build_ordered_context_prefix_text(sys_prompt, ctx_text, media_labels, marker);
    std::string res = evaluate_fastqa_prefix_locked(prefix_text, bitmaps.items, questions);
    return std_to_jstring(env, res);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeCompleteFromCachedJson(
    JNIEnv * env,
    jobject /* thiz */,
    jlong jExpectedCacheEpochId,
    jstring jContinuationPrompt,
    jint jMaxTokens,
    jboolean jUseMtp,
    jboolean jThrottled
) {
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"model_not_loaded\"}");
    }
    if (!g_state.cached_valid || g_state.cache_epoch_id != static_cast<int64_t>(jExpectedCacheEpochId)) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"cache_epoch_mismatch\"}");
    }

    std::string cont_prompt = jstring_to_std(env, jContinuationPrompt);
    configure_threads_locked(jThrottled == JNI_TRUE, true);

    llama_memory_t mem = llama_get_memory(g_state.ctx);
    llama_pos base_pos = g_state.cached_base_pos;
    if (!trim_resumable_seq(mem, 0, base_pos)) {
        g_state.cached_valid = false;
        return env->NewStringUTF("{\"ok\":false,\"error\":\"kv_rollback_failed\"}");
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    std::string suffix_text = build_turn_suffix_text(vocab, cont_prompt);
    std::vector<llama_token> cont_toks;
    if (!tokenize_string(vocab, suffix_text, false, true, cont_toks) || cont_toks.empty()) {
        g_state.cached_valid = false;
        return env->NewStringUTF("{\"ok\":false,\"error\":\"cont_tokenize_failed\"}");
    }

    // Explicitly evaluate continuation prefix so `llama_get_logits_ith(ctx, -1)` & `h_nextn`
    // reflect token 0 of the reply rather than any prior FastQA probe!
    const auto prefill_start = std::chrono::steady_clock::now();
    llama_pos gen_start_pos = base_pos;
    if (!eval_tokens_chunked(g_state.ctx, cont_toks, base_pos, true, gen_start_pos)) {
        g_state.cached_valid = false;
        return env->NewStringUTF("{\"ok\":false,\"error\":\"cont_eval_failed\"}");
    }

    const auto prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - prefill_start).count();
    int max_gen = std::max(1, std::min(512, static_cast<int>(jMaxTokens)));
    GenerationOutcome res = run_greedy_generation_locked(gen_start_pos, max_gen, jUseMtp == JNI_TRUE);
    g_state.cached_valid = false;
    if (!res.kv_consistent) {
        clear_seq0_only_locked();
        return env->NewStringUTF("{\"ok\":false,\"error\":\"kv_decode_failed\"}");
    }

    char fbuf[32], tbuf[32];
    snprintf(fbuf, sizeof(fbuf), "%.5f", res.first_token_logit);
    snprintf(tbuf, sizeof(tbuf), "%.1f", res.toks_per_sec);

    std::ostringstream js;
    js << "{";
    js << "\"ok\":true,";
    js << "\"text\":\"" << json_escape(res.text) << "\",";
    js << "\"generatedTokens\":" << res.generated_tokens << ",";
    js << "\"promptTokens\":" << gen_start_pos << ",";
    js << "\"cachedPromptTokens\":" << base_pos << ",";
    js << "\"prefillMs\":" << prefill_ms << ",";
    js << "\"decodeMs\":" << res.decode_ms << ",";
    js << "\"toksPerSec\":" << tbuf << ",";
    js << "\"firstTokenId\":" << res.first_token_id << ",";
    js << "\"firstTokenLogit\":" << fbuf << ",";
    js << "\"usedMtp\":" << (res.used_mtp ? "true" : "false") << ",";
    js << "\"mtpDrafted\":" << res.mtp_drafted << ",";
    js << "\"mtpAccepted\":" << res.mtp_accepted;
    js << "}";
    return std_to_jstring(env, js.str());
}

// Deterministic verification probe: evaluates the exact same ContextBundle + continuation prefix
// cold from scratch (empty KV) and returns firstTokenId & firstTokenLogit so tests can verify
// Shared-KV rollback continuation matches cold-start logits bit-for-bit (< 1e-3).
extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeProbeColdFirstTokenJson(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jSystemPrompt,
    jstring jContextText,
    jobjectArray jImageJpegs,
    jbyteArray jAudioPcm16k,
    jstring jContinuationPrompt
) {
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"model_not_loaded\"}");
    }
    configure_threads_locked(false, true);

    BitmapListGuard bitmaps;
    std::string media_err;
    if (!extract_media_bitmaps(env, jImageJpegs, jAudioPcm16k, bitmaps, media_err)) {
        std::string res = "{\"ok\":false,\"error\":\"" + json_escape(media_err) + "\"}";
        return std_to_jstring(env, res);
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    const char * marker = g_state.mtmd_ctx ? mtmd_get_marker(g_state.mtmd_ctx) : mtmd_default_marker();
    std::string prefix_text = build_context_prefix_text(
        jstring_to_std(env, jSystemPrompt),
        jstring_to_std(env, jContextText),
        bitmaps.items.size(),
        marker
    );
    llama_pos base_pos = 0;
    std::string eval_err;
    if (!eval_multimodal_prefix_locked(prefix_text, bitmaps.items, base_pos, eval_err)) {
        std::string res = "{\"ok\":false,\"error\":\"" + json_escape(eval_err) + "\"}";
        return std_to_jstring(env, res);
    }

    std::string suffix_text = build_turn_suffix_text(vocab, jstring_to_std(env, jContinuationPrompt));
    std::vector<llama_token> cont_toks;
    if (!tokenize_string(vocab, suffix_text, false, true, cont_toks) || cont_toks.empty()) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"cont_tokenize_failed\"}");
    }
    llama_pos end_pos = base_pos;
    if (!eval_tokens_chunked(g_state.ctx, cont_toks, base_pos, true, end_pos)) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"cont_eval_failed\"}");
    }

    const float * logits = llama_get_logits_ith(g_state.ctx, -1);
    if (!logits) return env->NewStringUTF("{\"ok\":false,\"error\":\"logits_null\"}");
    float max_logit = 0.0f;
    llama_token best_id = greedy_argmax_token(logits, llama_vocab_n_tokens(vocab), &max_logit);
    g_state.cached_valid = false;

    char fbuf[32];
    snprintf(fbuf, sizeof(fbuf), "%.5f", max_logit);
    std::ostringstream js;
    js << "{\"ok\":true,\"firstTokenId\":" << best_id << ",\"firstTokenLogit\":" << fbuf << "}";
    return std_to_jstring(env, js.str());
}

struct ChunksGuard {
    mtmd_input_chunks * ptr = nullptr;
    ~ChunksGuard() {
        if (ptr) mtmd_input_chunks_free(ptr);
    }
};

namespace {

struct OrderedMedia {
    ChatSegmentType type;
    std::string sha256;
    mtmd::input_chunks_ptr chunks;
};

template<typename T>
struct ArrayElementRef {
    JNIEnv * env;
    T value;
    ArrayElementRef(JNIEnv * env, jobjectArray array, jsize i)
        : env(env), value(static_cast<T>(env->GetObjectArrayElement(array, i))) {}
    ~ArrayElementRef() { if (value) env->DeleteLocalRef(value); }
    ArrayElementRef(const ArrayElementRef &) = delete;
    ArrayElementRef & operator=(const ArrayElementRef &) = delete;
};

// Hashes are SHA-256 of the exact wire payload, computed by the Kotlin formatter.
// A hit needs only this identity and the stored llama positions, even for long PCM.
static bool read_ordered_media(JNIEnv * env, jobjectArray payloads, jintArray types, jobjectArray hashes,
                               std::vector<OrderedMedia> & media) {
    const jsize count = payloads ? env->GetArrayLength(payloads) : 0;
    const jsize type_count = types ? env->GetArrayLength(types) : 0;
    const jsize hash_count = hashes ? env->GetArrayLength(hashes) : 0;
    if (type_count != count || hash_count != count) {
        LOGW("LocalChatMMOrdered rejected: payloads=%d types=%d hashes=%d", count, type_count, hash_count);
        return false;
    }
    if (count == 0) return true;
    if (!g_state.mtmd_ctx) return false;

    std::vector<jint> media_types(static_cast<size_t>(count));
    env->GetIntArrayRegion(types, 0, count, media_types.data());
    if (env->ExceptionCheck()) return false;
    for (jsize i = 0; i < count; ++i) {
        const auto type = static_cast<ChatSegmentType>(media_types[i]);
        if (type != ChatSegmentType::JPEG && type != ChatSegmentType::PCM16) return false;
        ArrayElementRef<jbyteArray> payload(env, payloads, i);
        if (!payload.value || env->ExceptionCheck()) return false;
        const jsize length = env->GetArrayLength(payload.value);
        if (type == ChatSegmentType::PCM16) {
            if (!g_state.mtmd_supports_audio || length < 2 || length % 2 != 0) return false;
        } else {
            if (!g_state.mtmd_supports_vision || length < 3) return false;
            unsigned char header[3];
            env->GetByteArrayRegion(payload.value, 0, 3, reinterpret_cast<jbyte *>(header));
            if (env->ExceptionCheck() || header[0] != 0xff || header[1] != 0xd8 || header[2] != 0xff) return false;
        }
        ArrayElementRef<jstring> hash(env, hashes, i);
        if (!hash.value || env->ExceptionCheck() || env->GetStringLength(hash.value) != 64) return false;
        std::string digest = jstring_to_std(env, hash.value);
        if (env->ExceptionCheck() || digest.size() != 64) return false;
        for (char & c : digest) {
            if (c >= 'A' && c <= 'F') c += 'a' - 'A';
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        media.push_back({type, std::move(digest), nullptr});
    }
    return true;
}

static bool prepare_ordered_media(JNIEnv * env, jobjectArray payloads, size_t index, OrderedMedia & item,
                                  const std::string & marker, bool add_special) {
    if (item.chunks) return true;
    ArrayElementRef<jbyteArray> payload(env, payloads, static_cast<jsize>(index));
    if (!payload.value || env->ExceptionCheck()) return false;
    const jsize length = env->GetArrayLength(payload.value);
    std::vector<uint8_t> bytes(static_cast<size_t>(length));
    env->GetByteArrayRegion(payload.value, 0, length, reinterpret_cast<jbyte *>(bytes.data()));
    if (env->ExceptionCheck()) return false;
    mtmd::bitmap_ptr bitmap;
    if (item.type == ChatSegmentType::JPEG) {
        const auto decoded = mtmd_helper_bitmap_init_from_buf(g_state.mtmd_ctx, bytes.data(), bytes.size(),
                                                              false, mtmd_helper_init_opt_default());
        bitmap.reset(decoded.bitmap);
        if (decoded.video_ctx) {
            bitmap.reset();
            mtmd_helper_video_free(decoded.video_ctx);
            return false;
        }
    } else {
        std::vector<float> samples(bytes.size() / 2);
        for (size_t i = 0; i < samples.size(); ++i) {
            const int bits = bytes[2*i] | (static_cast<int>(bytes[2*i + 1]) << 8);
            samples[i] = static_cast<float>(bits >= 32768 ? bits - 65536 : bits) / 32768.0f;
        }
        ensure_audio_trailing_silence(samples);
        bitmap.reset(mtmd_bitmap_init_from_audio(samples.size(), samples.data()));
    }
    if (!bitmap) return false;
    mtmd_bitmap_set_id(bitmap.get(), item.sha256.c_str());
    const mtmd_bitmap * input = bitmap.get();
    const mtmd_input_text text{marker.data(), marker.size(), add_special, true};
    mtmd::input_chunks_ptr chunks(mtmd_input_chunks_init());
    if (!chunks || mtmd_tokenize(g_state.mtmd_ctx, chunks.get(), &text, &input, 1) != 0 ||
        mtmd_input_chunks_size(chunks.get()) == 0) return false;
    item.chunks = std::move(chunks);
    return true;
}

// Keep each media marker atomic. A boundary inside an ordinary token pins only the
// complete tokens preceding it, preserving the exact tokenization of the full text run.
static bool split_ordered_prompt(const std::string & prompt, const std::string & marker,
                                 const std::vector<OrderedMedia> & media, jint pin_bytes,
                                 ChatSegments & segments, size_t & pin_segments) {
    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    size_t boundary = std::min(prompt.size(), static_cast<size_t>(std::max(0, pin_bytes)));
    while (boundary > 0 && boundary < prompt.size() && (static_cast<uint8_t>(prompt[boundary]) & 0xc0) == 0x80) {
        --boundary;
    }
    size_t cursor = 0;
    size_t media_index = 0;
    while (cursor < prompt.size()) {
        const size_t found = prompt.find(marker, cursor);
        const size_t end = found == std::string::npos ? prompt.size() : found;
        if (end > cursor) {
            std::vector<llama_token> tokens;
            const bool add_special = segments.empty();
            if (!tokenize_string(vocab, prompt.substr(cursor, end - cursor), add_special, true, tokens)) return false;
            if (boundary > cursor && boundary < end) {
                std::vector<llama_token> prefix;
                if (!tokenize_string(vocab, prompt.substr(cursor, boundary - cursor), add_special, true, prefix)) return false;
                const auto match = std::mismatch(tokens.begin(), tokens.end(), prefix.begin(), prefix.end());
                if (match.first != tokens.begin()) {
                    segments.push_back({ChatSegmentType::TEXT, {tokens.begin(), match.first}, {}});
                    tokens.erase(tokens.begin(), match.first);
                }
                pin_segments = segments.size();
            }
            if (!tokens.empty()) segments.push_back({ChatSegmentType::TEXT, std::move(tokens), {}});
            if (end <= boundary) pin_segments = segments.size();
        }
        if (found == std::string::npos) break;
        if (media_index >= media.size()) {
            LOGW("LocalChatMMOrdered rejected: marker %zu exceeds %zu media payloads", media_index + 1, media.size());
            return false;
        }
        const auto & item = media[media_index++];
        segments.push_back({item.type, {}, item.sha256});
        cursor = end + marker.size();
        if (cursor <= boundary) pin_segments = segments.size();
    }
    if (media_index != media.size()) {
        LOGW("LocalChatMMOrdered rejected: markers=%zu payloads=%zu", media_index, media.size());
        return false;
    }
    return !segments.empty();
}

// Text runs can have different boundaries across calls (the pin moved, or generation
// became part of the next prompt). Compare their token streams, stopping exactly at
// the first different token or media item. A media hit also recovers its actual span.
static llama_pos ordered_common_prefix(ChatSegments & request, const ChatSegments & cached) {
    size_t ci = 0, offset = 0;
    llama_pos pos = 0;
    for (auto & segment : request) {
        if (ci == cached.size()) break;
        if (segment.type != ChatSegmentType::TEXT) {
            const auto & old = cached[ci];
            if (segment.type != old.type || segment.media_sha256 != old.media_sha256 ||
                old.start_pos != pos || old.end_pos <= pos) break;
            segment.start_pos = old.start_pos;
            segment.end_pos = old.end_pos;
            pos = old.end_pos;
            ++ci;
            continue;
        }
        size_t i = 0;
        while (i < segment.tokens.size()) {
            if (ci == cached.size() || cached[ci].type != ChatSegmentType::TEXT) return pos;
            const auto & old = cached[ci].tokens;
            const size_t count = std::min(segment.tokens.size() - i, old.size() - offset);
            const auto begin = segment.tokens.begin() + i;
            const auto mismatch = std::mismatch(begin, begin + count, old.begin() + offset);
            pos += static_cast<llama_pos>(mismatch.first - begin);
            if (mismatch.first != begin + count) return pos;
            i += count;
            offset += count;
            if (offset == old.size()) { ++ci; offset = 0; }
        }
    }
    return pos;
}

static std::vector<llama_token> leading_chat_tokens(const ChatSegments & segments) {
    std::vector<llama_token> result;
    for (const auto & segment : segments) {
        if (segment.type != ChatSegmentType::TEXT) break;
        result.insert(result.end(), segment.tokens.begin(), segment.tokens.end());
    }
    return result;
}

static bool measure_ordered_prompt(JNIEnv * env, jobjectArray payloads, const std::string & marker,
                                   std::vector<OrderedMedia> & media, ChatSegments & segments, int max_prompt) {
    llama_pos pos = 0;
    size_t index = 0;
    for (auto & segment : segments) {
        int64_t width = static_cast<int64_t>(segment.tokens.size());
        if (segment.type != ChatSegmentType::TEXT) {
            auto & item = media[index];
            width = segment.end_pos - segment.start_pos;
            if (width == 0) {
                if (!prepare_ordered_media(env, payloads, index, item, marker, pos == 0)) return false;
                for (size_t c = 0; c < mtmd_input_chunks_size(item.chunks.get()); ++c) {
                    width += mtmd_input_chunk_get_n_pos(mtmd_input_chunks_get(item.chunks.get(), c));
                }
            }
            ++index;
        }
        if (width <= 0 || pos + width > max_prompt) return false;
        segment.start_pos = pos;
        pos += static_cast<llama_pos>(width);
        segment.end_pos = pos;
    }
    return true;
}

static jstring complete_ordered_chat_locked(JNIEnv * env, const std::string & prompt, jobjectArray payloads,
                                            std::vector<OrderedMedia> & media, jint pin_bytes, bool throttled,
                                            jint requested_max_tokens, bool is_background) {
    ScopedBackgroundCall bg_guard(is_background);
    if (is_background) pin_bytes = -1;
    if (should_abort_background()) return nullptr;
    llama_memory_t mem = llama_get_memory(g_state.ctx);
    if (!mem || prompt.empty() || prompt.size() > INT32_MAX - 16) return nullptr;
    if (pin_bytes < -1) pin_bytes = 0;
    const auto prefill_start = std::chrono::steady_clock::now();
    const char * marker_value = g_state.mtmd_ctx ? mtmd_get_marker(g_state.mtmd_ctx) : mtmd_default_marker();
    if (!marker_value || !marker_value[0]) return nullptr;
    const std::string marker(marker_value);
    ChatSegments segments;
    size_t pin_segments = 0;
    if (!split_ordered_prompt(prompt, marker, media, pin_bytes, segments, pin_segments)) return nullptr;

    const llama_pos old_active = chat_end_pos(g_state.active_seq0_segments);
    const llama_pos old_pin = chat_end_pos(g_state.pinned_prefix_segments);
    const llama_pos match0 = g_state.seq0_is_chat ? ordered_common_prefix(segments, g_state.active_seq0_segments) : 0;
    const llama_pos match1 = ordered_common_prefix(segments, g_state.pinned_prefix_segments);
    const int max_ctx = static_cast<int>(llama_n_ctx(g_state.ctx));
    const int default_max_gen = max_ctx >= 16384 ? 1280 : 512;
    const int upper_max_gen = max_ctx >= 16384 ? 4096 : 1024;
    const int desired_max_gen = (requested_max_tokens > 0)
        ? std::max(16, std::min(upper_max_gen, static_cast<int>(requested_max_tokens)))
        : default_max_gen;
    // Never shrink usable prompt capacity below the legacy 512-token reserve when callers request
    // larger maxTokens on smaller (e.g. 8K) contexts; clamp effective decode budget to remaining room!
    const int min_decode_reserve = std::min(desired_max_gen, 512);
    if (!measure_ordered_prompt(env, payloads, marker, media, segments, max_ctx - min_decode_reserve - 16)) {
        LOGW("LocalChatMMOrdered rejected: media preprocessing or prompt budget (n_ctx=%d reserve=%d)", max_ctx, min_decode_reserve);
        return nullptr;
    }
    const llama_pos prompt_pos = chat_end_pos(segments);
    const int max_gen = std::min(desired_max_gen, std::max(16, max_ctx - static_cast<int>(prompt_pos) - 16));
    const llama_pos pin_pos = pin_segments ? segments[pin_segments - 1].end_pos : 0;
    const bool think = g_state.is_gemma4_model && prompt.find("<|think|>") < 64;
    const bool room_for_both = static_cast<int64_t>(prompt_pos) + old_pin + max_gen + 64 < max_ctx;
    const llama_pos n_swa = g_state.is_gemma4_model ? 512 : 0;
    const bool pin_usable = can_resume_chat_seq(mem, 1, old_pin, old_pin, n_swa);
    const bool preserve_nothink = think && pin_usable && !g_state.pinned_prefix_is_think && room_for_both;
    const bool same_pin = pin_pos == old_pin && (pin_pos == 0 ||
        (pin_usable && match1 >= pin_pos && think == g_state.pinned_prefix_is_think));
    // Reserve seq_id=1 exclusively for high-frequency non-think (fast) prefixes:
    // never pin a <|think|> turn into seq_id=1 even when seq_id=1 is currently empty.
    const bool change_pin = !think && pin_bytes >= 0 && g_state.loaded_n_seq_max >= 2 && !preserve_nothink && !same_pin;
    const bool can_trim_pin = change_pin && match1 >= pin_pos && can_resume_chat_seq(mem, 1, pin_pos, old_pin, n_swa);

    // The last token supplies fresh logits. A projector chunk must be replayed as a
    // unit if the entire request ends in media and that item supplied the last logits.
    const auto & last = segments.back();
    const llama_pos limit = last.type == ChatSegmentType::TEXT ? prompt_pos - 1 : last.start_pos;
    auto reusable = [&](llama_seq_id seq, llama_pos match, llama_pos stored_end) {
        const llama_pos pos = std::min(match, limit);
        if (!can_resume_chat_seq(mem, seq, pos, stored_end, n_swa)) return llama_pos{0};
        // A new, shorter pin also needs its own complete SWA window. An existing
        // pinned window can be trimmed independently while seq0 keeps its longer match.
        if (change_pin && pin_pos > 0 && pin_pos < pos && !can_trim_pin &&
            !can_resume_chat_seq(mem, seq, pin_pos, stored_end, n_swa)) return llama_pos{0};
        return pos;
    };
    const llama_pos common0 = reusable(0, match0, old_active);
    const llama_pos common1 = reusable(1, match1, old_pin);
    bool use_live = common0 > 0 && common0 >= common1;
    llama_pos cached_pos = use_live ? common0 : common1;

    // Preprocess misses before touching either KV sequence. Historical media hits
    // keep only their positions and digest throughout this request.
    size_t index = 0;
    for (const auto & segment : segments) {
        if (segment.type == ChatSegmentType::TEXT) continue;
        if (segment.end_pos > cached_pos &&
            !prepare_ordered_media(env, payloads, index, media[index], marker, segment.start_pos == 0)) return nullptr;
        ++index;
    }
    configure_threads_locked(throttled, true);
    if (use_live && cached_pos < old_active && !llama_memory_seq_rm(mem, 0, cached_pos, -1)) {
        use_live = false;
        cached_pos = common1;
    }
    bool shares_pin = use_live && g_state.seq0_shares_pinned_prefix && cached_pos >= old_pin;
    if (!use_live) {
        clear_seq0_only_locked();
        if (cached_pos > 0) {
            llama_memory_seq_cp(mem, 1, 0, 0, cached_pos);
            shares_pin = cached_pos == old_pin;
        }
    }
    forget_seq0_locked();
    g_state.seq0_shares_pinned_prefix = shares_pin;

    const bool evict_pin_for_room = !room_for_both && !shares_pin && old_pin > 0 &&
        ((change_pin && !can_trim_pin) || think);
    if (evict_pin_for_room) {
        llama_memory_seq_rm(mem, 1, -1, -1);
        forget_pin_locked();
    }
    auto publish_pin = [&]() {
        if (!change_pin) return true;
        if (can_trim_pin && cached_pos > pin_pos && !can_resume_chat_seq(mem, 0, pin_pos, cached_pos, n_swa)) {
            if (!llama_memory_seq_rm(mem, 1, pin_pos, -1)) {
                llama_memory_seq_rm(mem, 1, -1, -1);
                forget_pin_locked();
                return false;
            }
        } else {
            llama_memory_seq_rm(mem, 1, -1, -1);
            if (pin_pos > 0) llama_memory_seq_cp(mem, 0, 1, 0, pin_pos);
            g_state.seq0_shares_pinned_prefix = pin_pos > 0;
        }
        g_state.pinned_prefix_segments.assign(segments.begin(), segments.begin() + pin_segments);
        g_state.pinned_chat_prefix_toks = leading_chat_tokens(g_state.pinned_prefix_segments);
        g_state.pinned_prefix_is_think = pin_pos > 0 && think;
        return true;
    };
    llama_pos pos = cached_pos;
    bool ok = pin_pos > pos || publish_pin();
    int reused_media = 0, audio = 0, prefix_audio = 0;
    index = 0;
    for (const auto & segment : segments) {
        if (!ok || should_abort_background()) {
            ok = false;
            break;
        }
        const bool want_logits = segment.end_pos == prompt_pos;
        if (segment.type == ChatSegmentType::TEXT) {
            if (pos >= segment.end_pos) continue;
            const auto offset = pos - segment.start_pos;
            ok = eval_tokens_chunked(g_state.ctx, segment.tokens.data() + offset, segment.end_pos - pos, pos, want_logits, pos);
        } else {
            const size_t media_index = index++;
            if (segment.type == ChatSegmentType::PCM16) {
                ++audio;
                if (segment.end_pos <= pin_pos) ++prefix_audio;
            }
            if (pos >= segment.end_pos) { ++reused_media; continue; }
            auto & item = media[media_index];
            // On a backend that rejects a partial seq0 removal, the fallback may
            // have a shorter match than the one used for the pre-mutation preparation.
            ok = pos == segment.start_pos && prepare_ordered_media(env, payloads, media_index, item, marker, pos == 0);
            if (ok && want_logits) {
                const size_t last_chunk = mtmd_input_chunks_size(item.chunks.get()) - 1;
                ok = mtmd_input_chunk_get_type(mtmd_input_chunks_get(item.chunks.get(), last_chunk)) == MTMD_INPUT_CHUNK_TYPE_TEXT;
            }
            if (ok) {
                ok = mtmd_helper_eval_chunks(g_state.mtmd_ctx, g_state.ctx, item.chunks.get(), pos, 0,
                                             static_cast<int32_t>(llama_n_batch(g_state.ctx)), want_logits, &pos) == 0;
            }
            item.chunks.reset();
        }
        ok = ok && pos == segment.end_pos;
        if (ok && pos == pin_pos) ok = publish_pin();
    }
    if (!ok || pos != prompt_pos) {
        clear_seq0_only_locked();
        return nullptr;
    }

    const auto prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - prefill_start).count();
    GenerationOutcome result = run_greedy_generation_locked(pos, max_gen, true);
    if (!result.kv_consistent) {
        clear_seq0_only_locked();
        return nullptr;
    }
    if (is_background) {
        // Atomically scrub ephemeral background KV (Dreaming/Digest) from seq_id = 0 under g_state.mu
        // while keeping pinned live session prefix (seq_id = 1) hot and never racing with preempting FastQA!
        clear_seq0_only_locked();
    } else {
        if (!result.committed_kv_tokens.empty()) {
            const auto end = pos + static_cast<llama_pos>(result.committed_kv_tokens.size());
            segments.push_back({ChatSegmentType::TEXT, std::move(result.committed_kv_tokens), {}, pos, end});
        }
        g_state.active_seq0_segments = std::move(segments);
        g_state.active_chat_kv_toks = leading_chat_tokens(g_state.active_seq0_segments);
        g_state.seq0_is_chat = true;
    }
    g_state.last_chat_prompt_tokens = prompt_pos;
    g_state.last_chat_cached_tokens = cached_pos;
    g_state.last_chat_cache_source_seq = cached_pos > 0 ? (use_live ? 0 : 1) : -1;
    g_state.last_chat_prefix_audio = prefix_audio;
    g_state.last_chat_reused_media = reused_media;
    g_state.last_chat_prefill_ms = prefill_ms;
    g_state.last_chat_decode_ms = result.decode_ms;
    g_state.last_chat_generated_tokens = result.generated_tokens;
    LOGI(ORDERED_CHAT_LOG_PREFIX "LocalChatMMOrdered done: mode=%s imgs=%d audio=%d prefix_audio=%d reused_media=%d n_ctx=%d kv=%s prompt_pos=%d cached_pos=%d new_pos=%d pin_pos=%d(%s) prefill=%lldms decode=%lldms gen=%d tps=%.1f mtp=%d/%d",
         think ? "think" : "fast", static_cast<int>(media.size()) - audio, audio, prefix_audio, reused_media, max_ctx,
         g_state.kv_cache_type.c_str(), prompt_pos, cached_pos, prompt_pos - cached_pos, chat_end_pos(g_state.pinned_prefix_segments),
         g_state.pinned_prefix_is_think ? "think" : "fast", static_cast<long long>(prefill_ms), static_cast<long long>(result.decode_ms),
         result.generated_tokens, result.toks_per_sec, result.mtp_accepted, result.mtp_drafted);
    // Valid post-tool completion can finish immediately with empty text (kv_consistent == true); return "" rather than nullptr.
    return std_to_jstring(env, result.text);
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeRequestBackgroundCancel(
    JNIEnv *, jobject, jboolean jCancel
) {
    // Lock-free atomic preemption flag: interrupts an active background digest even while it holds g_state.mu!
    g_cancel_background_requested.store(jCancel == JNI_TRUE, std::memory_order_release);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeCompleteLocalMultimodalOrdered(
    JNIEnv * env, jobject, jstring jFormattedPrompt, jobjectArray jMediaPayloads, jintArray jMediaTypes,
    jobjectArray jMediaHashes, jint jPinPrefixUtf8Bytes, jboolean jThrottled, jint jMaxTokens,
    jboolean jIsBackground
) {
    const bool is_bg = (jIsBackground == JNI_TRUE);
    std::unique_ptr<ScopedLiveWaiter> live_waiter;
    if (!is_bg) live_waiter = std::make_unique<ScopedLiveWaiter>();
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx || !jFormattedPrompt) return nullptr;
    try {
        std::string prompt = jstring_to_std(env, jFormattedPrompt);
        if (env->ExceptionCheck()) return nullptr;
        std::vector<OrderedMedia> media;
        if (!read_ordered_media(env, jMediaPayloads, jMediaTypes, jMediaHashes, media)) return nullptr;
        return complete_ordered_chat_locked(
            env, prompt, jMediaPayloads, media, jPinPrefixUtf8Bytes, jThrottled == JNI_TRUE, jMaxTokens, is_bg
        );
    } catch (...) {
        // An allocation may have failed between a native KV mutation and updating its metadata.
        clear_all_kv_locked();
        LOGW("LocalChatMMOrdered failed while preparing native buffers");
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeClearChatKvCache(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_state.mu);
    clear_all_kv_locked();
    g_state.last_chat_prompt_tokens = -1;
    g_state.last_chat_cached_tokens = -1;
    g_state.last_chat_reused_media = 0;
    g_state.last_chat_prefix_audio = 0;
    g_state.last_chat_prefill_ms = -1;
    g_state.last_chat_decode_ms = -1;
    g_state.last_chat_generated_tokens = -1;
    g_state.last_chat_cache_source_seq = -1;
}

static std::string complete_local_multimodal_locked(
    const std::string & prompt_in,
    const std::vector<mtmd_bitmap *> & bitmaps,
    int n_images,
    int n_audio,
    bool throttled
) {
    if (!g_state.model || !g_state.ctx || !g_state.mtmd_ctx || prompt_in.empty() || bitmaps.empty()) {
        return {};
    }
    if (n_images > 0 && !g_state.mtmd_supports_vision) {
        LOGW("LocalChatMM rejected: images provided (%d) but mmproj vision is not ready", n_images);
        return {};
    }
    if (n_audio > 0 && !g_state.mtmd_supports_audio) {
        LOGW("LocalChatMM rejected: audio provided (%d) but mmproj audio is not ready", n_audio);
        return {};
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    const char * marker = mtmd_get_marker(g_state.mtmd_ctx);
    const std::string marker_str = (marker && marker[0]) ? std::string(marker) : std::string(mtmd_default_marker());

    // Pre-mutation validation: count exact media markers and locate the first one BEFORE touching KV!
    size_t marker_count = 0;
    size_t first_media_pos = std::string::npos;
    size_t search_pos = 0;
    while (true) {
        size_t found = prompt_in.find(marker_str, search_pos);
        if (found == std::string::npos) break;
        if (first_media_pos == std::string::npos) first_media_pos = found;
        ++marker_count;
        search_pos = found + marker_str.size();
    }
    if (marker_count != bitmaps.size()) {
        LOGW("LocalChatMM rejected: marker_count=%zu != bitmaps=%zu", marker_count, bitmaps.size());
        return {};
    }

    const int32_t max_ctx = static_cast<int32_t>(llama_n_ctx(g_state.ctx));
    const int32_t max_gen = (max_ctx >= 16384) ? 1280 : 512;

    // Split pure-text prefix (up to the last user turn marker, strictly before the first media marker)
    // from the multimodal suffix so Layer 1+2+3a pinned in seq_id = 1 is restored with 0ms zero-copy!
    const std::string user_marker = g_state.is_gemma4_model ? "<|turn>user\n" : "<|im_start|>user\n";
    size_t split_pos = prompt_in.rfind(user_marker);
    if (split_pos == std::string::npos || split_pos == 0 || split_pos >= first_media_pos) {
        split_pos = 0;
    }

    std::string prefix_str = (split_pos > 0) ? prompt_in.substr(0, split_pos) : std::string();
    std::string suffix_str = prompt_in.substr(split_pos);
    std::vector<llama_token> prefix_toks;
    if (!prefix_str.empty()) {
        if (!tokenize_string(vocab, prefix_str, /*add_special=*/true, /*parse_special=*/true, prefix_toks) ||
            prefix_toks.size() < 32) {
            split_pos = 0;
            prefix_str.clear();
            suffix_str = prompt_in;
            prefix_toks.clear();
        }
    }

    // Tokenize the multimodal suffix BEFORE mutating any KV state so oversized/invalid requests leave KV intact!
    std::vector<const mtmd_bitmap *> cbitmaps(bitmaps.begin(), bitmaps.end());
    ChunksGuard suffix_chunks;
    suffix_chunks.ptr = mtmd_input_chunks_init();
    mtmd_input_text inp_txt;
    inp_txt.text = suffix_str.c_str();
    inp_txt.text_len = suffix_str.size();
    inp_txt.add_special = prefix_toks.empty();
    inp_txt.parse_special = true;
    int32_t tok_rc = mtmd_tokenize(g_state.mtmd_ctx, suffix_chunks.ptr, &inp_txt, cbitmaps.data(), cbitmaps.size());
    if (tok_rc != 0) {
        LOGW("LocalChatMM rejected: mtmd_tokenize failed rc=%d", tok_rc);
        return {};
    }

    size_t suffix_n_tokens = 0;
    llama_pos suffix_n_pos = 0;
    const size_t n_chunks = mtmd_input_chunks_size(suffix_chunks.ptr);
    for (size_t ci = 0; ci < n_chunks; ++ci) {
        const mtmd_input_chunk * ch = mtmd_input_chunks_get(suffix_chunks.ptr, ci);
        suffix_n_tokens += mtmd_input_chunk_get_n_tokens(ch);
        suffix_n_pos += mtmd_input_chunk_get_n_pos(ch);
    }
    if (suffix_n_tokens == 0 ||
        prefix_toks.size() + static_cast<size_t>(suffix_n_pos) + static_cast<size_t>(max_gen) + 16 > static_cast<size_t>(max_ctx)) {
        LOGW("LocalChatMM rejected: budget overflow prefix=%zu suffix_pos=%d max_gen=%d max_ctx=%d",
             prefix_toks.size(), static_cast<int>(suffix_n_pos), max_gen, max_ctx);
        return {};
    }

    configure_threads_locked(throttled, true);
    auto t_prefill_start = std::chrono::steady_clock::now();
    llama_memory_t mem = llama_get_memory(g_state.ctx);
    g_state.cached_valid = false;

    const llama_pos n_swa = g_state.is_gemma4_model ? 512 : 0;
    const size_t pin_len = prefix_toks.size();
    const size_t think_marker_pos = prompt_in.find("<|think|>");
    const bool prompt_is_think = g_state.is_gemma4_model &&
        think_marker_pos != std::string::npos &&
        think_marker_pos < 64;
    const std::string tool_resp_end = "<tool_response|><turn|>\n";
    const bool is_tool_followup_user = prefix_str.size() >= tool_resp_end.size() &&
        prefix_str.compare(prefix_str.size() - tool_resp_end.size(), tool_resp_end.size(), tool_resp_end) == 0;
    const bool preserve_nothink_pin = g_state.is_gemma4_model &&
        prompt_is_think &&
        !g_state.pinned_prefix_segments.empty() &&
        !g_state.pinned_prefix_is_think &&
        g_state.loaded_n_seq_max >= 2 &&
        (pin_len + static_cast<size_t>(suffix_n_pos) + static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments)) + static_cast<size_t>(max_gen) + 64 < static_cast<size_t>(max_ctx));
    const bool allow_pin_update = !prompt_is_think &&
        !preserve_nothink_pin &&
        !is_tool_followup_user &&
        pin_len >= 32 &&
        g_state.loaded_n_seq_max >= 2;

    size_t common_seq0 = 0;
    if (pin_len > 0 && g_state.seq0_is_chat && !g_state.active_chat_kv_toks.empty() && mem) {
        const size_t lim = std::min(g_state.active_chat_kv_toks.size(), pin_len);
        while (common_seq0 < lim && g_state.active_chat_kv_toks[common_seq0] == prefix_toks[common_seq0]) {
            ++common_seq0;
        }
        if (!can_resume_chat_seq(mem, 0, static_cast<llama_pos>(common_seq0),
                                 chat_end_pos(g_state.active_seq0_segments), n_swa)) {
            common_seq0 = 0;
        }
    }

    size_t common_seq1 = 0;
    if (pin_len > 0 && g_state.loaded_n_seq_max >= 2 && !g_state.pinned_prefix_segments.empty() && mem) {
        const size_t lim = std::min(g_state.pinned_chat_prefix_toks.size(), pin_len);
        while (common_seq1 < lim && g_state.pinned_chat_prefix_toks[common_seq1] == prefix_toks[common_seq1]) {
            ++common_seq1;
        }
        if (!can_resume_chat_seq(mem, 1, static_cast<llama_pos>(common_seq1),
                                 chat_end_pos(g_state.pinned_prefix_segments), n_swa)) {
            common_seq1 = 0;
        }
    }

    auto eval_prefix_slice = [&](size_t from, size_t to, llama_pos & pos_out) -> bool {
        if (from >= to) {
            pos_out = static_cast<llama_pos>(from);
            return true;
        }
        std::vector<llama_token> slice(prefix_toks.begin() + static_cast<std::ptrdiff_t>(from),
                                       prefix_toks.begin() + static_cast<std::ptrdiff_t>(to));
        return eval_tokens_chunked(g_state.ctx, slice, static_cast<llama_pos>(from), false, pos_out);
    };

    auto refresh_pin_locked = [&]() {
        if (!allow_pin_update || !mem) return;
        llama_memory_seq_rm(mem, 1, -1, -1);
        llama_memory_seq_cp(mem, 0, 1, 0, static_cast<llama_pos>(pin_len));
        set_legacy_pin_locked(prefix_toks, pin_len, prompt_is_think);
    };

    size_t cached_tokens = 0;
    bool restored_from_pin = false;
    llama_pos prefix_end_pos = 0;
    bool prefix_ok = (pin_len == 0);

    // Path A: reuse live seq_id = 0 prefix (e.g. Step-2 inspect_camera followUpImages right after Step-1!)
    if (!prefix_ok && common_seq0 >= common_seq1 && common_seq0 > 0 && mem) {
        bool rm_ok = true;
        if (common_seq0 < static_cast<size_t>(chat_end_pos(g_state.active_seq0_segments))) {
            rm_ok = llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common_seq0), -1);
        }
        if (rm_ok) {
            const bool kept_pin = g_state.seq0_shares_pinned_prefix &&
                common_seq0 >= static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments));
            forget_seq0_locked();
            if (eval_prefix_slice(common_seq0, pin_len, prefix_end_pos)) {
                if (allow_pin_update &&
                    (pin_len != static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments)) ||
                     pin_len != g_state.pinned_chat_prefix_toks.size() ||
                     g_state.pinned_prefix_is_think != prompt_is_think ||
                     !std::equal(prefix_toks.begin(), prefix_toks.end(), g_state.pinned_chat_prefix_toks.begin()))) {
                    refresh_pin_locked();
                } else {
                    g_state.seq0_shares_pinned_prefix = kept_pin;
                }
                cached_tokens = common_seq0;
                prefix_ok = true;
            }
        }
    }

    // Path B: zero-copy restore from pinned seq_id = 1
    if (!prefix_ok && common_seq1 > 0 && mem) {
        const size_t pinned_sz = static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments));
        clear_seq0_only_locked();
        llama_memory_seq_cp(mem, 1, 0, -1, -1);
        bool trim_ok = true;
        if (common_seq1 < pinned_sz) {
            trim_ok = llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common_seq1), -1);
        }
        if (trim_ok && eval_prefix_slice(common_seq1, pin_len, prefix_end_pos)) {
            if (allow_pin_update && (pin_len > common_seq1 || common_seq1 < pinned_sz)) {
                refresh_pin_locked();
            } else {
                g_state.seq0_shares_pinned_prefix = (common_seq1 == pinned_sz);
            }
            cached_tokens = common_seq1;
            restored_from_pin = true;
            prefix_ok = true;
        }
    }

    // Path C: cold prefix eval (preserving hot No-Think seq_id = 1 on occasional Think turns)
    if (!prefix_ok && preserve_nothink_pin) {
        clear_seq0_only_locked();
        cached_tokens = 0;
        if (eval_prefix_slice(0, pin_len, prefix_end_pos)) {
            prefix_ok = true;
        }
    }

    if (!prefix_ok) {
        clear_all_kv_locked();
        cached_tokens = 0;
        if (eval_prefix_slice(0, pin_len, prefix_end_pos)) {
            refresh_pin_locked();
            prefix_ok = true;
        } else {
            clear_all_kv_locked();
            return {};
        }
    }

    if (pin_len == 0) {
        clear_seq0_only_locked();
        prefix_end_pos = 0;
    }

    // Evaluate multimodal suffix at n_past = prefix_end_pos on seq_id = 0
    llama_pos new_n_past = prefix_end_pos;
    int32_t eval_rc = mtmd_helper_eval_chunks(
        g_state.mtmd_ctx,
        g_state.ctx,
        suffix_chunks.ptr,
        /*n_past=*/prefix_end_pos,
        /*seq_id=*/0,
        static_cast<int32_t>(llama_n_batch(g_state.ctx)),
        /*logits_last=*/true,
        &new_n_past
    );

    if (eval_rc != 0) {
        LOGW("LocalChatMM mtmd_helper_eval_chunks failed rc=%d (pin_len=%zu); clearing full KV and retrying cleanly",
             eval_rc, pin_len);
        clear_all_kv_locked();
        cached_tokens = 0;
        bool retry_ok = false;
        if (pin_len > 0) {
            llama_pos retry_prefix_pos = 0;
            if (eval_prefix_slice(0, pin_len, retry_prefix_pos)) {
                refresh_pin_locked();
                new_n_past = retry_prefix_pos;
                int32_t rc2 = mtmd_helper_eval_chunks(
                    g_state.mtmd_ctx,
                    g_state.ctx,
                    suffix_chunks.ptr,
                    /*n_past=*/retry_prefix_pos,
                    /*seq_id=*/0,
                    static_cast<int32_t>(llama_n_batch(g_state.ctx)),
                    /*logits_last=*/true,
                    &new_n_past
                );
                retry_ok = (rc2 == 0);
            }
        }
        if (!retry_ok) {
            clear_all_kv_locked();
            ChunksGuard full_chunks;
            full_chunks.ptr = mtmd_input_chunks_init();
            mtmd_input_text full_txt;
            full_txt.text = prompt_in.c_str();
            full_txt.text_len = prompt_in.size();
            full_txt.add_special = true;
            full_txt.parse_special = true;
            if (mtmd_tokenize(g_state.mtmd_ctx, full_chunks.ptr, &full_txt, cbitmaps.data(), cbitmaps.size()) == 0) {
                new_n_past = 0;
                int32_t rc3 = mtmd_helper_eval_chunks(
                    g_state.mtmd_ctx,
                    g_state.ctx,
                    full_chunks.ptr,
                    /*n_past=*/0,
                    /*seq_id=*/0,
                    static_cast<int32_t>(llama_n_batch(g_state.ctx)),
                    /*logits_last=*/true,
                    &new_n_past
                );
                retry_ok = (rc3 == 0);
            }
        }
        if (!retry_ok) {
            clear_all_kv_locked();
            return {};
        }
    }

    auto t_prefill_end = std::chrono::steady_clock::now();
    long prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_prefill_end - t_prefill_start).count();

    GenerationOutcome res = run_greedy_generation_locked(new_n_past, max_gen, /*allow_mtp=*/true);

    // Multimodal seq_id = 0 contains non-text embeddings after pin_len: never treat seq_id = 0 as reusable
    // pure-text token history (pinned seq_id = 1 remains warm and untouched for 0ms restore on the next turn!).
    forget_seq0_locked();
    if (!res.kv_consistent) {
        clear_seq0_only_locked();
    }

    g_state.last_chat_prompt_tokens = static_cast<int32_t>(new_n_past);
    g_state.last_chat_cached_tokens = static_cast<int32_t>(cached_tokens);
    g_state.last_chat_cache_source_seq = cached_tokens > 0 ? (restored_from_pin ? 1 : 0) : -1;
    g_state.last_chat_prefix_audio = 0;
    g_state.last_chat_reused_media = 0;
    g_state.last_chat_prefill_ms = prefill_ms;
    g_state.last_chat_decode_ms = res.decode_ms;
    g_state.last_chat_generated_tokens = res.generated_tokens;

    LOGI("LocalChatMM done: mode=%s imgs=%d audio=%d n_ctx=%d kv=%s prompt=%d cached=%zu new=%d pin=%zu(%s) prefill=%ldms decode=%ldms gen=%d tps=%.1f mtp=%d/%d",
         prompt_is_think ? "think" : "fast",
         n_images, n_audio,
         max_ctx, g_state.kv_cache_type.c_str(),
         static_cast<int>(new_n_past), cached_tokens,
         std::max(0, static_cast<int>(new_n_past) - static_cast<int>(cached_tokens)),
         static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments)), g_state.pinned_prefix_is_think ? "think" : "fast",
         prefill_ms, res.decode_ms,
         res.generated_tokens, res.toks_per_sec, res.mtp_accepted, res.mtp_drafted);

    return res.text;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeCompleteLocal(
    JNIEnv * env,
    jobject thiz,
    jstring jFormattedPrompt,
    jboolean jThrottled
);

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeCompleteLocalMultimodal(
    JNIEnv * env,
    jobject thiz,
    jstring jFormattedPrompt,
    jobjectArray jImageJpegs,
    jbyteArray jAudioPcm16k,
    jboolean jThrottled
) {
    int n_images = jImageJpegs ? static_cast<int>(env->GetArrayLength(jImageJpegs)) : 0;
    int n_audio = (jAudioPcm16k && env->GetArrayLength(jAudioPcm16k) >= 2) ? 1 : 0;
    if (n_images == 0 && n_audio == 0) {
        return Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeCompleteLocal(
            env, thiz, jFormattedPrompt, jThrottled
        );
    }

    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx) return nullptr;

    std::string prompt = jstring_to_std(env, jFormattedPrompt);
    if (prompt.empty()) return nullptr;

    BitmapListGuard bitmaps;
    std::string media_err;
    if (!extract_media_bitmaps(env, jImageJpegs, jAudioPcm16k, bitmaps, media_err)) {
        LOGW("LocalChatMM extract_media_bitmaps failed: %s", media_err.c_str());
        return nullptr;
    }
    if (bitmaps.items.empty()) {
        LOGW("LocalChatMM rejected: non-empty media args produced 0 valid bitmaps");
        return nullptr;
    }

    std::string reply = complete_local_multimodal_locked(
        prompt,
        bitmaps.items,
        n_images,
        n_audio,
        jThrottled == JNI_TRUE
    );
    if (reply.empty()) return nullptr;
    return std_to_jstring(env, reply);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeCompleteLocal(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jFormattedPrompt,
    jboolean jThrottled
) {
    ScopedLiveWaiter live_waiter;
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.model || !g_state.ctx || !jFormattedPrompt) return nullptr;

    std::string prompt = jstring_to_std(env, jFormattedPrompt);
    if (prompt.empty()) return nullptr;

    configure_threads_locked(jThrottled == JNI_TRUE, true);

    const llama_vocab * vocab = llama_model_get_vocab(g_state.model);
    llama_token think_probe_chat[4];
    if (!g_state.is_gemma4_model &&
        llama_tokenize(vocab, "<think>", 7, think_probe_chat, 4, false, true) == 1 &&
        prompt.size() >= 23 &&
        prompt.rfind("<|im_start|>assistant\n") == prompt.size() - 22) {
        prompt += "<think>\n\n</think>\n";
    }

    std::vector<llama_token> toks;
    if (!tokenize_string(vocab, prompt, true, true, toks) || toks.empty()) return nullptr;

    const int32_t max_ctx = static_cast<int32_t>(llama_n_ctx(g_state.ctx));
    const int32_t max_gen = (max_ctx >= 16384) ? 1280 : 512;
    const int32_t max_prompt = std::max<int32_t>(256, max_ctx - max_gen - 8);
    bool was_truncated = false;
    if (static_cast<int32_t>(toks.size()) > max_prompt) {
        was_truncated = true;
        int32_t head_keep = max_prompt / 2;
        int32_t tail_keep = max_prompt - head_keep;
        std::vector<llama_token> trimmed;
        trimmed.reserve(static_cast<size_t>(max_prompt));
        trimmed.insert(trimmed.end(), toks.begin(), toks.begin() + head_keep);
        trimmed.insert(trimmed.end(), toks.end() - tail_keep, toks.end());
        toks = std::move(trimmed);
    }

    // Identify the append-only stable prefix boundary (Layer 1 System+Tools + Layer 2 + Layer 3a prior turns),
    // stopping cleanly at the last `<|turn>user\n` (Gemma 4) or `<|im_start|>user\n` (ChatML) special token.
    size_t pin_len = 0;
    if (!was_truncated && g_state.loaded_n_seq_max >= 2) {
        const std::string user_marker = g_state.is_gemma4_model ? "<|turn>user\n" : "<|im_start|>user\n";
        const size_t marker_pos = prompt.rfind(user_marker);
        if (marker_pos != std::string::npos && marker_pos > 0) {
            std::vector<llama_token> pin_probe;
            if (tokenize_string(vocab, prompt.substr(0, marker_pos), true, true, pin_probe) &&
                pin_probe.size() >= 32 &&
                pin_probe.size() < toks.size() &&
                std::equal(pin_probe.begin(), pin_probe.end(), toks.begin())) {
                pin_len = pin_probe.size();
            }
        }
    }

    auto t_prefill_start = std::chrono::steady_clock::now();
    llama_memory_t mem = llama_get_memory(g_state.ctx);
    g_state.cached_valid = false;

    // Gemma 4 uses hybrid SWA (window = 512) + global attention; rolling back seq_id = 0 is exact ONLY if
    // the SWA cache still retains the full sliding window preceding the rollback point.
    const llama_pos n_swa = g_state.is_gemma4_model ? 512 : 0;
    const size_t n_toks = toks.size();
    const size_t max_reusable = (n_toks > 1) ? (n_toks - 1) : 0;
    const size_t think_marker_pos = prompt.find("<|think|>");
    const bool prompt_is_think = g_state.is_gemma4_model &&
        think_marker_pos != std::string::npos &&
        think_marker_pos < 64;
    // Keep the hot No-Think system+tools pin in seq_id = 1 alive across occasional deep-Think turns so
    // switching into Think once does not force a cold prefill on the next fast turn!
    const bool preserve_nothink_pin = g_state.is_gemma4_model &&
        prompt_is_think &&
        !g_state.pinned_prefix_segments.empty() &&
        !g_state.pinned_prefix_is_think &&
        g_state.loaded_n_seq_max >= 2 &&
        (n_toks + static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments)) + static_cast<size_t>(max_gen) + 64 < static_cast<size_t>(max_ctx));

    // Candidate 1: direct reuse of live seq_id = 0 chat KV (ideal for multi-step tool loops & back-to-back turns)
    size_t common_seq0 = 0;
    if (g_state.seq0_is_chat && !g_state.active_chat_kv_toks.empty() && max_reusable > 0 && mem) {
        const size_t lim = std::min(g_state.active_chat_kv_toks.size(), max_reusable);
        while (common_seq0 < lim && g_state.active_chat_kv_toks[common_seq0] == toks[common_seq0]) {
            ++common_seq0;
        }
        if (!can_resume_chat_seq(mem, 0, static_cast<llama_pos>(common_seq0),
                                 chat_end_pos(g_state.active_seq0_segments), n_swa)) {
            common_seq0 = 0;
        }
    }

    // Candidate 2: zero-copy restore of pinned seq_id = 1 prefix (supports longest common prefix so Layer-1
    // System+Tools stays cached even after session compaction or channel/role changes!).
    size_t common_seq1 = 0;
    if (g_state.loaded_n_seq_max >= 2 && !g_state.pinned_prefix_segments.empty() && max_reusable > 0 && mem) {
        const size_t lim = std::min(g_state.pinned_chat_prefix_toks.size(), max_reusable);
        while (common_seq1 < lim && g_state.pinned_chat_prefix_toks[common_seq1] == toks[common_seq1]) {
            ++common_seq1;
        }
        if (!can_resume_chat_seq(mem, 1, static_cast<llama_pos>(common_seq1),
                                 chat_end_pos(g_state.pinned_prefix_segments), n_swa)) {
            common_seq1 = 0;
        }
    }

    size_t cached_tokens = 0;
    bool restored_from_pin = false;
    llama_pos pos = 0;
    bool prefill_ok = false;

    auto eval_slice = [&](size_t from, size_t to, bool want_logits, llama_pos & pos_out) -> bool {
        if (from >= to) {
            pos_out = static_cast<llama_pos>(from);
            return true;
        }
        std::vector<llama_token> slice(toks.begin() + static_cast<std::ptrdiff_t>(from),
                                       toks.begin() + static_cast<std::ptrdiff_t>(to));
        return eval_tokens_chunked(g_state.ctx, slice, static_cast<llama_pos>(from), want_logits, pos_out);
    };

    // Path A: direct seq_id = 0 reuse (e.g. multi-step tool-call loop or partial system prefix hit)
    if (common_seq0 >= common_seq1 && common_seq0 > 0 && mem) {
        bool rm_ok = true;
        if (common_seq0 < static_cast<size_t>(chat_end_pos(g_state.active_seq0_segments))) {
            rm_ok = llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common_seq0), -1);
        }
        if (rm_ok) {
            const bool kept_pin = g_state.seq0_shares_pinned_prefix &&
                common_seq0 >= static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments));
            forget_seq0_locked();
            size_t eval_from = common_seq0;
            bool step_ok = true;
            // If pin_len extends beyond common_seq0 (e.g. a new system prompt or appended turn),
            // stop at pin_len first and refresh seq_id = 1 unless preserving the hot No-Think pin!
            const bool need_pin_refresh = !prompt_is_think &&
                !preserve_nothink_pin &&
                (pin_len > common_seq0 && pin_len < n_toks && g_state.loaded_n_seq_max >= 2);
            if (need_pin_refresh) {
                llama_pos mid_pos = static_cast<llama_pos>(common_seq0);
                if (eval_slice(common_seq0, pin_len, false, mid_pos)) {
                    llama_memory_seq_rm(mem, 1, -1, -1);
                    llama_memory_seq_cp(mem, 0, 1, 0, static_cast<llama_pos>(pin_len));
                    set_legacy_pin_locked(toks, pin_len, prompt_is_think);
                    common_seq1 = pin_len;
                    eval_from = pin_len;
                } else {
                    step_ok = false;
                }
            } else {
                g_state.seq0_shares_pinned_prefix = kept_pin;
            }
            if (step_ok && eval_slice(eval_from, n_toks, true, pos)) {
                cached_tokens = common_seq0;
                prefill_ok = true;
            }
        }
    }

    // Path B: zero-copy restore from pinned seq_id = 1 (exact or partial Layer-1 prefix) + pin advancement
    if (!prefill_ok && common_seq1 > 0 && mem) {
        const size_t pinned_sz = static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments));
        clear_seq0_only_locked();
        llama_memory_seq_cp(mem, 1, 0, -1, -1);
        bool trim_ok = true;
        if (common_seq1 < pinned_sz) {
            trim_ok = llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common_seq1), -1);
        }
        if (trim_ok) {
            g_state.seq0_shares_pinned_prefix = (common_seq1 == pinned_sz);
            size_t eval_from = common_seq1;
            bool advance_ok = true;
            if (!prompt_is_think && !preserve_nothink_pin && pin_len > 0 && pin_len < n_toks &&
                (pin_len > common_seq1 || common_seq1 < pinned_sz)) {
                if (pin_len > common_seq1) {
                    llama_pos mid_pos = static_cast<llama_pos>(common_seq1);
                    if (eval_slice(common_seq1, pin_len, false, mid_pos)) {
                        llama_memory_seq_rm(mem, 1, -1, -1);
                        llama_memory_seq_cp(mem, 0, 1, 0, static_cast<llama_pos>(pin_len));
                        set_legacy_pin_locked(toks, pin_len, prompt_is_think);
                        eval_from = pin_len;
                    } else {
                        advance_ok = false;
                    }
                } else if (can_resume_chat_seq(mem, 0, static_cast<llama_pos>(pin_len),
                                               static_cast<llama_pos>(common_seq1), n_swa)) {
                    llama_memory_seq_rm(mem, 1, -1, -1);
                    llama_memory_seq_cp(mem, 0, 1, 0, static_cast<llama_pos>(pin_len));
                    set_legacy_pin_locked(toks, pin_len, prompt_is_think);
                }
            }
            if (advance_ok && eval_slice(eval_from, n_toks, true, pos)) {
                cached_tokens = common_seq1;
                restored_from_pin = true;
                prefill_ok = true;
            }
        }
    }

    // Path C: cold full prefill (preserving hot No-Think seq_id = 1 if this is an occasional Think turn)
    if (!prefill_ok && preserve_nothink_pin) {
        clear_seq0_only_locked();
        cached_tokens = 0;
        pos = 0;
        if (eval_slice(0, n_toks, true, pos)) {
            prefill_ok = true;
        }
    }

    if (!prefill_ok) {
        clear_all_kv_locked();
        cached_tokens = 0;
        pos = 0;
        size_t eval_from = 0;
        if (!prompt_is_think && pin_len > 0 && pin_len < n_toks && g_state.loaded_n_seq_max >= 2 && mem) {
            llama_pos mid_pos = 0;
            if (eval_slice(0, pin_len, false, mid_pos)) {
                llama_memory_seq_cp(mem, 0, 1, 0, static_cast<llama_pos>(pin_len));
                set_legacy_pin_locked(toks, pin_len, prompt_is_think);
                eval_from = pin_len;
            } else {
                clear_all_kv_locked();
                return nullptr;
            }
        }
        if (!eval_slice(eval_from, n_toks, true, pos)) {
            clear_all_kv_locked();
            return nullptr;
        }
    }

    auto t_prefill_end = std::chrono::steady_clock::now();
    long prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_prefill_end - t_prefill_start).count();

    GenerationOutcome res = run_greedy_generation_locked(pos, max_gen, /*allow_mtp=*/true);

    if (res.kv_consistent) {
        g_state.active_chat_kv_toks = toks;
        g_state.active_chat_kv_toks.insert(
            g_state.active_chat_kv_toks.end(),
            res.committed_kv_tokens.begin(),
            res.committed_kv_tokens.end()
        );
        g_state.active_seq0_segments = legacy_text_segments(g_state.active_chat_kv_toks);
        g_state.seq0_is_chat = true;
    } else {
        clear_seq0_only_locked();
    }

    g_state.last_chat_prompt_tokens = static_cast<int32_t>(n_toks);
    g_state.last_chat_cached_tokens = static_cast<int32_t>(cached_tokens);
    g_state.last_chat_cache_source_seq = cached_tokens > 0 ? (restored_from_pin ? 1 : 0) : -1;
    g_state.last_chat_prefix_audio = 0;
    g_state.last_chat_reused_media = 0;
    g_state.last_chat_prefill_ms = prefill_ms;
    g_state.last_chat_decode_ms = res.decode_ms;
    g_state.last_chat_generated_tokens = res.generated_tokens;

    LOGI("LocalChat done: mode=%s n_ctx=%d kv=%s prompt=%zu cached=%zu new=%zu pin=%zu(%s) prefill=%ldms decode=%ldms gen=%d tps=%.1f mtp=%d/%d",
         prompt_is_think ? "think" : "fast",
         max_ctx, g_state.kv_cache_type.c_str(), n_toks, cached_tokens, n_toks - cached_tokens,
         static_cast<size_t>(chat_end_pos(g_state.pinned_prefix_segments)), g_state.pinned_prefix_is_think ? "think" : "fast",
         prefill_ms, res.decode_ms,
         res.generated_tokens, res.toks_per_sec, res.mtp_accepted, res.mtp_drafted);

    return std_to_jstring(env, res.text);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_miloco_core_inference_UnifiedNativeInferenceEngine_nativeTranscribePcm16k(
    JNIEnv * env,
    jobject /* thiz */,
    jbyteArray jPcm16Le
) {
    std::lock_guard<std::mutex> lock(g_state.mu);
    if (!g_state.sherpa_dl || !g_state.sherpa_rec || !jPcm16Le) return nullptr;

    jsize n_bytes = env->GetArrayLength(jPcm16Le);
    if (n_bytes < 2) return env->NewStringUTF("");

    std::vector<int16_t> pcm16(static_cast<size_t>(n_bytes / 2));
    env->GetByteArrayRegion(jPcm16Le, 0, (n_bytes / 2) * 2, reinterpret_cast<jbyte *>(pcm16.data()));

    std::vector<float> samples(pcm16.size());
    for (size_t i = 0; i < pcm16.size(); ++i) {
        samples[i] = static_cast<float>(pcm16[i]) / 32768.0f;
    }

    auto create_stream = reinterpret_cast<fn_create_stream_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxCreateOfflineStream"));
    auto destroy_stream = reinterpret_cast<fn_destroy_stream_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxDestroyOfflineStream"));
    auto accept_wave = reinterpret_cast<fn_accept_wave_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxAcceptWaveformOffline"));
    auto decode_stream = reinterpret_cast<fn_decode_stream_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxDecodeOfflineStream"));
    auto get_result = reinterpret_cast<fn_get_result_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxGetOfflineStreamResult"));
    auto destroy_result = reinterpret_cast<fn_destroy_result_t>(dlsym(g_state.sherpa_dl, "SherpaOnnxDestroyOfflineRecognizerResult"));
    if (!create_stream || !destroy_stream || !accept_wave || !decode_stream || !get_result || !destroy_result) {
        return nullptr;
    }

    const SherpaOnnxOfflineStream * stream = create_stream(g_state.sherpa_rec);
    if (!stream) return nullptr;
    accept_wave(stream, 16000, samples.data(), static_cast<int32_t>(samples.size()));
    decode_stream(g_state.sherpa_rec, stream);
    const SherpaOnnxOfflineRecognizerResult * res = get_result(stream);
    std::string text = (res && res->text) ? res->text : "";
    if (res) destroy_result(res);
    destroy_stream(stream);

    return std_to_jstring(env, text);
}
