# Miloco Next — 系统架构与现状边界

> 本文档是**当前代码库的真实架构总览**（截至 Miloco Harness v4，一页讲清信号流、模块边界、核心不变量与当前真实边界）。目标定位上 Miloco 是服务一套住宅的 **Home Agent**，面向多位成员的个人 **User Agent** 形成 **多对多（N:M）** 边界（当前已实现标准 MCP `/mcp` 与自定义 HTTP 通知委派，标准 A2A 与多对多联邦尚未实现）。过往历史方案已归档至 `docs/v4-design-final.md`、`docs/v5-living-butler-plan.md` 与 `docs/miloco-next-handover.md`。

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
  ├─ VolatileSessionAudioCache (纯 RAM 历史语音环缓 + 代际号) + AmbientAudioRingBuffer (分房 5 分钟纯 RAM 旁听音频环缓)
  ├─ 冷却账本 (30m 人工接管退让)、高危审批队列 (Fail-Closed)、物理硬安防 0ms 快轨
  └─ SQLite (WAL + FTS5 + incremental_vacuum，含 ambient_logs / ambient_logs_fts 每日旁听文本流) + 原负载 SHA-256 完整性校验
                                    │
                                    ▼
[认知与决策层] core-inference + core-harness (Miloco Harness v4)
  ├─ UnifiedNativeInferenceEngine (llama.cpp + libmtmd + 共享 KV MTP + 128K Q8_0 KV)
  │    ├─ 同一 C++/JNI 底座适配：Android 骁龙 Hexagon HTP NPU (:inference 独立进程) | Linux CUDA | Linux CPU
  │    ├─ 双槽 seq_id=1(热前缀) / seq_id=0(续聊) 有序多模态 KV 复用 + <__media__> 锁定尾置 (END) + 240 ms Conformer 尾静音余量
  │    └─ 无锁原子后台抢占 ScopedLiveWaiter：实时 FastQA <500ms 抢占后台蒸馏/Dreaming，后台收尾原子清空 seq_id=0 不碰 seq_id=1
  ├─ System-1：FastQaDecisionRouter (媒体前置内联标签 + 因子化单波 6 题并行 <=256 tok + 灰区 Pass-2 同步画面仅做否决)
  ├─ System-2：ButlerHarness + PromptAssembler (L1a Charter + 19 组含 IGNORED Few-Shots + L1b 受众安全住宅锚点 + L1c 每日 <ambient_log> + L2 交接简报 + L3 动态快照/多轮原声/SWA-512 近期锚点)
  ├─ 持续旁听闭环：AmbientConversationDigestWorker (静默/长聊后台蒸馏写入 SQLite <ambient_log>，Fail-Closed adultOnly + home_epoch 原子校验) + 120s 唤醒前短窗原声接力
  ├─ 会话治理：SessionCompactor (真 LLM 语义 /compact + <32K 多批无折叠压缩 + 14 天 EPISODE_ARCHIVE) + 5 层原子 /clear (推进热水位不删永久日志)
  └─ 记忆闭环：云端优先/本地兜底 4 阶段真 LLM DreamingJob (/dreaming，汇总 7 天未整理 ambient_logs) + RiskRouter 独立复核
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

## 三、已落地的 Miloco Harness v4 核心架构（承接 v3 Slices 1–5，新增 v4 Slices 0–E）

在 Harness v3（精简 Charter + 规范 Few-Shots + 多轮原生音频热 KV + 真 LLM `/compact`/`/clear`/`/dreaming` + 100 题真实端到端基准）基础上，Harness v4 围绕「零误唤醒、单波低延迟、先看图防盲操、全天候持续听觉记忆」完成了 5 个垂直切片重构：

1. **Slice 0 + A · `HomeBrainBenchmark` 6 轴评测与环境语音语义解耦（`3af5c20`）**：
   - 建立 `HomeBrainBenchmarkTest`（误唤醒、真唤醒、视觉防盲操、持续听觉 30 秒/2 小时双路径、安全越权、单波扩展与 12K 上下文 KV 缩放）；
   - 解耦环境语音受话人判别、物理动作执行与音箱播报外发；引入 `TurnDecision.IGNORED`（不写入 `session_turns`、不触发音箱、不污染 `seq_id=1`）；
   - Layer-1b `<family_profiles>` 严格受众安全（`TEXT_CHAT` 与 `AMBIENT_AUDIO` 共享字节级一致的 `seq_id=1` 前缀），私密档案细节仅在成年 App 渠道投影至 Layer-3b。
