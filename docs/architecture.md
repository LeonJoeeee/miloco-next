# Miloco Next — 系统架构与现状边界

> 本文档是**当前代码库的真实架构总览**（一页讲清信号流、模块边界、核心不变量与已识别的真实缺口）。目标定位上 Miloco 是服务一套住宅的 **Home Agent**，面向多位成员的个人 **User Agent** 形成 **多对多（N:M）** 边界（当前已实现标准 MCP `/mcp` 与自定义 HTTP 通知委派，标准 A2A 与多对多联邦尚未实现）。过往历史方案已归档至 `docs/v4-design-final.md`、`docs/v5-living-butler-plan.md` 与 `docs/miloco-next-handover.md`。

---

## 一、端到端架构总览

```text
[物理家庭五感输入]
  ├─ 眼：纯 Kotlin MISS+CS2 (core-miot) ─▶ Linux FFmpeg / Android MediaCodec ─▶ RAM 帧缓冲 + KeyframeDiskCache
  ├─ 耳：手机临时环境耳 (AudioRecord) / Linux --mic-device / 浏览器 WS /ws/audio-in ─▶ AdaptiveAcousticGate + EchoGuard ─▶ 90s 易失 RAM PCM
  └─ 神经：MIoT-Spec-v2 自适应轮询 (4s/15s) / HA WS + 厨电状态机 + Open-Meteo 气象
                                    │
                                    ▼
[内核融合与存储层] core-fusion + core-storage (纯 JVM，零 Android 依赖)
  ├─ 双游标 EventQueue (gateSeq / butlerSeq) + 0-Token WorldBlackboard
  ├─ 冷却账本 (30m 人工接管退让)、高危审批队列 (Fail-Closed)、物理硬安防 0ms 快轨
  └─ SQLite (WAL + FTS5 + incremental_vacuum) + 原负载 SHA-256 完整性校验与加密迁移
                                    │
                                    ▼
[认知与决策层] core-inference + core-harness
  ├─ UnifiedNativeInferenceEngine (llama.cpp + libmtmd + 共享 KV MTP)
  │    └─ 同一 C++/JNI 底座适配：Android 骁龙 Hexagon HTP NPU (:inference 独立进程) | Linux CUDA | Linux CPU
  ├─ System-1：FastQaDecisionRouter (单次 Prefill 共享 KV 多问概率路由)
  ├─ System-2：ButlerHarness (单槽 seq_id=1 稳定前缀、跨渠道隔离、独立免打扰、RiskRouter 独立强复核)
  └─ 工具与记忆：控家 / 查图 / 音箱 / 气象 / 离线农历与公开只读查询 / 情景认知板 / L1-L3 记忆 / DreamingJob
                                    │
                                    ▼
[宿主与北向接口] core-server + app + server-host
  ├─ Android 原生一体机 / 副机 App (:app Jetpack Compose，普通/工程双模式)
  ├─ Linux / macOS / Windows 无头主机 (:server-host + 1:1 米家风 Web UI / PWA)
  └─ Ktor HTTP/WS + 自签 TLS 证书钉扎 + 全路由 RBAC + 标准 MCP (/mcp) 与自定义 HTTP 通知委派（标准 A2A 待规划）
```

---

## 二、Gradle 多模块边界

除 `:app` 与 `:core-media-android` 外，其余 **9 个模块均保持零 Android SDK 依赖的纯 Kotlin/JVM 构建**，支持开发机秒级单测与四端复用：

| 模块 | 职责边界 |
|---|---|
| `:core-domain` | 领域模型、安全契约、US AQI 确定性分档、官方 Fork 接口（`HomeDriver`、`CameraSource`、`InferenceBackend` 等） |
| `:core-storage` | SQLite 持久化（WAL/FTS5）、`KeyframeDiskCache`、原负载 SHA-256 完整性校验与旧隐私遮罩安全迁移 |
| `:core-fusion` | 0-Token `WorldBlackboard`、双游标事件队列、人工接管冷却、审批队列、快照导入帧清理回调与代际防竞态 |
| `:core-miot` | Apache-2.0 洁净室 MIoT-Spec-v2 云驱动、纯 Kotlin `MISS+CS2` 加密拉流客户端、Home Assistant 驱动 |
| `:core-inference` | `UnifiedNativeInferenceEngine`、跨进程 `:inference` IPC 封装、模型包校验管理、`ResilientLlmRouter` |
| `:core-harness` | `ButlerHarness`、`PromptAssembler`、`FastQaDecisionRouter`、`RiskRouter`、`WeatherService`、`PublicInfoService`、`DreamingJob` |
| `:core-media-android` | Android `CameraX` / `MediaCodec` H.265 关键帧解码、`VisionFrameGatePipeline`、`AudioRecord` 声学门控 |
| `:core-server` | `MiotMissCameraHub`、Ktor HTTP/WS 路由、自签 TLS 证书钉扎、全路由 RBAC、MCP `/mcp` |
| `:server-host` | 桌面无头宿主（`FFmpeg` 解码、宿主机麦、`ShadowObservationRecorder` 影子采集）与 1:1 米家风 Web UI |
| `:app` | 原生 Android 一体机/副机 UI、C++/JNI 原生引擎编译与 `:inference` 独立进程宿主 |
| `:eval` | 离线多场景仿真基准与脱敏轨迹回放器 |

