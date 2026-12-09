# Miloco（v6）— 项目上下文

## Core need

家里装有智能家电、传感器、音箱和摄像头的普通家庭，希望房子能像成熟体贴的老管家一样主动打理舒适、便利与安全——把人从频繁按开关、点手机、喊语音和维护死板条件规则的心智负担中解放出来，同时避免机械乱动、通知骚扰和恶性误报。系统以同一套纯 Kotlin/JVM 洁净室核心同时支持 **Linux / macOS / Windows 桌面服务器（`:server-host` + 移动优先 1:1 米家风格 Web UI / PWA）与原生 Android（`:app`）四端运行**（放弃 iOS 服务端），首先在 Linux 服务器稳定部署并保持安卓全兼容，并与米家原生控制体系平滑协同。

## Design Philosophy

1. **同一套纯 Kotlin/JVM 核心四端通用（Linux / macOS / Windows / Android），无头服务端与界面彻底解耦**：`:core-domain` / `:core-storage` / `:core-fusion` / `:core-inference` / `:core-harness` / `:core-miot` / `:core-server` 保持零 Android SDK 依赖；Linux/macOS/Windows 通过无头宿主 `:server-host` 提供端口 `18300` 的移动优先（`390×844` + 桌面宽屏双栏）1:1 米家风格 + 现代旗舰 Chatbot Web UI（PWA），Android 仍通过 `:app` + `:core-media-android` 构建原生 `.apk` 保持兼容。
2. **统一 `Gemma 4 E4B` 底座 + 通用 `FastQA`（「快问快答」/ Decisions / System-1）+ 端云协同架构**：
   - **三端统一原生推理引擎（`UnifiedNativeInferenceEngine`）**：同一份 `llama.cpp + libmtmd + 共享 KV MTP` C++/JNI 底座无缝适配 **Android 骁龙 Hexagon HTP NPU**（`arm64-v8a`）、**Linux x86 NVIDIA CUDA GPU**（`libggml-cuda.so`）与 **Linux x86 CPU**（`libggml-cpu.so` 降级，自动关闭 MTP），同时支持原生 Gemma 4 工具调用标签解析。
   - **零模型声学门控 + 因果批处理**：以纯代码 `AdaptiveAcousticGate`（动态噪底跟踪 + 40ms 撞击瞬态直通 + `HostSpeakerEchoGuard`）替代常驻离线 VAD/单麦 ASR（旧摄像头单麦 ASR 默认关闭，`--legacy-camera-asr` 可选回退），支持 Android 15 条件 `microphone` FGS、Linux `--mic-device` 宿主机麦、RBAC 门控 `WS /ws/audio-in` 浏览器环境麦与 `--enable-debug-audio` 调试注入；原始 16kHz PCM 仅驻留易失内存 90s（感知休眠即刻清零），不落盘。
   - **单次 Prefill 共享 KV 多问 `FastQA` 路由枢纽（`FastQaDecisionRouter`）**：面向因果窗口 `(butlerSeq, latestSeq]` 单次 Prefill 音频/图像/上下文并一次快问 5 个通用概率（`p_need_react` / `p_danger` / `p_memorize` / `p_sensitive` / `p_need_cloud`）及按需挂载视觉问题（`people_count` / `p_sleeping` / `p_ok_to_voice_interrupt` / 成员认人），确定性分流至零生成静默、只读情景记忆、本地共享 KV + MTP 续写、独立 `RiskRouter` 复核（物理硬安防才走 0ms 快轨，语义高危必经独立复核）或双模式云端协同（支持原生音频的云端模型直传 WAV，否则由本地缓存 KV 秒出转录交接）；房间级 `isSleeping` / `okToVoiceInterrupt` 门控覆盖全部非紧急音箱发声路径。
   - **常驻长会话管家与第三层互联**：System-2 常驻长会话 Agent（默认云端 `gpt-6.1-terra` 或纯本地 `Gemma 4 E4B`，含 L1/L2/L3 记忆、凌晨 Dreaming、48h/14d 气象与 KV-Cache 瘦身），并经标准 MCP / A2A 对接个人主 User Agent。
