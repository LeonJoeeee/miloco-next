# Miloco Next — 系统架构与现状边界

> 本文档是**当前代码库的真实架构总览**（截至 Miloco Harness v3 `2afc6eb`，一页讲清信号流、模块边界、核心不变量与当前真实边界）。目标定位上 Miloco 是服务一套住宅的 **Home Agent**，面向多位成员的个人 **User Agent** 形成 **多对多（N:M）** 边界（当前已实现标准 MCP `/mcp` 与自定义 HTTP 通知委派，标准 A2A 与多对多联邦尚未实现）。过往历史方案已归档至 `docs/v4-design-final.md`、`docs/v5-living-butler-plan.md` 与 `docs/miloco-next-handover.md`。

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
  ├─ VolatileSessionAudioCache (纯 RAM 历史语音环缓 + 代际号，支持 GET /api/audio/{audioId})
  ├─ 冷却账本 (30m 人工接管退让)、高危审批队列 (Fail-Closed)、物理硬安防 0ms 快轨
  └─ SQLite (WAL + FTS5 + incremental_vacuum) + 原负载 SHA-256 完整性校验与加密迁移
                                    │
                                    ▼
[认知与决策层] core-inference + core-harness (Miloco Harness v3)
  ├─ UnifiedNativeInferenceEngine (llama.cpp + libmtmd + 共享 KV MTP + 128K Q8_0 KV)
  │    ├─ 同一 C++/JNI 底座适配：Android 骁龙 Hexagon HTP NPU (:inference 独立进程) | Linux CUDA | Linux CPU
  │    ├─ 双槽 seq_id=1(热前缀) / seq_id=0(续聊) 有序多模态 KV 复用 + <__media__> 锁定尾置 (END)
  │    └─ Conformer 音频 240 ms 尾静音余量自动补齐（防止紧切 VAD/TTS 截断尾音节）
  ├─ System-1：FastQaDecisionRouter (单次 Prefill 共享 KV 多问概率路由 + p_need_think 原生开关)
  ├─ System-2：ButlerHarness + PromptAssembler (L1a Charter + 16 组规范 Few-Shots + L1b 住宅锚点 + L2 交接简报 + L3 动态快照/多轮原声)
  ├─ 会话治理：SessionCompactor (真 LLM 语义 /compact + 14 天 EPISODE_ARCHIVE) + 5 层原子 /clear
  └─ 记忆闭环：白天结构化 SILENT_MEMORIZE + 夜间/手动 4 阶段真 LLM DreamingJob (/dreaming) + RiskRouter 独立复核
                                    │
                                    ▼
[宿主与北向接口] core-server + app + server-host
  ├─ Android 原生一体机 / 副机 App (:app Jetpack Compose，普通/工程双模式 + /clear /compact /dreaming + 记忆整理卡片)
  ├─ Linux / macOS / Windows 无头主机 (:server-host + 1:1 米家风 Web UI / PWA)
  └─ Ktor HTTP/WS + 自签 TLS 证书钉扎 + 全路由 RBAC + 标准 MCP (/mcp) 与自定义 HTTP 通知委派（标准 A2A 待规划）
