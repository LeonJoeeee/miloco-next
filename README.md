# Miloco Next

> **面向普通家庭的低成本、强隐私、高可靠家庭管家洁净室原型：端侧多模态本地推理（Gemma 4 E4B）+ 自研独立 Harness + 四端同核（原生 Android App / Linux·macOS·Windows 无头服务端）**

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20Linux%20%7C%20macOS%20%7C%20Windows-green.svg)](#四快速试用与源码构建)

**Miloco Next** 旨在让普通人也能低成本拥有一个**绝对保护隐私、极可靠**的家庭管家（Home Agent）——它清醒接受自身没有物理双手（炒不了菜），但发挥真人管家做不到的优势：**同时在多个房间拥有眼和耳、7×24 清醒守候、一天 90% 的时间保持隐身**；在架构定位上严格区分「家庭管家（服务一套房里的全家人）」与「个人助手（User Agent）」的**多对多（N:M）关系**（一个管家对接多位家人的 User Agent，一个人的 User Agent 也可对接多套房子的多个管家）。

> **阶段归档与核心参考文档（推荐先看这两份）**：
> - **[《Miloco 宏观架构与产品定位》](docs/macro-architecture.md)**：从「智能变便宜」出发，梳理 6 条客观物理与人性定律、4 项核心 ADR（双实体 Context 隔离与可折叠、双向 A2A 薄信封协议、物理隐私边界与渐进式信任、先云端强脑跨过门槛后回切本地）以及《优秀管家的行为标准手册》。
> - **[《原来 Decisions 还可以这么用》](docs/decisions-and-harness-retrospective.md)**：从提升 Agent Harness 整体表现的宏观逻辑出发，分享如何用一次纯 Prefill、零生成的多问 Decisions，一口气解决「要不要管、端云与强弱/快慢模型分级路由、按需装配上下文（干掉多余只读 Tool Call）、记忆准入」等一整串极难处理的决策。
>
> **面向人群与当前真实状态声明**：本项目的终局是服务所有普通消费者，**当下原型阶段面向极客与开发者**。项目目前已完成端侧 NPU 45–54 tok/s 无损提速、Harness v2/v3/v4 全链路迭代、纯听觉极简核 `:core-ear` 实验与真机验证并暂时归档。完整系统模块边界与历史演进见 [docs/architecture.md](docs/architecture.md) 与 [docs/requirements.md](docs/requirements.md)。

---

## 一、最核心的三件事

1. **端侧本地多模态底座（`Gemma 4 E4B` + `FastQA` 门控 + 共享 KV `MTP`）**
   - 自研基于 `llama.cpp + libmtmd + 共享 KV MTP` 的三端统一原生引擎（`UnifiedNativeInferenceEngine`），一套 C++/JNI 底座适配 **Android 骁龙 Hexagon HTP NPU（`arm64-v8a`）**、**Linux NVIDIA CUDA GPU** 与 **Linux x86 CPU**。
   - 在 16GB 旗舰安卓手机（Redmi K90 Pro Max，骁龙 8 至尊版五代 HTP0 NPU）上已实测加载 **`Gemma 4 E4B`（音频 + 视觉 `mmproj`）+ 共享 KV MTP + `128K` `Q8_0` 上下文**：8.3 秒冷启加载、剩余可用内存约 2.04 GB、MTP 解码约 28 tok/s；支持**纯本地零 AI 出网**或**端云协同**自由切换。
   - 引入单次 Prefill 共享 KV 多问 `FastQA` 门控（System-1），并与长会话主脑（System-2）共用单槽 `seq_id = 1` 固定前缀缓存。

2. **脱离外部聊天插件，自研独立有状态 `ButlerHarness`**
   - 不寄生于 OpenClaw / Hermes 插件，当前北向提供标准 **MCP（`/mcp`）** 与自定义 HTTP 主动通知委派（标准 A2A 多对多联邦接口在规划中）。
   - 内置纯 Kotlin/JVM 核心状态机：双游标因果事件队列、0-Token 世界黑板、跨渠道结构化会话隔离（App 文字 / 现场语音 / 被动旁听）、独立免打扰有效期（抗视觉刷新覆盖）、人工接管 30 分钟退让冷却、厨电腔体温度隔离、48h/14d 气象（含 US EPA 6 级 US AQI）、离线农历与公开只读查询，以及门锁 Fail-Closed 成年审批与独立强复核（`RiskRouter`）。

3. **四端同核、原生一体（Android App + 桌面无头服务端）**
   - 同一套纯 Kotlin/JVM 核心同时编译为 **原生 Android 一体机/副机 App（`:app`）** 与 **Linux / macOS / Windows 无头服务端（`:server-host` + 1:1 米家风格移动优先 Web UI / PWA）**。
   - 默认首屏为极简「管家」对话，顶栏一键切换「普通模式 ⇄ 工程模式」，可透明查看完整上下文组成、工具调用轨迹与实际送模视觉证据。

---

## 二、核心架构能力与刻意做掉的减法

### 核心能力（标注真实成熟度）
- **Linux 宿主五感联调（已实机验证）**：纯 Kotlin RFC 7748/8439 `MISS+CS2` + `FFmpeg` 真实小米摄像头抓拍与 MJPEG 实流、33 台真实米家设备同步与多键开关分键控制、单房小爱音箱播报、本地 `--observe-only` 影子轨迹采集。
- **Android 端原生能力（算力已验证，真实家五感联调收口中）**：独立 `:inference` 进程隔离、骁龙 HTP0 NPU 128K+MTP 本地推理、硬件 `MediaCodec` H.265 关键帧解码接入与「手机临时环境耳」框架已就位，真机真实摄像头识图与房间实声链路正在作为最高优先级实测收口。
- **架构演进待攻克项（坦诚列出）**：① 记忆写入与夜间 `DreamingJob` 尚处于规则计数阶段，需统一重构为 LLM 驱动的「白天感知 → 分类归档 → 夜间整理」闭环；② 针对「指着电器说『把这个关了吧』」的 10 秒纯内存压缩 GOP 声画时空对齐待落地。

### 刻意做掉的减法（Subtract）
1. **彻底去掉摄像头像素涂黑 / 隐私遮罩**：高复杂度低价值，已全栈清零；严格保留 **摄像头默认全关**、**物理镜头休眠检测**、**全屋一键感知休眠（停麦熄绿点且保硬安防）** 与 **门锁 Fail-Closed 成年审批** 四条硬底线。
2. **去掉外部 Agent 插件壳与端侧向量库**：静态前缀 KV-Cache + SQLite `FTS5` 替代重型向量库与外挂聊天插件。
3. **去掉重造米家硬规则引擎**：100% 确定性规则与物理烟感/燃气/水浸联动留在米家中枢原生执行，物理故障隔离。
4. **去掉脆弱关键词工具拦截**：保护 `seq_id = 1` 成年人工具前缀字节稳定，不靠正则拦截 `ask_via_speaker`。

---

## 三、当前真实测试与实测数据

| 验证项 | 运行环境 | 当前真实结果 |
|---|---|---|
| **全仓 JVM + Android 单测与构建** | `leonserver`（OpenJDK 21） | `./gradlew test :app:assembleDebug :server-host:installDist` 全绿 |
| **Android 真机端侧推理算力** | Redmi K90 Pro Max（16GB · 骁龙 8 至尊版五代 HTP0 NPU） | `Gemma 4 E4B` + `mmproj` + `MTP` + `128K` `Q8_0` KV：8.3s 冷启加载、余内存 ~2.04 GB、~28 tok/s |
| **Linux GPU 推理与 KV 复用** | NVIDIA RTX 3090 CUDA | 共享 KV 回滚零漂移（`delta = 0.0`），带 MTP 生成 **145–206 tok/s**，跨轮前缀缓存稳定命中 |
| **100 题本地模型端到端评测** | RTX 3090 · 本地 `Gemma 4 E4B` | 正在从含旧契约/泄题的初版套件重构为 100% 零泄题真模型 + 独立强教师 6 分类审阅（排在 P0 真机眼耳验收之后收敛） |
| **Android 真机真实摄像头 + 房间环境耳** | 真实手机 + 真实书房小米摄像头 | **待真机端到端验收（当前绝对最高优先级）** |

---

## 四、快速试用与源码构建

需要 **OpenJDK 21**（纯 Kotlin JVM 核心与 `:server-host` 在云端 OpenAI 兼容网关模式下可直接运行于 Linux / macOS / Windows；如需构建原生推理 JNI，需本机 CMake/C++ 工具链及 Android NDK，并将自备的 `Gemma 4 E4B` GGUF 三件套主模型 + `mmproj` + `mtp` 放入 `--model-dir` 目录；未配置模型目录且未配置 `.env` 网关时服务仍可启动 Web UI，但对话推理处于未配置状态）：

```bash
# 1. 运行全部纯 JVM 核心与服务端单测
./gradlew test

# 2. （可选，本地推理时）构建 Android arm64-v8a + Linux x86_64 原生 JNI（检测 nvcc 自动编 CUDA，MILOCO_DISABLE_CUDA=1 仅编 CPU）
./scripts/build-native-inference.sh

# 3. 启动无头家庭主机（自带 1:1 米家风格 Web UI，默认端口 18300）
cp .env.example .env   # 可选：配置任意 OpenAI 兼容端点；纯本地模式需在 --model-dir 放置 Gemma 4 GGUF 三件套
./gradlew :server-host:installDist
./server-host/build/install/server-host/bin/server-host \
  --model-dir="$HOME/.cache/miloco/models" \
  --native-accel=auto

# 4. 构建 Android 原生 Debug APK
./gradlew :app:assembleDebug
```

> 安全提示：`:server-host` 默认监听 `0.0.0.0:18300` HTTP（启用 `--tls` 仅新增 HTTPS 端口，仍会保留 HTTP 监听）。在共享/非信任局域网下请开启 `--passcode` + `--adult-pin`，并通过 Tailscale 或仅暴露 HTTPS 的反向代理访问，勿直接暴露明文 HTTP 端口。

---

## 五、项目模块结构与文档导航

```text
miloco-next/
├── app/                   # 原生 Android 一体机 / 副机 App (Jetpack Compose + C++/JNI)
├── core-domain/           # 零 Android 依赖领域模型、安全契约与扩展接口
├── core-storage/          # SQLite (WAL + FTS5) 持久化、KeyframeDiskCache 与备份迁移
├── core-fusion/           # 0-Token 世界黑板、双游标事件队列、冷却与审批引擎
├── core-inference/        # 统一原生 Gemma 4 / FastQA / MTP 引擎、进程隔离与弹性路由
├── core-harness/          # ButlerHarness、FastQA 门控、记忆、气象与公开只读工具
├── core-miot/             # 洁净室 MIoT-Spec-v2、纯 Kotlin MISS+CS2 与 HA 驱动
├── core-media-android/    # Android CameraX / MediaCodec 解码与零模型声学门控
├── core-server/           # Ktor HTTP/WS 服务端、自签 TLS 证书钉扎、RBAC 与 MCP
├── server-host/           # Linux/macOS/Windows 无头宿主 + 1:1 米家移动优先 Web UI
├── eval/                  # 离线多场景评测矩阵与脱敏飞轮回放器
└── docs/                  # 需求规范 (requirements.md)、架构边界 (architecture.md) 与演进计划
```

核心文档：
- 纯粹用户需求与设计理念：[docs/requirements.md](docs/requirements.md)
- 当前系统架构、模块边界与已知缺口：[docs/architecture.md](docs/architecture.md)

---

## 六、开源许可与洁净室声明

- 本项目以 **[Apache License 2.0](LICENSE)** 开源发布。
- 全仓库基于公开标准协议（MIoT-Spec-v2、RFC 7748/8439/7845、标准 OAuth2/扫码会话、Home Assistant REST/WS、OpenAI 兼容接口、MCP/A2A）洁净室独立编写，不包含任何闭源厂商私有库或受非商用条款限制的外部源码。
- 原生推理运行时依赖上游开源项目 [`llama.cpp`](https://github.com/ggml-org/llama.cpp)（MIT）与 [`sherpa-onnx`](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）。