3. **五感全通洁净室自研底座**：
   - **眼（纯 Kotlin `MISS + CS2` + MJPEG 实流）**：`:core-miot` 纯 Kotlin 实现 RFC 7748 X25519 + HSalsa20 + RFC 8439 ChaCha20 与 CS2 LAN 传输（零闭源 `.so` 依赖），按机位显式勾选授权接入 H.265/H.264 关键帧抓拍与低负载 MJPEG 调试流（`GET /api/cameras/{id}/stream.mjpg`，单机上限 4 路并发、会话吊销/停用即时断流）；工程模式原生展示真实送入大模型的脱敏 JPEG 证据。
   - **耳（同链路 Opus/PCMA + 离线热词 ASR + 20 秒同房追问窗口 + 90 秒被动情景归并）**：同一 `MISS + CS2` 链路抽取音频经带通滤波（`100Hz–7600Hz`）、自适应底噪 VAD + 响度归一化与 `SpeakerEchoGuard`（紧凑播报静音 + 尾音/双字 bigram 自回声过滤 + 20 秒按房间隔离追问窗口）送本地离线 ASR 实时转写（优先复用本机缓存的 `SeACo-Paraformer-Large + FSMN-VAD + CT-Punc` 动态家庭热词增强，双卡优先落空闲副卡，异常自动降级 `faster-whisper` / `SenseVoiceSmall` / CPU，零云端音频外发）；唯一显式唤醒词为 **`管家`**（避免与实体小爱音箱冲突），管家刚播报后的 20 秒内同房可直接追问无需重复喊唤醒词；非唤醒日常聊天经 90 秒防抖归并进入只读情景观察轮（`PASSIVE_OBSERVER` 执行端硬禁设备控制与场景），沉淀至按家庭隔离的 `LivingSituationState`（情景认知板，支持家庭成员/常客 ≤384px 本地参考照对照认人）。
   - **神经、厨电与气象**：自适应 4s（活跃）/ 15s（静谧）批量属性轮询捕获外部米家 App/物理开关变更；厨电（`KITCHEN_APPLIANCE`，如微蒸烤/净饮机/电饭煲）的腔体温度严格映射为 `appliance_temp` 并运行加热冷却状态机（`IDLE -> RUNNING -> JUST_FINISHED`），绝不污染环境室温或误报高温告警；自动从 `/homeroom/gethome` 同步住宅经纬度拉取 48 小时逐时 + 14 天逐日 + PM2.5/AQI 气象常驻当前轮。
   - **嘴与手（真人管家自主分寸发声）**：Layer-1 嵌入真人管家宪章与 10 条 Few-Shot；`VOICE_CAMERA` 唤醒不再硬编码每轮必播——同房肉眼可见动作（如书房关灯）静默办妥不啰嗦，跨房/视线外操作、纯问答或失败才通过同房在线音箱简短回复 1 句（`ask_via_speaker` 与 `notify_owner(IMPORTANT)` 共享每轮最多 1 句常规发声预算，强制 `strictRoomMatch = true` 严防跨房串音）；定时提醒带在场门控，无人在家自动写入 `DEFERRED_ABSENT` 绝不空屋喊话；住户直令聊天/语音省略自主巡检 30m 冷静期红牌，门锁仍守 Fail-Closed 成年审批。
4. **硬规则彻底留在米家原生底座，管家专注模糊情境与三级风险底线**：100% 确定的硬规则与物理硬安防联动完全交由米家/中枢网关原生执行；Miloco 严守「不添乱契约」、疑似险情独立强复核以及门锁/撤防 Fail-Closed 成年住户确认。
5. **零向量库高命中记忆、离线评测闭环与洁净开源边界优先**：核心记忆常驻静态 Prompt 前缀吃满 KV-Cache、历史检索走 SQLite `FTS5`；严守 Apache-2.0 洁净边界，将小米私有 SDK 隔在清晰 Kotlin `interface` 扩展点之外。

## Commands

```bash
# 纯 Kotlin JVM / Linux / Android 多模块工作区命令（需 OpenJDK 21）：
./scripts/build-native-inference.sh                       # 构建 Android arm64-v8a + Linux x86_64 原生 JNI（检测到 nvcc 自动编入 CUDA，设置 MILOCO_DISABLE_CUDA=1 仅编 CPU 插件）
./gradlew test                        # 秒级运行全部纯 JVM 核心与 :server-host 单测
./gradlew :server-host:installDist    # 构建 Linux/macOS/Windows 无头服务端（含 lib/native 与 Web UI）
./gradlew :app:assembleDebug          # 验证 Android 原生双模式 .apk 兼容构建
./gradlew :eval:run                   # 运行离线场景矩阵与真实回放评测基准（直连本机 LLM 网关）

# Linux 宿主常用启动参数（:server-host，多卡环境请用环境变量 CUDA_VISIBLE_DEVICES=<idx> 指定显卡）：
#   --native-accel=auto|cuda|cpu|off  --model-dir=<dir>  --native-lib-dir=<dir>
#   --mic-device=<alsa/pulse>  --mic-room=<roomId>  --tls  --passcode=<pw>
#   --enable-debug-audio (仅环回/管理员调试音频注入)  --legacy-camera-asr (回退旧单麦 ASR)
```

