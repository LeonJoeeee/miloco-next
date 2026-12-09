# Miloco Next

> **面向全屋智能家庭管家的下一代洁净室原型：端侧本地 Decisions 多模态推理 + 自研独立 Harness + 闲置手机即主机的原生一体化 App（四端同核）**

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20Linux%20%7C%20macOS%20%7C%20Windows-green.svg)](#快速试用)

**Miloco Next** 是站在官方 **Miloco 2.0** 已经验证成立的「全屋多模态感知 + 常识 + 家庭记忆 + 家庭任务 + 主动智能」基础之上，针对普通家庭落地门槛、云端长期算力成本与“去插件化”一体化体验做的一次 **Apache-2.0 洁净室工程与交互原型验证**。

如果你希望查看面向交互团队与核心开发者的完整对比说明（含架构演进、重大 Feature 升级、**详细减法清单**与真机体验路线），请直接阅读：
👉 **[《Miloco Next 交付说明：与 Miloco 2.0 的核心差异、架构升级、减法清单与试用指南》](docs/miloco-next-handover.md)**

---

## 一、最核心的三件事

1. **端侧本地 Decisions 多模态模型推理（`FastQA` / System-1）**
   - 自研基于 `llama.cpp + libmtmd + 共享 KV MTP` 的三端统一原生推理引擎（`UnifiedNativeInferenceEngine`），一套 C++/JNI 底座无缝适配 **Android 骁龙 Hexagon HTP NPU（`arm64-v8a`）**、**Linux NVIDIA CUDA GPU** 与 **Linux x86 CPU**。
   - 在 16GB 旗舰安卓手机（Redmi K90 Pro Max，骁龙 8 至尊版五代 HTP0 NPU）上实测完整跑通 **`Gemma 4 E4B`（音频 + 视觉 `mmproj`）+ 共享 KV MTP 投机解码 + `128K` 上下文（`Q8_0` 量化 KV + `swa_full=false`）**：**8.3 秒冷启加载，剩余可用内存约 2.04 GB**，无需牺牲上下文长度，支持**纯本地零 AI 出网（Zero-AI-Egress）**或**端云协同**自由切换（说明：纯本地模式确保所有对话/音视频/画面推理 100% 留在端侧、零数据发往任何 AI 云端；米家云端驱动仍会与小米 IoT 平台同步设备状态，如需全链路纯局域网可搭配本地 Home Assistant 驱动）。
   - 引入**单次 Prefill 共享 KV 多问 `FastQA` 路由枢纽**：在原始音频/图像/环境增量窗口上一次 Prefill、零生成直接读出 5 个通用决策概率（`p_need_react` / `p_danger` / `p_memorize` / `p_sensitive` / `p_need_cloud`）及按需视觉判定（人数 / 睡眠 / 是否适合语音打扰），并以 `seq_id=1` 锚定长对话前缀实现跨轮与跨 FastQA 的 Prefix KV 零漂移复用（RTX 3090 实测 `delta = 0.0`）。

2. **脱离外部聊天插件，自研独立有状态的薄层管家 `ButlerHarness`**
   - 不再寄生于 OpenClaw / Hermes Agent 插件会话，彻底防止底层开关灯、传感心跳等设备杂事污染个人主 Agent 上下文；北向仅暴露标准极简 **MCP / A2A / Webhook** 委派接口。
   - 内置全套纯 Kotlin/JVM 状态机：双游标因果事件队列、0-Token 融合黑板、三层静态前缀 + SQLite `FTS5` 记忆系统、凌晨 Dreaming 习惯洞察、48 小时逐时 + 14 天逐日气象常驻、居民手动改回 30 分钟冷却防抢开关、以及 Fail-Closed 高危门锁审批与独立强模型安全复核（`RiskRouter`）。

3. **做成普通家庭开箱即用的原生一体化 App（四端同核）**
   - 同一套纯 Kotlin/JVM 核心同时编译为 **原生 Android 一体机 App（`:app`）** 与 **Linux / macOS / Windows 无头服务端（`:server-host` + 1:1 米家风格移动优先 Web UI / PWA）**。
   - 普通家庭把抽屉里的**闲置旧手机插电摆放**即可变身 7×24 家庭管家主机（内置纯黑防烧屏 OLED 待机时钟看板），主力手机扫码经自签 TLS 证书钉扎即可成为随身副机；1:1 米家浅/深双色设计语言，默认首屏即是「管家」对话，右上角一键切换 5 标签「工程透视台」。

---

## 二、与官方 Miloco 2.0（`v2026.10.16`）核心差异一览

| 维度 | 官方 Miloco 2.0 | Miloco Next（本原型） |
|---|---|---|
| **运行载体与门槛** | Mac mini / Linux（Win 需 WSL mirrored 网络 + 防火墙）；CLI + Web 面板 + OpenClaw 聊天 | **原生 Android 一体机 App**（闲置手机插电即主机）+ 四端同核无头服务端；扫码登米家 3 步开跑 |
| **Agent 宿主** | OpenClaw / Hermes Agent 插件 | **自研独立有状态 `ButlerHarness`**，北向预留标准 MCP / A2A |
| **算力与成本** | 感知与 Agent 主要依赖云端大模型，持续产生 API 费用 | **本地 `Gemma 4 E4B` 多模态 + `128K` `Q8_0` KV + 共享 KV MTP**，支持纯本地零 AI 出网推理，端云模式由端侧门控大幅削减云端调用 |
| **决策流水线** | 规则/任务引擎 + 云端 Omni 感知 | **零模型声学门控 → 单次 Prefill 通用 `FastQA` 概率路由 → 本地共享 KV 快反 / 独立强复核 / 云端 System-2** |
| **交互与可解释性** | 管理仪表盘 + 外部聊天窗口“养成” | **1:1 米家风格四栏一体 App**，默认极简对话 + 一键切 5 标签工程台（直看送模脱敏原图、FastQA 概率条与纠偏闭环） |
| **隐私与安全底线** | 逐机位摄像头开关、云端 Token 记账 | 摄像头默认全关、像素入缓存前 16:9 涂黑、**感知休眠真正停麦熄绿点**且保留 0ms 烟感/燃气硬安防、门锁 Fail-Closed 成年审批 |
| **坦诚边界（2.0 领先处）** | 已打通官方本地中枢网关 mTLS 直控、属性推送与官方生态/宠物识别 | 洁净室独立实现，当前通过 MIoT 云端自适应快轮询（4s/15s）+ HA 局域网双驱动；**v6.1.0 已在 Android 端原生跑通小米 `MISS+CS2` + 硬件 `MediaCodec` 抽帧与本地 `mmproj` 视觉查验** |

---

## 三、架构与 Feature 升级 + 关键减法摘要

### 核心升级（含 v6.1.0 重磅更新）
- **四端统一小米摄像头拉流与端侧 `mmproj` 视觉闭环**：Linux（`FFmpeg`）与 Android（硬件 `MediaCodec` H.265/H.264 关键帧解码）共用同一套纯 Kotlin RFC 7748/8439 `MISS + CS2` 相机枢纽（`MiotMissCameraHub`）；纯本地零 AI 出网模式下自动走本地 `Gemma 4 E4B + mmproj` 完成实时画面识图与语义看护。
- **手机变身「房间临时环境耳」**：把手机放在任意房间桌面即可作为管家的临时耳朵（一键绑定房间），默认静默感知多人闲聊不插嘴、自动静默记忆（`SILENT_MEMORIZE` -> 30 天 FTS5 记忆）、需要回复时精准走该房间在线小爱音箱播报（房间级 `EchoGuard` 防自回声 + 睡眠免打扰硬拦截 + 感知休眠即刻撤回）。
- **「普通模式 ⇄ 工程模式」双模式交互与完整上下文透出**：对话顶栏一键切换；工程模式下每条对话原地展开完整 `TurnContextBreakdown`（系统提示词、工具声明、家庭记忆、历史轮次、当轮事件增量、实际送模视觉帧、System-1 Decisions 概率向量、`SILENT_MEMORIZE` 原文与 `SEMANTIC_DANGER_VERIFY` 复核详情）。
- **天气 / 公开只读联网查询与离线中国农历**：新增 `search_public_info`（离线 2020–2035 中国农历/二十四节气/法定节假日 + 公开只读汇率/百科）与 `/mcp` 只读 `get_weather`；隐私边界独立可控（`allowPublicReadOnlyTools` 控制公开只读工具是否允许向 Open-Meteo / 百度百科 / 维基百科发送简短公开查询词；彻底断网环境下 `zeroEgress` 仍保持离线农历/节假日与端侧多模态推理全功能可用）。
- **多轮工具历史零失真回放与自动驾驶「影子模式」底座**：`SessionTurnEntry` 持久化紧凑真实工具调用轨迹（彻底根治多轮控家纯文本模仿幻觉）；新增 `:server-host --observe-only --local-only --audit-dir=<dir>` 内核级零操控影子采集模式，按 `miloco_shadow_trajectory_v1` JSONL 落盘，为「收集 → 强教师复判 → 本地模型蒸馏微调」数据飞轮铺好底座。
- **三端统一原生引擎与独立进程隔离**：Android 端推理常驻独立 `:inference` 进程（同 UID + 随机 IPC Token），崩溃自愈且绝不阻塞主控与物理安防快轨。

### 刻意做掉的减法（Subtract）
1. **去掉外部 Agent 插件寄生壳**：脱离 OpenClaw / Hermes 强依赖，避免上下文污染与安装链路割裂。
2. **去掉常驻重型离线 VAD / 单麦 ASR 管线**：默认改用零模型 `AdaptiveAcousticGate` + 90s 易失内存音频直喂端侧多模态 `FastQA`，待机零模型开销、音频不落盘。
3. **去掉向量数据库与重型 JVM Agent 框架**：静态 3 层前缀吃满 Prefix KV-Cache（实测命中率 83%–87%）+ SQLite `FTS5` 零外部依赖检索。
4. **去掉默认开启摄像头、免唤醒直答与高频误唤醒词**：所有发现摄像头默认 `enabled=false`、`audioMuted=true`；仅显式唤醒词触发语音追问，彻底根除误打扰。
5. **去掉主对话页多排状态标签汤与繁琐表单**：极简 52px 顶栏 + 原地思考槽，工程诊断统一下沉到一键开关的 5 标签工程台。

更多细节与完整减法说明请见 [docs/miloco-next-handover.md](docs/miloco-next-handover.md)。

---

## 四、实机与桌面端验证数据

| 运行环境 | 模型与量化配置 | 关键实测表现 |
|---|---|---|
| **Android 真机**（Redmi K90 Pro Max · 16GB RAM · 骁龙 8 至尊版五代 Hexagon HTP0 NPU） | `gemma-4-E4B-it-Q4_0` + `mmproj-Q8_0 (audio+vision)` + `mtp-Q4_0`，`n_ctx=131072, kv=q8_0, swa_full=false, n_seq=2` | **8.3 秒冷启完成全量加载**，剩余 `MemAvailable ≈ 2.04 GB`；MTP 接受率 ~70.6%（~28 tok/s），双进程零崩溃、零 ANR |
| **Linux GPU 宿主**（NVIDIA RTX 3090 CUDA） | 同套 `Gemma 4 E4B` 三件套 + `128K` `Q8_0` KV + 共享 KV MTP | 共享 KV 回滚零漂移（`delta = 0.0`）；穿插两次 FastQA 后 Prefix KV 命中 `1190/1253` & `1220/1273`（增量 prefill 15–23ms）；MTP 143.9–155.7 tok/s |
| **端侧 100 样本日常家庭 E2E 实测**（RTX 3090 · 真实 `Gemma 4 E4B + mmproj + MTP`） | 10 大日常家庭场景（天气/历法/联网/单控/多键批量/传感/真摄像头视觉/临时环境耳/定时看护/多轮记忆/安全红线 RBAC） | **100 / 100 全部通过（0 失败）**；131K 上下文 Prefix KV 命中率 **94%–98%**，带 MTP 生成速度 **150–250 tok/s** |
| **离线仿真场景矩阵（`:eval`）** | 8 大核心居家/安防/纠偏/隐私与 20 条门控样本仿真基准 | 8/8 场景与门控基准通过：高危召回 `1.0`、难反例误报 `0.0`、身份融合与人工覆盖检测 `1.0`、校准门控过滤率 `90%` |

---

## 五、快速试用

### 方式 1：直接下载体验 Android APK（最推荐，开箱即用）
1. 前往本仓库 **[Releases](https://github.com/LeonJoeeee/miloco-next/releases)** 页面下载最新的 `miloco-next-v6.1.0-arm64-v8a.apk` 安装到 Android 10+（推荐骁龙 8 系 16GB 旗舰机或闲置机）。
2. 打开 App，选择「作为家庭主机」，无需命令行即可：
   - **纯本地试用（零 API Key）**：在「我的 → AI 引擎与模型」开启纯本地模式并导入/下载 `Gemma 4 E4B` GGUF 三件套（主模型 + `mmproj` + `mtp`），体验端侧 128K + FastQA 离线推理；
   - **接真实米家体验**：在「我的」扫码登录小米账号自动拉取全屋设备与房间，体验 1:1 米家控制、对话建档、48h/14d 气象、工程透视台与隐私休眠；
   - **接云端协同（可选）**：在「AI 引擎与模型」填入任意 OpenAI 兼容端点（小米 MiMo / OpenAI / Ollama 等）。

### 方式 2：从源码构建运行（JVM 核心 / Linux 宿主 / Android APK）

需要 **OpenJDK 21**（纯 Kotlin JVM 核心与 `:server-host` 的云端/OpenAI 兼容模式可直接运行于 Linux / macOS / Windows；内置原生 JNI 构建脚本 `scripts/build-native-inference.sh` 目前面向 **Android `arm64-v8a`** 与 **Linux `x86_64`**，macOS Metal / Windows 原生 JNI 可按相同 CMake 配置扩展）：

```bash
# 1. 运行全部纯 JVM 核心与服务端单测（秒级，无需 Android 模拟器）
./gradlew test

# 2. 构建 Android arm64-v8a + Linux x86_64 原生推理 JNI（自动检测 nvcc 编入 CUDA，设置 MILOCO_DISABLE_CUDA=1 仅编 CPU）
./scripts/build-native-inference.sh

# 3. 启动 Linux / macOS / Windows 无头家庭主机（自带 1:1 米家风格 Web UI，默认端口 18300）
cp .env.example .env   # 可选：纯本地模式下无需配置 API Key
./gradlew :server-host:installDist
./server-host/build/install/server-host/bin/server-host \
  --model-dir="$HOME/.cache/miloco/models" \
  --native-accel=auto

# 4. 构建 Android 原生 APK
./gradlew :app:assembleDebug
```

> 共享/非信任局域网部署 `:server-host` 时，建议启用 `--passcode=<密码>` 与 `--adult-pin=<4位以上审批码>`（如需局域网浏览器环境麦，请同时开启 `--tls`）。

---

## 六、项目模块结构

```text
miloco-next/
├── app/                   # 原生 Android 一体机 / 副机 App (Jetpack Compose + C++/JNI)
├── core-domain/           # 零 Android 依赖纯 Kotlin 领域模型与安全契约
├── core-storage/          # SQLite (WAL + FTS5 + incremental vacuum) 持久化层
├── core-fusion/           # 0-Token 世界黑板、双游标事件队列、冷却与审批引擎
├── core-inference/        # 统一原生 Gemma 4 / FastQA / MTP 引擎、进程隔离与弹性云路由
├── core-harness/          # 自研有状态 ButlerHarness、FastQA 决策枢纽、记忆与气象
├── core-miot/             # 洁净室 MIoT-Spec-v2 云驱动、纯 Kotlin MISS+CS2 与 HA 驱动
├── core-media-android/    # Android CameraX / AudioRecord 隐私涂黑与零模型声学门控
├── core-server/           # Ktor HTTP/WS 服务端、自签 TLS 证书钉扎与全路由 RBAC
├── server-host/           # Linux/macOS/Windows 无头宿主 + 1:1 米家移动优先 Web UI
├── eval/                  # 离线多场景评测矩阵与脱敏飞轮回放器
└── docs/                  # 完整交付说明、需求、架构与演进设计文档
```

---

## 七、开源许可与洁净室声明

- 本项目以 **[Apache License 2.0](LICENSE)** 开源发布。
- 全仓库基于公开标准协议（MIoT-Spec-v2、RFC 7748/8439/7845、标准 OAuth2/扫码会话、Home Assistant REST/WS、OpenAI 兼容接口、MCP/A2A）洁净室独立编写，不包含任何闭源厂商私有库或受非商用条款限制的外部源码。
- 原生推理运行时依赖上游开源项目 [`llama.cpp`](https://github.com/ggml-org/llama.cpp)（MIT）与 [`sherpa-onnx`](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0），构建脚本在本地按需拉取与编译。
