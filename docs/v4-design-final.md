# [历史归档] Miloco v4 最终架构与 1:1 米家 Web UI 设计方案（Linux 首发 · 四端兼容）

> **[历史归档说明]**：本文档为 v4 阶段设计快照，其中部分早期方案（如摄像头隐私遮罩等）已被后续版本移除或重构。当前有效需求、架构与真实状态请以 `docs/requirements.md`、`docs/architecture.md` 与 `README.md` 为准。
> 状态：经 Codex CLI (`gpt-6.2-astra`) 与独立对抗子代理双重评审并完成两关法收敛定稿  
> 适用范围：纯 Kotlin/JVM 统一内核（兼容 Linux / macOS / Windows / Android；明确放弃 iOS 服务端），优先部署于 Linux 无头宿主 `:server-host` + 1:1 米家移动优先 Web UI（PWA），同时保持 `:app` Android 构建零回归。

---

## 1. 核心目标与减法边界

1. **五官六脉全部真实打通**：
   - **眼**：纯 Kotlin/JVM `MISS + CS2` 协议直连局域网小米摄像头（零 `libmiot_camera_lite.so` 依赖），按需解码清晰 JPEG 送入 `gpt-6.1-terra` 多模态推理，并在工程模式原样展示实际送图；
   - **耳**：同一条 `MISS + CS2` 连接复用 Opus/PCMA 音频轨 -> 16kHz PCM -> 自适应底噪 VAD -> 本地离线 `SenseVoiceSmall`（CPU ~170ms，零云端 404、零 GPU 显存占用，兼保留云端 ASR 接口兼容）-> 听觉事件与明确唤醒词触发；
   - **神经与天气**：单一自适应 MIoT 属性增量快轮询（前端活跃或控家后 4s，空闲 15s，常规变化标为 `PASSIVE` 杜绝 LLM 唤醒风暴）+ 自动从 `/homeroom/gethome` 提取住宅经纬度/城市 + 实况/AQI/48 小时逐时/14 天逐日天气常驻当轮上下文（持久化时剥离瞬态快照保 KV-Cache）；
   - **嘴与手**：文字聊天默认仅文字回复（除非显式要求音箱播报），摄像头唤醒语音自动经同房在线小爱音箱 `play_text` 播报（含云端延迟感知回声静音与内容去重）；控家延续 MIoT `code = 1` 异步宽限与 Fail-Closed 高危门锁审批。
2. **明确的架构减法（SUBTRACT）**：
   - 砍掉隐私遮罩画板 UI 与手动快照 URL 表单（保留极简摄像头勾选开关）；
   - 砍掉 `:core-domain` 过早抽象的 `CameraMediaDecoder` 接口（Linux 解码直接实现于 `:server-host` 并挂在既有 `CameraSource` 下）；
   - 砍掉摄像头「免唤醒直答」开关与高频日常词 `"帮我"` 唤醒，避免误唤醒打扰；
   - 砍掉聊天顶栏歧义的「清空当前视图」按钮与局域网非 HTTPS 下必然报错的麦克风按钮（安全上下文可用时才显示）；
   - 砍掉 Service Worker 离线缓存（保留轻量 `manifest.json` 与图标），砍掉重复 WebSocket 事件类型（复用 `WsEvent.EventIngested` 按 `modality` 渲染听觉与设备增量流）。

---

## 2. 模块架构与四端兼容