---

## 三、已落地的 Harness v2 核心机制（Slice 1）

1. **单槽 `seq_id = 1` Prefix KV-Cache 稳定**：成年人 `TEXT_CHAT` 与 `AMBIENT_AUDIO` 共享字节级完全一致的 `FULL_BUTLER_TOOLS` 工具声明前缀（环境语音限制由执行端 `RBAC_DENIED` 守门）；仅已有独立 `<caller_boundary>` 的 `CHILD`/`GUEST` 隐藏写类与隐私工具。
2. **跨渠道结构化隔离与 TTS 安全截断**：`SessionTurnEntry` 持久化 `inputChannel` 与 `sourceRoomId`（兼容旧表行）；向 `AMBIENT_AUDIO` 回放历史（含压缩后的 `HandoverBriefing`）时剥离 `TEXT_CHAT` 的 `QUEUED_FOR_ADULT_APPROVAL` 审批回执与引导语；两处口播回退统一改用 `truncateForSpokenTts(36)` 按句末/子句标点安全截断。
3. **独立免打扰与状态机防空转**：`RoomSituation.residentDndUntilMs` 独立于视觉字段，FastQA 视觉刷新永不覆写；`PASSIVE_OBSERVER` 修复分支序并在写状态成功后单步确定性结案；审批挂起与已执行去重集合分离，重试不再误报「已成功执行」。
4. **隐私遮罩全栈清零 + 3 项兼容防回归**：已全链路删除 `PrivacyMask` 与涂黑画板，严格保留物理镜头休眠检测与一键感知休眠总闸；旧备份先对原负载做 SHA-256 完整性校验再迁移，非空旧遮罩机位升级自动复位 `allowKeyframeEgress = false`（桌面与手机端均可手动重开），导入快照与删机位均受独立回调和代际校验保护。
5. **JNI 双向安全 UTF-16 编码**：`miloco_native_inference.cpp` 改用 `GetStringChars`/`NewString`，根治 4 字节 Emoji 乱码与 Android CheckJNI 崩溃风险。

---

## 四、当前已明确识别的 4 个核心架构与验证缺口（Honest Known Gaps）

后续推进必须围绕以下真实硬伤排优先级，而非继续堆外围功能：

1. **Gap 1（P0 · 真机「眼」与「耳」端到端尚未验收）**：
   - Linux 宿主已实测跑通真实书房小米摄像头 `MISS+CS2` + `FFmpeg` 拉流；但 **Android 真机上的「小米摄像头 `MISS+CS2` + `MediaCodec` + 本地 `mmproj` 识图」** 以及 **「手机放桌面充当房间临时环境耳 → 真实语音感知 → 同房小爱音箱回复」** 尚未在 Leon 真实手机与书房环境中端到端验收闭环。
2. **Gap 2（P1 · 记忆采集与 `DreamingJob` 架构割裂）**：
   - 现状 `SILENT_MEMORIZE` 只能由模型吐出一句纯文本后由硬编码盲写入 `conversationNotes` + 扁平 `FTS5` 流水，无法区分人物 Profile、房间状态、日程或家规；
   - 现状 `DreamingJob`（`EpistemicMemoryAndDreaming.kt`）仍是**纯规则计数器（未调用 LLM）**，仅做 3 天晋升、10 次规则提案与数据库清理，根本不消费白天记下的流水、也不向人物档案与结构化记忆归档。**需要重新从第一性原理设计统一的「白天感知 → 记忆分拣 → 夜间 LLM Dreaming 整理」闭环。**
3. **Gap 3（P1 · 隐私与互联契约尚有 2 处代码待对齐）**：
   - `EgressPolicy.allowPublicReadOnlyTools` 当前默认为 `true`（未开启 `zeroEgress` 时同步米家住宅坐标会自动向 Open-Meteo 拉取天气），尚未收敛为显式二次授权；
   - 北向目前仅实现标准 MCP `/mcp` 与自定义 HTTP 通知委派，面向多对多 Home Agent ↔ User Agent 的标准 A2A 互联尚未实现。
4. **Gap 4（P2 · 声画时空对齐尚未落地）**：
   - 当前摄像头侧只保留单槽最新帧；「指着空调说『管家把这个关了吧』」需要 10 秒纯内存压缩 Annex-B GOP 环缓 + 按语音时间窗按需局部解帧 + 无覆盖帧显式返回 `NO_FRAME_IN_TIME_WINDOW`（规划为后续专项）。

---

## 五、官方 Fork 零侵入扩展点

所有厂商私有协议均隔离在 `:core-domain` 接口之外，官方分支可直接注入而无需改动 `:core-harness` 或 UI：
- `HomeDriver`（替换本地中枢 mTLS 直控 / 属性推送）
- `CameraSource` / `CameraKeyframeDecoder`（替换官方私有 P2P 拉流 SDK）
- `InferenceBackend` / `SpeechTranscriber`（替换平台系统级端侧推理或离线 ASR）
- 北向个人主助手扩展缝隙（当前已有 MCP `/mcp` 与自定义 HTTP 通知回调，后续规划统一多对多 User Agent / A2A 适配接口）