## Gotchas

- **洁净开源版权红线**：本仓库严格恪守 Apache-2.0 洁净室边界，不复制任何带非商用或限定用途许可条款的外部项目源码、私有 `client_id` 或文档；`:core-miot` 与 `:server-host` 均基于公开标准协议（MIoT-Spec-v2、RFC 7748/8439/7845、标准 OAuth2/扫码会话与 HA REST/WS）独立自研实现。
- **Linux 宿主与安卓端边界**：Linux/桌面宿主运行 `:server-host`（需本机 `ffmpeg` 解码 H.265/H.264/Opus 及可选本地缓存的 `SeACo-Paraformer-Large` / `faster-whisper` / `SenseVoiceSmall` Python 环境，绝不将未勾选摄像头音频回退外发至云端）；默认家庭信任局域网免密便捷访问，若暴露在共享/非信任局域网须通过 `--passcode` / `MILOCO_WEB_PASSCODE` 开启 `HttpOnly` Cookie + Bearer 全路由强制鉴权，高危门锁审批通过 `--adult-pin` / `MILOCO_ADULT_PIN` 初始化成年审批 PIN。Android 端保持 `:app` + `:core-media-android`（`connectedDevice` 前台服务 + `:inference` 独立进程隔离）。所有自动发现的米家摄像头默认 `enabled = false` 须用户显式勾选后才建立 P2P 连接。
- **OpenAI 兼容云端网关契约（可选，纯本地模式下无需配置）**：通过 `OPENAI_BASE_URL` / `OPENAI_API_KEY`（或 `.env`）配置任意 OpenAI 兼容服务端（如小米 MiMo、OpenAI、Ollama、vLLM）；调用方自管超时、指数退避与模型降级链，并按模型方言自动适配思维链参数与视觉/音频能力边界。
- **原生推理与 Linux JNI 边界**：`androidx.sqlite:sqlite-bundled-jvm` 的 Linux `libsqliteJni.so` 静态链接旧版 `libstdc++` 并泄露 `STB_GNU_UNIQUE` facet 符号，`MilocoStore` 在打开 SQLite 前须先在非 Android Linux 预载系统 `libstdc++.so.6` 以避免与 `libllama.so`/`libmiloco_native_inference.so` 发生 `std::ifstream` SIGSEGV；Gemma 4 非思考模式模板结尾严格为 `<|turn>model\n`（不可拼接 `<|channel>thought\n<channel|>`），共享 KV MTP 上下文须设置 `ctx_type = LLAMA_CONTEXT_TYPE_MTP`；局域网浏览器环境麦（`WS /ws/audio-in`）受浏览器 `window.isSecureContext` 限制，非本机须启用 `--tls` 或改用 `--mic-device` 宿主机麦。
- **密钥与媒体隐私卫生**：严禁提交 `.env`、`*.db` 或真实家庭坐标/设备 DID/局域网 IP 至文档或代码；严禁 URL Query 传 Key、严禁日志打印 `LLM_GATEWAY_KEY` 或 OAuth 令牌；`privacy_masked=false` 的画面与未授权摄像头音源在入队与外发双层硬拒收；Web UI 自定义 OpenAI 兼容网关（Ollama/vLLM）切换地址时严禁将默认 `.env` Key 转发至新地址；`CHILD`/`GUEST` 对话剥离成人 `LivingSituationState`、历史 `session_turns` 与 `handoverBriefing`；现场摄像头语音唤醒（`VOICE_CAMERA`）为支持家庭日常对话上下文保持 `MEMBER` 读情景能力，但在执行端硬禁止 `trigger_scene`、`pin_directive`、`update_household_profile`、`manage_schedule`、`manage_semantic_watch` 及门锁高危操作。

## Where to look

- v5 真人管家大脑、情景认知板与 MJPEG 调试台设计 -> `docs/v5-living-butler-plan.md`
- v4 四端兼容与 Linux-First 架构设计规范 -> `docs/v4-design-final.md`
- 纯粹用户需求、结果不变量与设计理念 -> `docs/requirements.md`
- 核心工程抉择、分层内部架构与 `ButlerHarness` 完整设计 -> `docs/architecture.md`
- 当前动态阶段、已验证里程碑与 `[DEAD END]` 清单 -> `STATE.md`