| 模块 | 平台 | v4 变更范围 |
|---|---|---|
| `:core-domain` | 纯 Kotlin/JVM | 1) `WeatherHourlyForecast` + 扩展 `HouseholdWeatherSnapshot`（48h 逐时 + 14 天逐日 + 紧凑常驻渲染）；2) `HouseholdProfile.locationSource`；3) `ToolCallTrace` 增加 `evidenceCameraId` / `evidenceFrameId` / `evidenceBytesSize`；4) `ButlerInputChannel` (`TEXT_CHAT` / `WEB_VOICE` / `VOICE_CAMERA` / `BACKGROUND_WAKE`) 与 `SpeakerSpeakResult` |
| `:core-miot` | 纯 Kotlin/JVM | 1) `XiaomiHomeSummary` 增加 `latitude` / `longitude` / `address` / `cityId`；2) 驱动内部私有表保存摄像头 `localip`/`mac`（绝不写入 `DeviceInfo.properties` 防 Token 浪费与拓扑外泄）；3) 新增 `pollFastPropertyDeltas()`（每批 ~20 项防单慢设备拖垮整批，仅 diff 产事件，常规属性标 `PASSIVE`）；4) `speakViaRoomSpeaker` 支持 `deviceId` / `roomId` / 房间中文名 / 音箱名匹配并返回实际播报房间；5) 洁净自研 `MiotMissCameraClient`（纯 Kotlin RFC 7748 X25519 + HSalsa20 + RFC 8439 ChaCha20 + CS2 UDP 乱序重组/ACK & TCP 帧通道 + MISS 认证与媒体解包 + 强制 `cmdVideoStop` & `msgClose` 防占槽） |
| `:core-fusion` | 纯 Kotlin/JVM | 1) `WorldBlackboard.ensureCameraDevicesRegistered` 对新发现米家摄像头默认 **`enabled = false, audioMuted = true`**（显式 opt-in 防全屋默认拉流）；2) `WsEvent` 新增 `ButlerProgress`（带 `clientRequestId`）与 `CameraStatusUpdated`；3) 轮询发现真实属性变化时发 `WsEvent.DeviceUpdated` 且仅在有 diff 时刷盘 `real_driver_cached_devices` |
| `:core-harness` | 纯 Kotlin/JVM | 1) `WeatherService` 升级为 48h 逐时（按 `current.time` 切未来 48 小时）+ 14 天逐日 + PM2.5/AQI，内置中国主要城市坐标字典 + 从米家 `address` 安全截断提取市/区名（不外泄门牌号）；2) `PromptAssembler` 拆分为 `liveCurrentTurnUserText`（含全屋实时快照 + 完整 48h 逐时 + 14 天天气）与 `persistedTurnUserText`（落库 `session_turns` 剥离大块瞬态快照与天气，守住 Prefix KV-Cache）；3) `inspect_camera` 唯一 `frameId`（含步号/随机后缀）、无条件落盘 `KeyframeDiskCache` 并回填 `ToolCallTrace`；4) `ButlerInputChannel` 权限与音箱路由：`VOICE_CAMERA` 禁止绕过 30m 冷却与改写家庭档案/定时/看护，`TEXT_CHAT` 禁止 `notify_owner` 自动发声；5) `reasoning_effort` 白名单放行 `"none"` |
| `:core-inference` | 纯 Kotlin/JVM | 默认支持 OpenAI 兼容多模型路由（如 `mimo-v2.6-pro` / `gpt-6.1-terra` / `glm-5.4`）；`ResilientLlmRouter` 改为 `AtomicReference<LlmGatewayConfig>` 支持热更新模型与思考深度 |
| `:core-server` | 纯 Kotlin/JVM | 1) 静态 Web UI 资源托管（`/`、`/assets/*`、`/manifest.json` 公开免鉴权）；2) 鉴权同时支持 `Authorization: Bearer` 与 `HttpOnly; SameSite=Lax` 会话 Cookie（严禁 URL Query 传 Token）；3) 将全部新增 API 显式纳入 `isRouteAllowedForRole`，并过滤非成人角色对 `AUDIO` 转写与 `evidenceFrameId` 的访问；4) 暴露 `/api/weather`、`/api/cameras/live`、`/api/cameras/{id}/access`、`/api/cameras/{id}/snapshot.jpg`、`/api/audio/transcribe`、`/api/settings/ai`、`/api/speakers/test` |
| `:server-host`（新增） | Kotlin/JVM `application` | 桌面/Linux 无头宿主：1) `FfmpegCameraDecoder`（按 `codecId` 自动切换 `-f hevc`/`-f h264`、识别 HEVC IRAP `16..21` 与 H.264 IDR `5`、4s 超时保护）；2) `LiveCameraMediaHub`（仅连接 `enabled=true` 且未物理休眠/暂停的机位、仅开拾音时 `enableaudio=1`、RFC 7845 OggOpus 48kHz granule 封装 + 低延迟 `ffmpeg` 管道 / 25 行纯 Kotlin G.711 A-law 解码 + 自适应底噪 VAD + 云端延迟感知回声静音与 15s 内容去重）；3) `LocalSpeechWorker`（常驻本地 `SenseVoiceSmall` CPU 进程，~170ms/句，降级 `faster-whisper-small`）；4) 内嵌 1:1 米家 + 现代 Chatbot Web UI |
| `:app` | Android | 零回归，持续通过 `./gradlew :app:assembleDebug` |