2. **Slice B · 媒体前置有序 FastQA、单波并行与灰区画面否决（`51669cc`）**：
   - C++ `nativeEvaluateFastQaOrderedJson` 将音频/图像媒体按序内联至前缀标签，补齐候选词 Fail-Closed 校验与 `waves` / `totalSuffixTokens` / `serialFallbackReason` 遥测；
   - 将环境音频探针因子化为 `p_wake_word`（神经唤醒词）+ `p_need_react`（明确控家/室内查询），通过概率析取 `1 - (1 - p_kws)(1 - p_cmd)` 融合，6 题全部压缩进 **1 个并行波（`241 <= 256` tokens，RTX 5090 `32–42 ms`）**；
   - 灰区 Pass-2 按需拉取同房 `TimestampedCameraFrame`（`<= 5s` 同期校验），**仅用于否决误放行，绝不把低于阈值的语音反推升级为误唤醒**。
3. **Slice C · System-2 降噪、配对 `IGNORED` Few-Shots 与防盲操守卫（`70ae803`）**：
   - `<house_atlas>` 仅暴露启用摄像头（禁用房间标注 `camera=disabled` 而不给出可调 ID），消除 4B 模型盲调离线摄像头；
   - 扩充至 19 组 Few-Shots（新增 #17–19 配对 `IGNORED` 示例）；落地「先看图后控家」延迟守卫、`finish_turn` 立即停环与多态 `control_device.value`。
4. **Slice D · 5 分钟纯内存音频环缓、可抢占 `<ambient_log>` 文本流与云端优先 Dreaming（`ba3f7c9`）**：
   - **短期实时接力（30 秒级）**：`AmbientAudioRingBuffer` 纯内存分房保存 5 分钟原始 PCM（不落盘、共享代际号随 `/clear` 或感知休眠瞬清、`<= 28s` 切片）；同房发生唤醒且前序讨论尚未蒸馏时，仅向成年角色按时序附带最近 `<= 120s` 未蒸馏同房片段（同步注入防敏感复述护栏；云端 `ResilientLlmRouter` 同步透传多段 `input_audio`）；
   - **中期当日热流（2 小时~全天级）**：`AmbientConversationDigestWorker` 在房间静默 `>= 25s`、连续人声 `>= 45s` 或跨午夜边界时，调用本地 Gemma 4（支持云端主脑宿主通过 `FastQaLocalInferenceBackend` 复用端侧模型）静默蒸馏为中文纪要写入 SQLite `ambient_logs` / `ambient_logs_fts`（Fail-Closed `adultOnly` 分类、`home_epoch` + 代际号原子写库），全天最新 `<= 12K` 字常驻 `seq_id=1`（Layer-1c `<ambient_log>`；Axis 6B 稳态同渠道 12K 字合成基准热 KV 命中率 `99.8%`、热 Prefill `15 ms`，生产中随日志尾追加或渠道切换按增量 Prefill）并在当前轮注入 `<= 240` 字 SWA-512 近期锚点（保留 `adultOnly` 污点传播）；`/clear` 推进热水位隐藏旧日流而不删除永久 SQLite 行；
   - **无锁原子抢占**：C++ `ScopedLiveWaiter` / `should_abort_background()` 让实时 FastQA 在 `< 500 ms`（RTX 5090 实测 `123 ms`）内中止后台蒸馏或夜间 Dreaming，后台收尾在 `g_state.mu` 内原子清空 `seq_id=0` 且绝不触碰 `seq_id=1`；
   - **长期沉淀与跨容量压缩**：`DreamingJob` 在允许文本出网时优先调用云端强模型、失败或 `zeroEgress` 时无缝回退本地 Gemma 4，汇总近 7 天未整理 `ambient_logs`（按自然日单日计票防止虚假晋升）；`SessionCompactor` 在 `< 32K` 上下文下禁用静默折叠并支持 `/compact all` 多批循环清空。
5. **Slice E · 推理单测单波强断言、全量 Linux 实模回归与真机 `HTP0` 验收**：
   - `UnifiedGemma4InferenceTest` 对齐单波强断言，`HomeBrainBenchmarkTest` 无条件校验生产 6 题音频单波（`waves==1`、`totalSuffixTokens<=256`、`serialFallbackReason==""`）；直连文本与环境音频 `p_need_think` 分池标定；全仓库 8 模块单测与 6 组 Linux RTX 5090 实模套件 100% 通过，Redmi K90 Pro Max `HTP0` NPU 已实机验证单波 FastQA（`181–183 ms`）、误唤醒零 System-2 拦截、后台静默蒸馏与实时报温。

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