```

---

## 二、Gradle 多模块边界

除 `:app` 与 `:core-media-android` 外，其余 **9 个模块均保持零 Android SDK 依赖的纯 Kotlin/JVM 构建**，支持开发机秒级单测与四端复用：

| 模块 | 职责边界 |
|---|---|
| `:core-domain` | 领域模型、安全契约、US AQI 确定性分档、官方 Fork 接口（`HomeDriver`、`CameraSource`、`InferenceBackend` 等） |
| `:core-storage` | SQLite 持久化（WAL/FTS5）、`VolatileSessionAudioCache`、`KeyframeDiskCache`、原负载 SHA-256 完整性校验 |
| `:core-fusion` | 0-Token `WorldBlackboard`、双游标事件队列、人工接管冷却、审批队列、快照导入帧清理回调与代际防竞态 |
| `:core-miot` | Apache-2.0 洁净室 MIoT-Spec-v2 云驱动、纯 Kotlin `MISS+CS2` 加密拉流客户端、Home Assistant 驱动 |
| `:core-inference` | `UnifiedNativeInferenceEngine`、跨进程 `:inference` IPC 封装、模型包校验管理、`ResilientLlmRouter` |
| `:core-harness` | `ButlerHarness`、`PromptAssembler`、`ButlerFewShots`、`FastQaDecisionRouter`、`SessionCompactor`、`DreamingBatch`、`RiskRouter`、`WeatherService`、`PublicInfoService` |
| `:core-media-android` | Android `CameraX` / `MediaCodec` H.265 关键帧解码、`VisionFrameGatePipeline`、`AudioRecord` 声学门控 |
| `:core-server` | `MiotMissCameraHub`、Ktor HTTP/WS 路由（含 `/api/audio/{audioId}`、`/api/dreaming/run`、`/api/dreaming/last`）、自签 TLS 证书钉扎、全路由 RBAC、MCP `/mcp` |
| `:server-host` | 桌面无头宿主（`FFmpeg` 解码、宿主机麦、`ShadowObservationRecorder` 影子采集）与 1:1 米家风 Web UI |
| `:app` | 原生 Android 一体机/副机 UI（含 `MiDreamingReportCard` 与会话清除折叠边界）、C++/JNI 原生引擎编译与 `:inference` 独立进程宿主 |
| `:eval` | 离线多场景仿真基准与脱敏轨迹回放器 |

---

## 三、已落地的 Miloco Harness v3 核心架构（Slices 1–5）

1. **Slice 1 · 精简 Charter + 16 组规范 Few-Shots + `END` 媒体尾置（`45dfefd`）**：
   - 将 Layer-1 系统消息拆分为 **Layer-1a（`<system_charter>`）→ 16 组真实 `<|tool_call>` 协议多轮 Few-Shots（全部使用 `甲室/乙室/丙室` 与 `demo_*` 虚拟命名空间，零真实设备污染）→ Layer-1b（`isStaticContext` 本户静态设备/档案锚点）**，全部稳态常驻 `seq_id=1` 前缀 KV Cache；
   - `formatGemma4MultimodalOrderedPrompt` 锁定 `<__media__>` 尾置（`END`），消除原生工具调用在图文/音文交错时的协议错位；
   - 成年人 `TEXT_CHAT` 与 `AMBIENT_AUDIO` 共享字节级一致的 `FULL_BUTLER_TOOLS` 前缀，避免渠道切换驱逐前缀缓存。
2. **Slice 2 · 多轮原生音频历史 + 有序多模态 KV 复用 + 轮内思考保留（`89df083`）**：
   - `VolatileSessionAudioCache` 纯内存保存近轮原声 PCM（带代际号防跨 `/clear` 竞态），按真实时序交错回放至原生多模态 prompt；提供受鉴权 `GET /api/audio/{audioId}`（RIFF WAV）供 App 原声回放；
   - `miloco_native_inference.cpp` 升级有序多模态 `seq_id=1`（静态热前缀 + 已钉选历史音频）/ `seq_id=0`（轮内续推）前缀复用与 `240 ms` Conformer 尾静音余量自动补齐（不改动 Kotlin 原始字节与 SHA-256 键）；
   - 轮内多步工具循环完整保留 `<|channel>thought` 思维链；No-Think 空口承诺升级 Think 时干净回滚至真实用户轮，杜绝幻觉参数毒化。
3. **Slice 3 · 真 LLM 语义 `/compact` 与 5 层会话 `/clear`（`c566a83`）**：
   - `SessionCompactor` 优先调用本地/配置的 LLM（含退休轮次历史原声，且含本地原声时强制 `zeroEgress=true`）将旧对话蒸馏为渠道隔离的 `HandoverBriefing`（`publicSessionSummary` / `publicOpenCommitments` / `adultAppOnlyNotes`），在推理不可用或输出不可解析时降级为确定性摘要，并在存在可归档事实时原子写入 14 天 TTL 的 `EPISODE_ARCHIVE` 供夜间 Dreaming 消费；解析层兼容结构化 JSON 字段形态（含对象数组高亮）与未来跨时段设备待办保留；
   - `/clear` 在 SQLite 单事务内原子提交会话删除与 `session:clear` 审计边界，随后依次清空情景板闲聊脉络、递增 `VolatileSessionAudioCache` 代际并触发原生 KV Reset（独立推理进程重置失败不会回滚已提交的持久层清除），同时在 App 聊天页折叠历史记录。
4. **Slice 4 · 白天结构化分拣 + 夜间/手动 4 阶段真 LLM `/dreaming`（`b3a41ba`）**：
   - 白天 `SILENT_MEMORIZE` 升级为结构化短期线索采集；`DreamingJob` + `DreamingBatch` 实现 4 阶段真 LLM 整理流水线（Gather → Dedup/Merge → Promotion & Pruning → Structured Profile Suggestions），严格维持 `adultOnly` 成年 App 私有记忆与公共 Layer-1/环境语音的物理隔离；
   - 提供 `/dreaming` 斜杠命令与 `POST /api/dreaming/run`（均仅限 `ADMIN`）、`GET /api/dreaming/last`（向已鉴权成年住户 `ADMIN`/`MEMBER` 开放查看，`CHILD`/`GUEST` 拒绝）及 Android `MiDreamingReportCard` 整理卡片，支持空增量幂等短路。
5. **Slice 5 · 100 场景真实端到端评测体系、延迟治理与强教师全量审校（`2afc6eb`）**：
   - 建成 10 大类 × 10 题共 `S01..S100` 模块化真实端到端评测体系（含 11 段真实 WAV 与实拍 JPEG、双卡加权并行运行器 `scripts/run-e2e100-workers.sh` 与全量指标落盘）；
   - 落地 Prefill-for-Decode（瞬时单轮上下文注入、跨轮设定漂移对照 `collectDriftedSessionControls`、永久档案写入硬护栏、纯文本 ASR 模糊同音词自动切 Think 与多工具并行调用）；高内存机型（如 16GB RAM 手机及桌面 CUDA 卡）验证保持完整 `128K Q8_0 KV`（低内存 Android 机型自动从 `32K`/`8K` 起步，分配失败或后端拒绝 `Q8_0` 时安全退级至 `F16`）。

---

## 四、当前真实边界与后续路线（Honest Known Gaps）

原架构文档中的 **Gap 2（记忆采集与 Dreaming 割裂）** 已在 Harness v3 中完整闭环；**Gap 1（真机眼/耳端到端）** 已在 Redmi K90 Pro Max 上分阶段实测验证「Android `MISS+CS2 → MediaCodec → mmproj` 识图（`09dbc86`，7.57 s 准确识别书房 2 人）」「远场调试 WAV 注入 → `HTP0` FastQA → 同房小爱播报（`c161c44`）」「`2afc6eb` `HTP0 128K` 调试 WAV 注入 → 原生音频实时报温 + `/api/audio/{audioId}` + `/compact` + `/dreaming` + `/clear`」，但**手机放桌面直接走 `AudioRecord` 实时收音 → 同房音箱自然对话闭环**尚待在真实非静音白天环境下单独补验。当前保留的真实边界如下：

1. **Gap 1（P1 · 原生 KV 进阶复用）**：
   - 当前原生层保留单热前缀槽 `seq_id=1`（Fast 模式）；当单轮切入 Think 模式（`<|think|>` 启用）或 `/compact` 后重置会话 KV 时，需重新 Prefill 静态前缀。后续可扩展 C++ `seq_id=2` 独立 Think 前缀槽与 `/compact` 仅截断动态后缀、保留 Layer-1 静态前缀的能力（权衡移动端 DMA/VRAM 预算）。
2. **Gap 2（P1 · Android HyperOS `dmabuf` 内存治理策略）**：
   - Redmi K90 Pro Max 实机已长期稳定跑通 `128K Q8_0 KV + mmproj + MTP`，但在手机重度多开后台应用时 HyperOS 可能触发 `dmabuf` 强杀。保持默认 `128K` 完整能力（面向未来家用主机形态），Android 端后台空闲卸载策略待按实际驻留习惯评估。
3. **Gap 3（P1 · 隐私默认开关与多对多互联）**：
   - `EgressPolicy.allowPublicReadOnlyTools` 当前默认为 `true`（未开启 `zeroEgress` 时同步住宅坐标会拉取 Open-Meteo 气象），尚未收敛为显式二次授权；
   - 北向已提供标准 MCP `/mcp` 与自定义 HTTP 通知委派，面向多对多 Home Agent ↔ User Agent 的标准 A2A 协议尚未实现。
4. **Gap 4（P2 · 声画时空对齐）**：
   - 当前摄像头保留单槽最新帧；「指着空调说『管家把这个关了吧』」需 10 秒纯 RAM 压缩 Annex-B GOP 环缓 + 按语音时间窗按需局部解帧 + 无覆盖帧显式返回 `NO_FRAME_IN_TIME_WINDOW`。

---

## 五、官方 Fork 零侵入扩展点

所有厂商私有协议均隔离在 `:core-domain` 接口之外，官方分支可直接注入而无需改动 `:core-harness` 或 UI：
- `HomeDriver`（替换本地中枢 mTLS 直控 / 属性推送）
- `CameraSource` / `CameraKeyframeDecoder`（替换官方私有 P2P 拉流 SDK）
- `InferenceBackend` / `SpeechTranscriber`（替换平台系统级端侧推理或离线 ASR）
- 北向个人主助手扩展缝隙（当前已有 MCP `/mcp` 与自定义 HTTP 通知回调，后续规划统一多对多 User Agent / A2A 适配接口）