---

## 3. 五官关键状态机与工程细节

### 3.1 眼（Eyes）
- **显式勾选接入**：自动发现的米家摄像头初始 `enabled=false`；用户勾选后启动 `MISS + CS2` 会话，同步确保允许该已启用机位抓图外发（除非全局 `zeroEgress=true`）。
- **物理休眠与停用联动**：检测到 `isCameraShutterClosed(camId)` 或 `isPerceptionPaused()` 或取消勾选时，立刻发 `cmdVideoStop (0x103)` + `msgClose (0xF0)` 释放摄像头局域网连接槽；异常断流按 `3s -> 6s -> 15s -> 30s` 退避重连。
- **工程模式实图零猜疑**：`inspect_camera` 抓拍-> 唯一 `frameId` 写入 `KeyframeDiskCache` -> 送入 `gpt-6.1-terra` -> `ToolCallTrace` 记录 `evidenceCameraId / evidenceFrameId / evidenceBytesSize` -> 前端工程模式内联渲染 `/api/media/frames/{cameraId}/{frameId}` 并支持点击原图灯箱。

### 3.2 耳（Ears）
- 仅在已勾选摄像头且开启「听觉拾音」时传 `enableaudio=1`；
- Opus（`codecId=1032`）经精确 CRC-32 与 48kHz granule (`+1920`/40ms) 封装 OggOpus 喂给常驻低延迟 `ffmpeg` (`-fflags +nobuffer+flush_packets -probesize 4096 -analyzeduration 100000 -flags low_delay`) 解出 16kHz Mono PCM16；PCMA（`codecId=1027`）由纯 Kotlin A-law 查表直接解出 PCM16；
- 自适应底噪 VAD（20ms 帧，起音 >= 260ms + 240ms pre-roll，尾静 >= 900ms，上限 12s，丢弃 < 450ms 短噪声）-> 本地 `SenseVoiceSmall`（~170ms）转写；
- **严格唤醒词与降权**：每句有效转写先作为 `AUDIO` 事件推送工程模式；仅当包含明确称呼（`管家` / `米洛` / `Miloco`）时以 `ButlerInputChannel.VOICE_CAMERA` 唤醒管家（禁止改写档案/提醒/看护，遵守 30m 冷却），回复完毕由实际所在房间小爱音箱播报，同时全局拾音静音 `3500ms + charCount * 260ms + 2000ms` 并清空 VAD 缓冲 + 15s 字符重叠去重。

### 3.3 神经与常驻天气（Nerves & Weather）
- **单一自适应轮询器**：`ButlerHarness.launchHarnessSupervisor` 内部根据「是否存在活跃 WS 连接或近 15s 内有控家动作」在 `4s`（活跃）与 `15s`（空闲）间自适应切换，每 5 分钟跑一次完整拓扑发现，遇 429/网络异常退避；
- **自动米家地理 + 48h 逐时 / 14 天常驻天气**：从 `/homeroom/gethome` 读取当前住宅 `latitude`/`longitude`/`address`，自动更新家庭位置与天气缓存（每 30 分钟后台静默刷新）；`PromptAssembler` 在每轮 `liveCurrentTurnUserText` 注入实况 + 全部 48 小时逐时紧凑序列 + 14 天逐日预报，但在落盘 `session_turns` 时剥离，兼得 **1 步 0 工具精确答天气** 与 **高 KV-Cache 命中率**。

---

## 4. 1:1 米家 App + 现代 Chatbot Web UI 规格

- **基准视口**：移动竖屏 `390 × 844`（使用 `100dvh`，软键盘弹起时自动隐藏底部 Tab 栏）+ 平板/桌面（`>= 1024px` 左侧 72px 精简导航轨 + `管家` 右侧可展开 420px 工程透视栏 + `米家` 3–4 列网格）；
- **深浅双色板（严格 ON > OFF > OFFLINE 层次）**：
  - 浅色：画布 `#F5F6F8` · 开启白卡 `#FFFFFF`（柔和投影+彩标） · 关闭灰卡 `#EAECEF` · 离线沿用关闭底色且整体 `opacity: 0.55` + `离线` 角标；
  - 深色：画布 `#0F1115` · 开启卡 `#252A34`（`1px solid rgba(255,255,255,0.08)`） · 关闭卡 `#191C22` · 离线 `opacity: 0.50`；
- **底部 4-Tab**：`米家` · `管家`（默认） · `智能` · `我的`；
- **「管家」页**：
  - 极简 52px 顶栏：左 `家庭管家` + 7px 状态点，右仅 1 个「工程模式」开关图标（零多排状态标签汤）；
  - 零跳动就地回复槽：发送瞬间固定插入用户气泡 + 带 `clientRequestId` 的就地助手槽（呼吸点 + WS 实时单行阶段文案），收到回复平滑替换同一节点，切后台恢复自动向 `/api/episodes?limit=5` 对账；
  - 动作收据条（`已调用：查看书房全景 · 2.1s`）点击直达工程模式对应轮次与原图灯箱；
  - 内联 `PendingApproval` 高危审批卡（门锁/撤防成年 PIN 确认闭环）；
- **「米家」页**：
  - 顶栏 `住宅名 ▾`（切家抽屉）+ 静默刷新 + 家居模式；
  - 紧凑单行环境条：`室内 25.1°C · 54%  |  城市 26°C 多云 ›`（点击展开全屋温湿度 + **48h 横向逐时滚动条** + **14 天逐日列表** + PM2.5/AQI）；
  - 纯文字横向房间 Tab（下划线高亮，非胶囊块）；
  - 2 列无边框米家卡片：独立 `40×40px` 电源圆键（乐观翻转 + 防冒泡）、多键分控抽屉、摄像头实时预览抽屉、音箱快捷播报抽屉；
- **「我的」页**：
  - 顶部小米账号与健康态卡片（支持重新扫码）；
  - 分组白卡：**摄像头接入**（每台发现机位「接入视觉」与「听觉拾音」开关 + 小缩略图与 CS2 状态）、**AI 管家配置**（主模型热切默认 `gpt-6.1-terra`、思考深度含 `none`、打扰灵敏度）、**家庭位置与天气**、**小爱音箱测试与主机信息**。

---

## 5. 垂直实施切片与验收门禁

1. **Slice 1（核心五官底座）**：`:core-domain` + `:core-miot`（地理/`localip`/快轮询/音箱路由/纯 Kotlin `MISS+CS2`）+ `:core-fusion` + `:core-harness`（48h+14d 天气、KV-Cache 持久化剥离、`inspect_camera` 唯一原图留证、`VOICE_CAMERA` 降权与回声抑制）+ `:core-inference`（`gpt-6.1-terra` 默认 + 热配置），配全套单测。
2. **Slice 2（`:core-server` + `:server-host` + 1:1 米家 Web UI）**：Cookie/Bearer 鉴权与全路由 RBAC、`FfmpegCameraDecoder` + `LiveCameraMediaHub` + 本地 `SenseVoiceSmall` 常驻转写、移动优先 4-Tab Web UI + 工程模式原图灯箱。
3. **Slice 3（实机验收、Chrome 像素审计与 Plumb 收口）**：
   - 真机端到端验证：摄像头实图送 `gpt-6.1-terra` + 工程模式原图核验、实时 Opus 拾音 + 转写、3–4s 外部开关灯快轮询感知（测完恢复）、48h/14d 天气 1 步直答、书房小爱音箱播报；
   - Chrome DevTools MCP 对 `390×844`（浅/深色）与 `1280×800` 全页面截图并用 `read_file` 逐张审查，零 Console/Network 报错；
   - `./gradlew test :app:assembleDebug` 绿灯 + Plumb Codex 深度评审 + 两关法处置闭环 + 洁净提交 + `:server-host` 后台常驻运行。
