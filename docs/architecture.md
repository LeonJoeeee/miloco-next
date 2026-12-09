# Miloco 3.0 — 深度系统架构与核心工程设计规范

> 本文档是 `miloco3/` 的**完整工程实现蓝图**，涵盖关键技术选型取舍、单包双模式（手机竖屏 + 平板横竖屏）整体拓扑、第一层多维感知融合引擎、第二层 **Butler Agent Harness（物理世界管家运行支架）** 内部状态机、无头内嵌服务层协议、客户端与温控保活治理以及官方 Fork 扩展边界。纯粹人类需求与结果不变量见 `docs/requirements.md`。

---

## 一、六大核心工程抉择（为什么这么选，明确拒绝什么）

在动手写复杂系统前，先把决定全局成败与维护成本的 **6 个底层工程分叉** 全部敲死：

### 1. 平台与技术栈：100% 纯血原生 Android（Kotlin + Jetpack Compose），一步到位
- **工程抉择**：彻底砍掉 Linux/macOS/iOS 桌面与跨端套壳交付物，全仓库**只使用 Kotlin 一门业务语言，只构建唯一一个原生 Android `.apk`（`minSdk 29` / `targetSdk 35`，主攻 `arm64-v8a`）**。
- **为什么这么选**：
  1. **真实家庭硬件零门槛**：普通家庭没有 7×24 Linux 服务器，但普遍有换下来的闲置安卓/小米手机或客厅小米平板/家庭屏；一个 `.apk` 装在插电平板/旧手机上就是家庭管家服务端 + 常驻中控屏，装在主力手机上自动就是纯伴随客户端。
  2. **与小米澎湃 OS / 米家生态 100% 母语同构**：澎湃 OS 手机、平板、家庭屏及米家 App 客户端主力技术栈正是原生 Kotlin/Android；扔掉 `Rust + Tauri WebView + TypeScript` 三门语言和 JNI 胶水后，不仅获得真 120Hz 原生 Compose 界面、原生 `ForegroundService`、`CameraX`、`MediaCodec` 与硬件 `Keystore`，未来官方团队合入米家 App 或澎湃系统服务时也是零重构直接复用。
  3. **开发与评测速度丝毫不减**：通过 Gradle 多模块解耦，除安卓音视频采集模块（`:core-media-android`）外的全部核心大脑与协议模块（`:core-domain` / `:core-storage` / `:core-fusion` / `:core-inference` / `:core-harness` / `:core-miot` / `:core-server` 与 `:eval`）均为**零 Android SDK 依赖的纯 Kotlin/JVM 模块**，在 `Linux / macOS` 宿主机（OpenJDK 21）命令行 `./gradlew test` 与 `./gradlew :eval:run` 即可毫秒级跑完单测与数百场离线回放评测，无需启动沉重的安卓模拟器。

### 2. Agent 框架选型：官方 Kotlin MCP SDK + Ktor + 薄自研「物理管家协程 Harness」（~450 行）
- **候选对比**：
  - *Python/TS 框架（`PydanticAI` / `LangGraph` / `OpenAI Agents SDK` / `Mastra`）*：无法脱离运行时原生打进单个 Android `.apk`。
  - *重型 JVM/Kotlin 框架（如 JetBrains `Koog` / `Spring AI Agent` / `LangChain4j`）*：`Koog` 的强类型有向图思想很优秀，但其演进重心已转向服务端 `Spring AI Agent`，引入全套框架会带入大量面向企业后端的传递依赖（撑大 APK 方法数与体积），且其默认会话循环仍围绕“一问一答聊天 Agent”构建，在处理自定义网关方言差异（如部分推理模型禁传 `max_tokens`/`response_format`、`mimo` 专属 `thinking` 字段）时反而要写适配器绕过框架。
  - *100% 从零手搓所有标准协议*：连 MCP Streamable HTTP JSON-RPC 握手都手写属于无谓造轮子。
- **最终抉择（分层复用 + 薄自研核心）**：
  1. **对外标准 MCP 协议层直接复用官方库**：采用 Anthropic 与 JetBrains 联合维护的官方 **`io.modelcontextprotocol:kotlin-sdk`**（原生基于 `Ktor` 与 `kotlinx.serialization`），零样板代码暴露 `/mcp` 服务；
  2. **底层网络与结构化工具反射复用成熟工业件**：`Ktor Client (OkHttp engine)` + `kotlinx.serialization` 编译期描述符生成强类型 Tool JSON Schema；
  3. **核心管家控制流自研 ~450 行纯 Kotlin 协程状态机（`ButlerHarness`）**：因为物理世界家庭管家有 4 个通用聊天 SDK 完全不具备的核心原语——**① 95% 唤醒来自物理时间线且一等公民输出是 `NO_OP`（静默不动）；② `set_watch` 跨分钟序列化挂起（绝不占死线程 `delay`）；③ 动作下发前 1 毫秒核对思考期间设备是否刚被人工动过（Staleness Guard）；④ 快轨硬安防用协程 `Job.cancel()` 毫秒级抢占慢轨推理**。用 Kotlin 原生 `sealed interface` + 结构化并发写这 450 行，最透明、最稳、100% 可确定性单测。

### 3. 记忆存储与检索：静态前缀 KV-Cache 常驻 + SQLite `FTS5` 结构化检索（零向量库 / 零 Embedding）
- **工程抉择**：**明确不引入端侧向量数据库（如 `sqlite-vec`）和独立 Embedding 模型**。
- **为什么这么选**：
  1. 一个家庭的核心正式记忆（4~6 名成员/宠物 + 十几个房间与设备映射 + 50~200 条已确认习惯及人工接管负向禁令）总计仅 **2,000～4,000 Token**；
  2. 把已确认记忆与接管禁令按确定性顺序直接拼进静态 `system` 前缀，**100% 命中大模型 Prefix KV-Cache（几乎零首字延迟与极低输入成本）**，更关键的是**绝不会因为向量相似度漏召回某条安全或接管禁令**；
  3. 数以万计的历史结案归档（`episodes` 与历史观察）直接存入 SQLite（WAL 模式），按 `(room_id, device_id, member_id, time_bucket)` 建索引并配 SQLite 原生零依赖的 **`FTS5` 全文检索表**供 `recall_memory` 工具按需查询——省掉端侧额外加载几百 MB Embedding 模型及云端/本地更换模型时向量维度不兼容的巨坑。

### 4. 视觉感知管线：前置矩形涂黑 + 纯算法块级帧差守门 → 按需抽关键帧直喂 VLM（前期零 ONNX CV）
- **工程抉择**：前期**不在 APK 内捆绑重型 `ONNX Runtime`（YOLO / ArcFace 人脸识别）**；端侧抽帧仅做轻量级 YUV/Bitmap 隐私矩形涂黑 + 16×16 网格亮度/色度块帧差（L0），配合门磁/毫米波雷达传感器触发，精选 1~4 张显著帧送多模态模型（VLM）；预留 `VisionDetector` 接口供后续按需扩展端侧 NPU 检测插件。
- **为什么这么选**：居家摄像头大量画面是背影、逆光、俯视或暗光，纯靠人脸识别极易失效（我们用“手机连家庭 Wi-Fi + 指纹门锁编号 + 进门时间窗”做跨模态身份先验反而准得多），砍掉几百 MB 的 ONNX 权重与各芯片 GPU Delegate 兼容坑能让首包 APK 保持极致轻量（`< 25MB`，不含按需下载的 GGUF 模型）。
- **相机硬件如实边界**：全屋米家开关/空调/门锁/传感器/音箱纯安卓 100% 直连；因小米未开源安卓版私有相机 P2P 库，开源版安卓主机直接接入**主机手机/平板自身前后置镜头（`CameraX`）+ 标准 RTSP/ONVIF 摄像机**（普通米家私有相机可通过局域网 `go2rtc` 转 RTSP 接入，官方团队 Fork 后直接实现 `CameraSource` 插入内部安卓米家相机 SDK 即可覆盖全系相机）。

### 5. 米家协议与 `MIoT-Spec` 语义翻译：原生洁净 `MiotHomeDriver` + 可选 `HomeAssistantDriver` 双轨
- **工程抉择**：严格遵循洁净室 Apache-2.0 合规红线（不触碰、不复制带受限非商业 HA 专属许可声明的 `XiaoMi/ha_xiaomi_home` 及其私有中枢客户端证书），在 `HomeDriver` 接口下同时提供两套 100% 洁净室驱动：
  1. **原生 `MiotHomeDriver`（主力面向普通用户免配置直连）**：纯 Kotlin 洁净室实现小米账号免密扫码 OAuth2（`sid=xiaomiio` + RC4-drop1024 签名加解密）、单宅 `homeId` 物理隔离（防止多套房产跨宅误控）与增量状态同步，并内建 **`MiotSpecResolver`（首次发现设备 `spec_type` URN 时自动拉取公开 `miot-spec.org/miot-spec-v2` 规格并持久化缓存至本地 SQLite，将数字 `siid/piid` 自动映射为 `on` / `target_temp` / `locked` 等语义属性，规格未解析时 Fail-Closed 禁止盲写）**；官方团队 Fork 后直接通过 `HomeDriver` 注入小米内部中枢网关局域网 mTLS (`MIPS`) SDK 即可零改动获得网关级推送；
  2. **轻量 `HomeAssistantDriver`（局域网 0ms 实时 WebSocket 双轨）**：内建标准 `/api/states` + `/api/websocket`（`subscribe_events: state_changed`）实时长连接推送，家里已部署局域网 Home Assistant 中枢的用户填入 Token 即可在无外网环境下获得亚秒级本地传感器/烟感快轨推送与设备控制。

### 6. 家庭无公网 IP 的网络现实：局域网真零配置 + 跨外网可插拔隧道
- **工程抉择**：严格区分局域网与跨外网——
  - **同局域网（人在家）**：基于 Android `NsdManager`（`_miloco._tcp.`）自动发现 + 扫码 SPAKE2 配对，**100% 真零配置**；
  - **跨外网（人在外面看状态 / 云端超级小爱调家里的 `/mcp`）**：普通宽带无公网 IP，开源版原生支持用户启用系统级 **Tailscale / WireGuard** 或在设置页填入 **Cloudflare Tunnel / 自建轻量 `miloco-relay` 地址**（拆分为伴随端端到端加密通道 `CompanionRelay` 与云端主助手 HTTPS 入口 `CloudAgentIngress`）；官方澎湃融合版直接注入小米云端长连接通道实现普通消费者无感穿透。

---

## 二、全局拓扑、主客双模式与 Gradle 模块划分

### 1. 全局信号流与三层运行拓扑（单列流向图）

```text
【0. 家庭物理信号源 & 米家中枢底座】
  ├── 米家中枢网关 ──► 100% 确定性硬规则与烟感关阀等硬安防在网关原生 0 延迟执行（物理故障隔离）
  │                    执行结果与硬安防告警通过洁净室 MIoT 驱动 / HA 局域网 WebSocket（官方 Fork 为中枢 mTLS）同步至 Miloco 主机
  ├── 主机镜头(CameraX) / RTSP 相机 ──► 内存前置隐私涂黑 ──► L0 块级帧差（无帧差仅留内存环缓，绝不写库）
  ├── 麦克风 / 相机音频 ──► 房间与时段禁录静音门 ──► 能量门 + VAD ──► 本地离线 / 远端语音转写
  ├── 米家设备与传感器 ──► 按属性单调时间戳防乱序倒退 + 精确值去抖 + 量化回执自回声吸附
  └── 到家与在场线索 ──► 家人手机连入家庭 Wi-Fi / NSD 在线探测 + 智能门锁指纹编号
        │
        ▼
【1. Tier 1 · 全天候融合快轨与常驻守门层（跑在家里唯一一台主机平板或插电闲置手机上）】
  • 双游标有序 EventQueue（SQLite WAL）：
      - 入队分配单调递增 ingest_seq（迟到 2 秒的语音转写也绝不漏读），包内按物理时刻 event_time 排序
      - 拆分 gate_seq（门禁巡检游标）与 butler_seq（主脑消费游标 + 因果回溯时间窗），门禁跳过不丢前序铺垫
  • 0-Token 内存融合黑板（WorldBlackboard）：
      - 实时维护：房间在场置信度、Wi-Fi+门锁跨模态身份先验、温湿度/CO₂ Δ5m/Δ30m 斜率、家电功率完成态
  • 三路调度分流（TriggerScheduler）：
      ├─ [快轨 0ms 硬安防旁路] 中枢推来烟感/燃气/水浸硬告警 ──► RiskRouter 立即触发全渠道+本机声光报警，
      │                                                       同时 cancel() 抢占慢轨唤醒主脑拉画面辅助核实
      ├─ [Immediate Wake] 到家/开锁/画面异动/人声/温度骤变/人工接管 ──► 1.5~3s 短突发归并后立刻唤醒主脑
      └─ [Periodic Tick] 平稳期每 1~5m ──► 先过常驻本地守门 GateModel（独立 :inference 进程跑 0.8B/2B JEV）
        │                                  平时只喂纯文本黑板；仅画面有变或“房间有人静坐满 30m”才附关键帧
        ▼  （仅当 GateModel 放行或重要事件触发时，装配 FusedContextPacket 唤醒第二层）
【2. Tier 2 · 常驻长会话家庭管家 Agent（:core-harness，无界面纯后台内核）】
  • 三明治常驻长会话 Context（淘汰 10 分钟短视截断，按 KV-Cache 稳定度从静到动排列）：
      1) 第 1 层 System（静态空间设备能力底表[禁放跳动数值保 Cache] + 5 大 L1 核心常驻记忆块）
      2) 第 2 层 Handover Briefing（跨天/超长压缩时的交接班简报，100% 接力未完结家电与在场状态）
      3) 第 3 层 48k Token 连续只追加活体会话流（全天 1.5~3 天有效事件与决策连续 Append-Only，图片过轮瘦身）
  • 标准 Agent 自主感知与操作循环（主动补看相机/查状态/搜档案记忆/写记忆/跨分钟 set_watch 挂起 + NO_OP 静默结案）
  • 物理安全下沉为「工具执行层薄拦截器」（Agent 认知循环保持干净标准）：
      1) OverrideDetector 30m 接管冷却避让  2) 思考期人刚动过开关自动放弃覆盖
      3) 门锁/撤防 Fail-Closed 强转 120s 成年住户 PIN 审批单  4) 下发前预登记自回声防误判
  • 三层代谢记忆（L1 常驻核心块 / L2 近期情景日记与候选观察 / L3 SQLite FTS5 长期档案）+ 无控家权限夜间 Dreaming
        │
        ▼  （通过内嵌 Ktor HTTP/WS/MCP 服务与本地 Binder/接口对外，内部服务端与界面彻底拆离）
【3. Tier 3 · 自适应原生交互客户端与个人主助手入口】
  ├── 个人主 User Agent（超级小爱 / MiClaw / Claude）：
  │     └── 官方 Kotlin MCP SDK 暴露 Streamable HTTP `/mcp`（仅 3 个高层工具：ask_butler / get_home_summary /
  │         set_home_note，Header 鉴权 + RBAC）；强制通过 A2A/Webhook 双向推送探活才移交日常通知权
  └── 同一个 Android APK 的双形态 Jetpack Compose 客户端（终局由米家 App 直接接替这套 Client API）：
        ├── 手机硬件（物理屏幕最大窗口短边 < 600dp）：强制锁定竖屏（Portrait-Only），单手底栏 / 竖版纯黑看板
        │     └── 主力手机扫到家里已有主机 → 自动进入「纯伴随客户端态」（不启后台服务、零额外耗电）
        └── 平板硬件（物理屏幕最大窗口短边 >= 600dp）：横竖屏自由旋转自适应（分屏按实时窗口宽度回流单栏）
```

### 2. Gradle 多模块工程边界（确保纯 JVM 内核模块与 `:eval` 在开发机毫秒级直跑）

| Gradle 模块 | 运行环境 | 核心工程职责 |
| :--- | :--- | :--- |
| `:core-domain` | **纯 Kotlin/JVM** | 零 Android 依赖：全部领域模型、时空信封、RBAC 角色、错误体系及 7 个官方 Fork 扩展 `interface` |
| `:core-storage` | **纯 Kotlin/JVM + Android（统一 `androidx.sqlite:sqlite-bundled`）** | 跨 JVM 与 Android 捆绑同一版原生编译 SQLite C 引擎（统一启用 WAL + `FTS5` + `JSON1` 并强制单写者 `Mutex`/专用连接 + 读连接池 + 每连接 `PRAGMA busy_timeout=5000`，杜绝厂商 ROM 缺 `fts5` 与多线程 `SQLITE_BUSY`）、双游标 `events`、`episodes/watches`、`pending_emergencies`、`action_ledger` 与带 `home_epoch` + `host_instance_id` + 主机 TLS 身份密钥对的 `AES-256-GCM` 整家加密快照 |
| `:core-fusion` | **纯 Kotlin/JVM** | 0-Token `WorldBlackboard`、双游标与因果回溯包构建器、`OverrideDetector`、Fail-Closed `ActuationGuard`、`EgressGate`（按模态分级裁剪外发内容） |
| `:core-inference` | **纯 Kotlin/JVM（+ Android `:inference` 子模块）** | `Ktor` 弹性多模型网关路由器（超时/退避/402·429 降级/方言抹平/`VisionDescriber` 降级适配）+ 远端/进程内嵌离线 `SpeechTranscriber`（`Sherpa-ONNX` / `whisper.cpp`）；安卓端附加独立 `:inference` 进程封装原生 C++ 推理（JEV Logit 抽取与端侧小模型） |
| `:core-harness` | **纯 Kotlin/JVM** | **`ButlerHarness` 物理世界管家主循环**、`EpisodeThread` 状态机、`WatchRegistry`、四层 `EpistemicMemory` 管理器、夜间 `DreamingJob`、本机 `RiskRouter` 复核与硬超时降级状态机 |
| `:core-miot` | **纯 Kotlin/JVM** | 洁净 `MiotHomeDriver`（OAuth2、云端 HTTP、局域网中枢 mTLS、MQTT 实时流、`MiotSpecResolver` 语义属性映射缓存）+ 可选 `HomeAssistantDriver` |
| `:core-server` | **纯 Kotlin/JVM** | 内嵌 **`Ktor Netty`（`ktor-server-netty`）** 无头服务端（支持 `PKCS12` 密钥库 TLS `sslConnector`；Slice 1–3 未配对前仅绑定 `127.0.0.1`，Slice 4 开启局域网 TLS `18443`）：REST API、增量 WebSocket、QR+SPAKE2 配对与会话 RBAC、一次性高危确认令牌、官方 Kotlin MCP SDK `/mcp`（显式配置 `allowedHosts`/Bearer 非 Cookie 路由放行）、A2A 探活 |
| `:core-media-android` | **Android Library** | `CameraX` 本机前后镜头抽帧、`Media3/MediaCodec` RTSP 硬解、内存前置隐私矩形涂黑（遮罩变更即清空相机环缓）、`audio_muted` 静音门、16×16 块级帧差、能量门+VAD、保显著帧内存环形缓冲 |
| `:eval` | **纯 Kotlin/JVM CLI** | 冷启动分级场景与难反例集 + 离线回放评测运行器（输出 **6 项硬指标**：`critical_recall`、`false_alarm_rate`、`action_override_rate`[管家动作被接管率]、`override_detection_recall`[人工接管识别率]、`tier2_call_reduction`、`tokens_and_cost_per_day` 及辅助校准 `ece`） |
| `:app` | **Android Application** | 唯一 `.apk` 壳层（`Application.onCreate()` 按进程名短路隔离 `:inference` 进程）：mDNS 自动主客选角、`HostForegroundService` 保活、`BatteryManager` 三级温控/电量降频、**手机锁竖屏 / 平板横竖屏自适应 Jetpack Compose UI** 与防烧屏纯黑 OLED 常驻看板 |

---

## 三、第一层（Tier 1）内部工程架构：采集、双游标队列与 0-Token 融合

### 1. 前置视听隐私流水线与零闪存磨损媒体环缓（`:core-media-android`）
- **抽帧与硬解**：主机开启 `CameraX`（默认 1 fps，检测到运动升至 2~3 fps）或 `MediaCodec` 硬解局域网 RTSP 关键帧，缩放至分析分辨率（长边 `768px`）以严控内存。
- **落盘/入缓前硬涂黑（Pre-Buffer Privacy Masking）**：解码得到位图的第一步，立即在内存中把该相机配置的全部 `PrivacyMask` 归一化矩形填充为纯黑像素（`#000000`），并打上不可伪造的 `privacyMasked = true` 标记（`:core-fusion` 与 `EgressGate` 双层强校验 `privacyMasked == true`，未涂黑帧直接抛 `PrivacyGateRejectedException`；**管理员新增或扩大任何 `PrivacyMask` 时立即清空对应相机的内存环形缓冲**，防止旧遮罩历史帧被补看或外发）。
- **L0 块级帧差减法（保护手机 UFS 闪存寿命）**：将已涂黑帧划分为 `16×16` 亮度均值网格与上一帧比对：
  - **无显著变化（帧差 `< 阈值`）**：**仅原地更新内存中的 `PerCameraRingBuffer` 最新帧槽位，绝不往 SQLite `events` 表写任何一行数据**（避免 2 路相机一天产生 20 万次无效 SQLite WAL 刷盘）；该最新静默帧专供“房间有人静坐满 30 分钟”定时巡检或 Tier 2 主动调用 `inspect_camera` 取用。
  - **显著画面变化（帧差 `>= 阈值`）**：将 JPEG 字节存入固定容量内存环形缓冲（每路相机上限 `24` 帧，约 `2~3 MB` RAM，满时优先淘汰 `salienceScore < 0.6` 的旧帧），仅把轻量元数据信封 + `MediaRef(frameId)` 写入 SQLite `EventQueue`。
- **音频静音门、外发三级显式授权与 VAD**：若当前房间或摄像头处于 `audioMuted = true` 或命中住户设定的静音隐私时段，麦克风/RTSP 音轨直接丢弃不进内存；否则经 RMS 能量门 + 轻量端点检测切出 `1~15 秒` 有效人声片段。外发策略 `EgressPolicy` 显式拆分为三个独立开关：`allowTextStateEgress`（文本状态外发）、`allowKeyframeEgress`（涂黑关键帧外发）与 `allowAudioAsrEgress`（人声切片外发转写，默认关闭走端侧离线 `SpeechTranscriber`，仅住户显式授权才允许走远端 `/v1/audio/transcriptions`；开启 `zeroEgress = true` 纯本地模式时三项强制全部锁定关闭，任何情况下含过热节流均严禁回退远端）。转写完成后以**说话起始物理时刻 `spokenAt` 作为 `eventTime`** 入队。

### 2. 双游标 `EventQueue` SQLite 表结构与连续增量投喂（`:core-storage`）
常驻守门模型（`GateModel`）在平稳期拦截 85%～95% 无变化巡检；而一旦唤醒管家 Agent，必须保证门禁期间积攒的全部有效铺垫事件按序完整追加进 Agent 的连续长会话：

- **核心表与状态键**：
  - `events(ingest_seq INTEGER PRIMARY KEY AUTOINCREMENT, event_time_ms INTEGER NOT NULL, ingested_at_ms INTEGER NOT NULL, room_id TEXT, modality TEXT NOT NULL, salience TEXT NOT NULL, source TEXT NOT NULL, summary TEXT NOT NULL, payload_json TEXT NOT NULL, media_ref_json TEXT)`；
  - `session_turns(turn_seq INTEGER PRIMARY KEY AUTOINCREMENT, created_at_ms INTEGER NOT NULL, est_tokens INTEGER NOT NULL, user_delta_text TEXT NOT NULL, assistant_summary_text TEXT NOT NULL)`（持久化连续 Append-Only 会话流）；
  - `kv_state` 持久化两个独立单调递增游标：**`gate_seq`**（Tier 1 门禁已筛查序号）、**`butler_seq`**（Tier 2 管家 Agent 已消费追加进连续会话的序号）及 **`handover_briefing`**（跨天/阈值压缩交接班简报）。
- **双游标推进、连续追加与崩溃恢复**：
  1. **门禁巡检时**：读取 `events WHERE ingest_seq > gate_seq`。若 `GateModel` 判定平稳无需唤醒 Agent，**仅更新 `gate_seq = batch_max_seq`，不动 `butler_seq`**（门禁期间的铺垫事件在下次唤醒时仍会完整落入 `(butler_seq .. to_seq]` 增量包）。
  2. **唤醒管家 Agent 时**：将 `(butler_seq .. to_seq]` 去重折叠后的新增事件块直接 **Append 追加**到 Agent 的 `48k` 连续长会话尾部（绝不用 10 分钟短视窗口截断跨小时前因！），本轮结案后原子提交 `butler_seq = to_seq` 与新增 `session_turns` 记录。
  3. **重启完整恢复**：启动时 ① 优先从 `pending_emergencies` 表恢复任何在途未裁决的疑似险情（按原持久化截止时间戳 `deadline_ms` 剩余秒数继续倒计时，若停机期间已逾时则立即触发本地/可用渠道兜底告警）；② 扫描 `ingest_seq > butler_seq` 中未消费的 `SafetyAlert` 与 `Urgent` 事件重填快/慢调度队列；③ 从 `episodes` 表重新加载所有未结案的 `WATCHING` 与未过期 `AWAITING_APPROVAL` 任务注册回 `WatchRegistry`（停机期间已到期的定时复查立即触发唤醒），杜绝复核计时与挂起任务在重启后丢失。

### 3. 0-Token 确定性融合算子（`WorldBlackboard`）
每次事件入队同步在内存中以 `< 0.2ms` 完成四项确定性融合：
1. **按属性单调时间戳防乱序倒退**：维护 `propUpdatedAt[(deviceId, property)] -> eventTimeMs`。网络延迟迟到的旧 MQTT 状态包仍进入时间线供因果阅读（标注 `[迟到补达]`），但若 `eventTimeMs < prevTs` 则绝不覆盖黑板中的最新设备状态。
2. **精确值去抖与 30 分钟久静检测**：仅当属性值发生真实跳变（如毫米波 `presence: false -> true`）时才刷新房间 `lastActivityMs`；传感器周期性重复上报相同的 `presence = true` 仅维持 `Occupied` 置信度而不重置 `lastActivityMs`，保证“老人/住户在客厅或卫生间静坐不动满 30 分钟自动附 1 张关键帧安全巡检”在真实硬件下可靠触发。
3. **跨模态身份先验合成**：家人手机连上家庭 Wi-Fi（或局域网 MDNS/ARP 刚上线）赋予 `0.78` 到家先验；120 秒内智能门锁上报对应成员指纹/NFC `keyId` 叠加升至 `0.97` 并绑定玄关在场；紧接着玄关/客厅画面出现无法看清正脸的背影时自动关联该成员先验，大幅消除“把刚回家的家人当陌生人报警”。
4. **跨窗口传感器斜率**：排除当前刚推入的新样本自身，向前回溯 `<= now - 5m`（或窗口内最早历史样本）计算真实 `Δ5m` / `Δ30m`（完美兼容米家温湿度计 5~10 分钟低频上报），一旦 `|Δ5m_temp| >= 2.5°C`、`CO₂` 越过 `1200ppm` 或插座功率由 `>300W` 跌回 `<15W`（家电刚运行完成），自动由 `Passive` 晋升合成一条 `Urgent` 唤醒事件。

### 4. 独立 `:inference` 进程与本地 `GateModel` IPC（防原生推理崩溃共死）
- 在 `AndroidManifest.xml` 中声明独立服务进程 `android:process=":inference"` 运行 `NativeInferenceService`（封装 `llama.cpp` 与 `Sherpa-ONNX` NDK `.so`）；**`Application.onCreate()` 入口必须第一时间检查 `Application.getProcessName()` 对 `:inference` 进程短路返回**，严禁在子进程中重复初始化单进程 `DataStore`、主 SQLite 或 Ktor 服务。
- 主控进程 `HostForegroundService` 通过 **`LocalSocket`（控制信令 + 关键帧字节流）或 `SharedMemory`/`ParcelFileDescriptor`** 与 `:inference` 通信（严禁把图像直接塞入 `Binder` `Parcel`，规避 `1MB` `TransactionTooLargeException`）：
  - **JEV 零输出 Token 门禁模式**：将压缩文本黑板（及可选低清关键帧）送入 `0.8B / 2B` 本地模型做**单次 Prefill 前向计算**，直接读取词表末端 `"WAKE"` vs `"SLEEP"` 两个 Token 的 Logit Softmax 校准概率 `p_wake`（百毫秒级、0 自回归解码发热）；`p_wake >= tau` 才唤醒 Tier 2。
  - **进程级故障隔离与严格遵守 `EgressGate` 的自愈降级**：万一 C++ 原生推理崩溃或被 `LMKD` 回收，主控进程捕获断开后**严格在当前 `EgressPolicy` 授权范围内降级**（若 `allowTextStateEgress == true` 则由 `EgressGate` 按授权自动剥离未授权图片/音频后走远端网关；若 `zeroEgress == true` 或禁文本外发则退守 0-Token 传感器/门锁融合与中枢硬规则），并在内存宽裕时退避重拉 `:inference`；移动端执行**单模型常驻预算**防 OOM。

---

## 四、第二层（Tier 2）核心架构：常驻长会话管家 Agent、三层记忆与薄工具护栏

第二层本质上就是一个**标准的常驻有状态 Agent（`:core-harness`）**：通过「三明治连续长会话 Context + L1/L2/L3 代谢记忆 + 夜间 Dreaming」保留跨小时/跨昼夜/跨季节的完整家庭认知，同时将物理防抢开关与不可逆安全底线纯粹下沉为工具执行层的薄拦截器。

### 1. 三明治常驻长会话 Context（按 KV-Cache 稳定度排列，淘汰 10 分钟短视截断）
管家 Agent 活在一条跨小时、跨昼夜不断档的连续 Append-Only 会话中：
- **第 1 层 · `system` 静态底座 + 5 大 L1 常驻核心记忆块（约 `3k~6k` Token，跨数小时字节级 100% 恒定）**：
  1. **管家行为准则**（日常舒适信心不足优先 `NO_OP` 宁静勿动；疑似人身/消防/闯入安全隐患必主动核实或交 `RiskRouter` 强复核）；
  2. **`house_atlas`（空间与设备静态能力底表）**：房间连通关系、相机视野、全屋设备 ID 与可调属性范围（**严禁在此处塞入每秒跳动的实时温湿度数值，防止 `0.1°C` 微变冲毁后续几万 Token 的 Prefix KV-Cache**）；
  3. **`family_profiles`（成员与作息画像）**；
  4. **`pinned_directives`（主人显式立的规矩 & 带有效期的阶段性交代，如“周末爸妈住客卧”）**；
  5. **`taboos_and_lessons`（连续手动纠偏生成的红线禁令）+ `established_routines`（跨多天印证稳定的日常默契）**。
- **第 2 层 · 交接班滚动简报（`Handover Briefing`，约 `1k~2k` Token，仅在会话压缩 Compaction 时刷新）**：
  - 提炼压缩点之前所有**未闭环跨时段状态**（如“主卧凌晨 02:40 才熄灯入睡”、“厨房 17:20 开火炖汤仍在保温”、“老人进卫生间时长”）与近 24~48h 关键脉络，确保跨昼夜因果不断档。
- **第 3 层 · 连续只追加的活体时间线（`Append-Only Live Session Stream`，`0 → 48k` Token 自动 Compaction）**：
  - 每次唤醒将 `(butler_seq .. to_seq]` 去重后的新增物理事件与房间状态变化直接 **Append 追加**到历史会话尾部，Agent 本轮的工具观察、动作决策、`set_watch` 待办也原样留在同一连续消息流中（`48k` Token 足以容纳普通家庭 **1.5～3 整天** 的全部有效事件，每次唤醒前 `95%+` 上下文直接命中 Prefix KV-Cache）；
  - **图片“过轮瘦身”**：当轮附带的已涂黑关键帧（或纯文本模型经 `VisionDescriber` 转译的客观场景描述），在进入历史轮次后自动瘦身为单句客观文字记录，杜绝历史 base64 撑爆会话。

### 2. 标准 Agent 工具集与有界循环（`maxSteps = 8` 安全上限）
单次唤醒运行标准 Agent 工具调用循环（安全上限 `8` 步防异常死循环，收尾步汇总决策与审计摘要）：

| 工具类别 | 工具签名（强类型编译期 Schema） | 执行语义与安全约束 |
| :--- | :--- | :--- |
| **A. 只读主动感知与档案检索**<br>*(同一步内可 `async` 并行执行)* | `inspect_camera(cameraId, roiRect?)`<br>`query_world_state(roomId?, recentMinutes?)`<br>`recall_memory(ftsQuery, roomId?, deviceId?)` | 零物理副作用；`inspect_camera` 从内存环缓或实时流抓最新一帧已涂黑图，单轮最多补看 2 次；`recall_memory` 检索 L2/L3 `FTS5` 长期家庭档案 |
| **B. 记忆写入与物理交互**<br>*(物理控制穿过下方薄拦截器)* | `pin_directive(note, roomId?, expiresAt?)`<br>`propose_memory_candidate(fact, roomId?, deviceId?)`<br>`control_device(deviceId, property, value, reason)`<br>`ask_via_speaker(roomId, shortPrompt)`<br>`notify_owner(severity, title, body)` | `pin_directive` 仅在转达住户显式交代时写入 L1；Agent 自身观察推测一律调 `propose_memory_candidate` 写 L2 候选笔记；`control_device` 穿过工具层薄安全拦截器 |
| **C. 跨分钟零阻塞挂起与终结** | `set_watch(watchGoal, roomId?, deviceId?, keyword?, checkAfterSecs?, expiresInSecs)`<br>`finish_turn(decision: NO_OP \| ACTED \| WATCHING \| AWAITING_APPROVAL \| ESCALATED, auditSummary)` | `set_watch` 将待办条件落库 `WatchRegistry` 并立刻释放协程；`NO_OP` 为一等公民静默出口 |

### 3. 设备控制下发前的「四道内核硬关卡」与两阶段幂等动作账本（`ActuationPipeline`）
当模型发出副作用工具调用（`control_device` / `ask_via_speaker` / `notify_owner`）时，`ButlerHarness` 在真正触达硬件或外部通道前按序执行四道确定性检查：
1. **关卡 1 · 情境冷却锁（内核级安防豁免）**：若 `(deviceId, property, houseMode)` 处于住户人工接管冷却或米家中枢自动化避让期内——**仅当当前 Turn 的触发源是内核已核实的物理 `SafetyAlert`（或复核确认的紧急险情）且动作属于白名单避险操作（断电/关火/排风/照明）时才由内核授予豁免**；普通指令一律拦截并返回 `BLOCKED_BY_COOLDOWN`。
2. **关卡 2 · 思考期物理新鲜度校验与锚定基线幂等去重（`StalenessGuard` + `action_ledger`）**：
   - 核查从本轮唤醒水位 `wakeToSeq` 到此刻最新 `latestIngestSeq` 的思考空窗内，`events` 表中该 `deviceId` 是否刚产生了住户手动操作或中枢联动——若有，立即中止下发旧指令，杜绝慢半拍抢开关；
   - 核查以**未提交游标基线 `base_butler_seq`** 锚定的两阶段幂等账本 `action_ledger(base_butler_seq, action_kind, target_key, target_value, status: IN_FLIGHT | SUCCEEDED)`（不绑易随新事件漂移的 `wakeToSeq`）：若前次 Turn 被高优抢占或进程崩溃后重跑同一基线窗口，发现 `SUCCEEDED` 记录则直接跳过（不重复控家、不二次音箱发问）；若发现上次崩溃遗留的 `IN_FLIGHT` 记录，对设备控制先向 `HomeDriver` 实查最新属性对账再决定是否补发，对语音播报/通知等一次性动作默认视为已送达不再重放。
3. **关卡 3 · Fail-Closed 高危拦截转异步审批单（`ActuationGuard`）**：计算 `max(builtinRisk, driver.classifyCommandRisk)`（门锁非上锁动作、安防撤防、对外紧急呼叫一律 Fail-Closed 判为 `Irreversible`）。命中 `Irreversible` 时生成带 `120 秒 TTL`、一次性 `approvalToken` 及创建时刻状态快照 `expectedPreState` 的 `PendingApproval` 单据推给客户端，**立即向模型返回 `QUEUED_FOR_ADULT_APPROVAL`、引导 `finish_turn(AWAITING_APPROVAL)` 提交 `butler_seq` 并立刻释放慢轨锁（绝不在协程内阻塞死等 120 秒）**；成年住户当次核身点确认时，服务端二次重跑新鲜度与 `expectedPreState` 校验，状态已变则作废旧单。
4. **关卡 4 · 下发前预写 `IN_FLIGHT` 账本与自回声登记（防 MQTT 回执竞态）**：**在发起 `HomeDriver.execute()` 网络调用之前**即写入 `action_ledger(status = IN_FLIGHT)` 并在 `OverrideDetector` 中预登记 `InFlightButlerAction(expectedValue)`（仅当传输层明确返回未送达失败时才回滚移除），确保毫秒级先于 HTTP 响应到达的局域网/MQTT 属性推送绝不被误判成人工接管；收到回执后更新账本为 `SUCCEEDED`（百分比属性 5s 内自动吸附硬件量化回执如 `70 -> 69`，温控保持 `0.05` 精度捕捉实体面板 `1°C` 微调）。

### 4. `EpisodeThread` 生命周期状态机与优先级抢占（Preemption）
```text
[新唤醒] ──►匹配活跃 Watch/同房间未结案线程?──► 复用或新建 EpisodeThread (ACTIVE)
  │
  ├─► 调 finish_turn(NO_OP / ACTED) ──────► 房间连续平静满 5 分钟 ──► 压成 1 行纯文本入 WorkingMemory，剥离老图 ──► CLOSED
  ├─► 调 set_watch(...) + finish_turn ────► 持久化至 SQLite 并立刻释放慢轨锁 ──► WATCHING ──►(命中事件/定时)──► ACTIVE
  └─► 命中 Irreversible + finish_turn ────► 推审批单并立刻释放慢轨锁 ────────► AWAITING_APPROVAL ──►(核身确认/120s超时)
```
- **严格分流与按优先级协程抢占**：慢轨 `SingleFlightRunner` 持有 `currentTurnJob: Job?` 及其优先级（`PERIODIC < URGENT < DIRECT_USER < SAFETY`）：
  1. **仅物理硬安防 `SafetyAlert`** 在入队瞬间由 Tier 1 快轨直达 `RiskRouter` **0ms 独立发警**（住户日常 App/语音 `DIRECT_USER` 指令绝不触发警报通道！）；
  2. 只要新到达唤醒满足 **`incoming.priority > current.priority`**（例如 `SAFETY` 或 `DIRECT_USER` 到达时，无论当前慢轨跑的是 `PERIODIC` 还是卡在慢网络的 `URGENT`），均立即调用 `currentTurnJob.cancel()` 中断低优在途推理（已发生副作用由 `action_ledger` 保证重跑幂等），0 等待切入高优 Turn！

### 5. 疑似险情独立强复核与本机 `RiskRouter` 持久化双阶段超时降级
当管家调用 `notify_owner(severity = INFERRED_EMERGENCY)`（如视觉发现疑似浓烟、老人跌倒久静或陌生人闯入）时：
1. **先持久化再计时（防崩溃丢警）**：`RiskRouter` 立即在 SQLite `pending_emergencies` 表写入待裁决记录与绝对截止时间戳 `deadline_ms = now + 18s`，启动不可被重试绕过的硬计时器；
2. **双阶段快速探活与独立复核（与 `InferenceRouter` 超时严格统一）**：① 调独立快响应强复核模型（**连接与首字节探活超时 `<= 6 秒`、流式总完成硬上限 `<= 16 秒`、禁用退避重试**——外网断网或网关挂死在 `6 秒` 内即刻失败转入本地降级，外网正常时留足 `16 秒` 供多图难反例比对以杜绝把电视火焰误判拉警笛）；② 仅对“疑似跌倒/久静”非对抗关怀场景同步通过房间音箱询问；
3. **严格裁决与断网夜间可靠触达**：
   - 仅当强复核模型在限期内明确判定误报（或纯跌倒关怀收到本人明确活动/回应）时，才结案归入反例集；**未核身现场语音绝不能推翻强复核确认的火情或闯入**；
   - 确认为真险情，或因断网 `6s` 探活失败 / `18s` 总截止未排除 → 立即触发饱和告警：外网可用时全渠道强推；**外网不可达（尤指夜间家人随身手机因零后台进入 Android Doze 冻结态）时，主告警通道直接走 ① 局域网直驱卧室/全屋米家音箱与中枢网关本地最大音量报警 + ② 主机平板/手机本机最大音量警笛与屏幕红闪**，辅以 ③ 同网当前在线客户端 WebSocket 强弹窗（并为床头伴随手机提供可选的“插电夜间局域网哨兵保活”开关）及插卡主机蜂窝回退。

### 6. 四层认知记忆与无控家权限的夜间 `DreamingJob`
- **四层认知存储（SQLite `memories` 表）**：
  1. `WORKING`（24h 滚动结案摘要，自动过期）；
  2. `CANDIDATE`（单次观察候选，记录 `support_count`、`contradict_count`、`distinct_days` 与来源 `episode_ids`，**不注入静态 `system` 前缀、不干预控家决策**）；
  3. `CONFIRMED`（跨 `>= 3` 个不同自然日重复印证且反驳率 `< 15%` 晋升，或住户显式确认 / `set_home_note` 写入 `user_told` 永久置顶）；
  4. `OVERRIDE_CONSTRAINT`（同一情境下住户连续人工接管 `>= 2` 次自动生成的负向禁令，优先级高于普通 `CONFIRMED` 习惯）。
- **夜间离线 `DreamingJob`（物理级无动作风险）**：
  - 触发门禁：当地时间 `03:00~05:00` 家庭睡眠平稳期 + 主机处于充电态且电量 `>= 60%` + `BatteryManager` 电池温度 `< 39°C`。
  - **工具沙盒隔离**：`DreamingJob` 仅传入只读历史表与记忆表写接口，**编译期根本不挂载 `HomeDriver`（物理上不可能在半夜误开灯或开空调）**。
  - 三步流水线：`Observe`（聚合当日 Episode 与接管记录，严禁给未知访客编造姓名）→ `Promote & Propose`（跨天高支持项晋升 `CONFIRMED`；若某条 `CONFIRMED` 规则连续 14 天执行 `>= 10` 次且人工接管率为 `0%`，生成一张**「建议一键沉淀为米家原生自动化」**提案卡片供主人审阅）→ `Prune & Quota`（合并重复记忆，严格清理超期归档图片保证总磁盘占用 `< 配额上限`）。

### 7. 弹性多模型推理路由器（`InferenceRouter`）
针对网关与端侧后端的工程怪癖做统一归一化：
- **调用方自管弹性策略**：日常管家 Turn 连接超时 `5s`、单步总超时 `25s`（遇 `429/502/503` 最多 2 次随机抖动指数退避；遇配额 `402/403` 立即切备用模型链）；**`RiskRouter` 险情复核专用档严格对齐 §4.5（连接/首字节 `<= 6s`、流式总完成 `<= 16s`、零重试）**；一切远端调用出口统一穿过 `EgressGate` 按 `EgressPolicy` 逐模态裁剪校验。
- **供应商方言适配器（`ProviderDialect`）**：
  - `ReasoningCompatDialect`（`gpt-6*` 系列）：强制合并纯字符串 `system`，自动剥离 `max_tokens` 与 `response_format` 字段，映射 `reasoning_effort`；
  - `MimoDialect`（`mimo-v2.6-flash`）：映射二值 `thinking: {"type": "enabled"|"disabled"}`；
  - `LocalLlamaDialect`：路由至本机 `:inference` 进程（当开启 `zeroEgress = true` 纯本地模式或检测到外网断开时，`EgressGate` 硬锁死一切外部 HTTP 调用，自动切纯本地链路与端侧离线语音识别）。

---

## 五、无头服务层（`:core-server`）内部协议与安全机制

即使 UI 与服务端打包在同一个 `.apk` 里，`:core-server` 依然是完全独立的 **内嵌 `Ktor Netty`（`ktor-server-netty`）无头服务端**（因 `ktor-server-cio` 不支持服务端 HTTPS `sslConnector`，采用原生支持 TLS 的 Netty 引擎 + Android 标准 `PKCS12` 密钥库并排除 `META-INF/INDEX.LIST` 打包冲突；Slice 1–3 未开启配对前强制仅监听本机回环 `127.0.0.1`，Slice 4 起监听局域网 TLS `18443`），确保未来米家 App 只需实现同一套 HTTP/WS 客户端即可无缝接替：

1. **自动主客发现、换机主动退位与 `home_epoch` 防双主脑裂（Android `NsdManager`）**：
   - 主机激活后广播 `_miloco._tcp.`，携带 `home_id`、单调递增代次 **`home_epoch`**、每次导入新生成的唯一实例号 **`host_instance_id`** 与公钥指纹 `cert_fp`。
   - **三层防双主保护**：① 在旧主机执行「导出搬家交接快照（或局域网直传换机）」时，**旧主机在导出完成瞬间即主动切入 `STANDBY_EXPORTED` 停用控家调度**（手动导入离线备份文件时强制弹窗要求用户确认旧设备已断电/停用）；② 新主机导入快照时自动生成全新 `host_instance_id` 并令 `home_epoch = old_epoch + 1`；③ 任何主机在局域网探测到同 `home_id` 更高 `home_epoch`（或同代次冲突实例）时立即自动退为客户端并告警。
2. **扫码配对、原生证书钉扎与搬家免重配继承（QR + SPAKE2 + Certificate Pinning）**：
   - 客户端为**纯原生 Kotlin `OkHttp / Ktor`**，新手机扫主机二维码（临时 SPAKE2 一次性口令 + 主机 `cert_fp`）完成双向密钥协商后，在客户端 `OkHttpClient` `CustomTrustManager` 中**钉扎主机公钥指纹 `cert_fp`**，长效会话凭证存入 Android 硬件 `Keystore`；
   - **搬家身份无缝继承**：主机的 `PKCS12` TLS 身份密钥对（日常在本地由 Keystore 主密钥信封加密存储）与已配对客户端会话表随整家搬家快照一并经用户搬家口令 `AES-256-GCM` 加密迁移至新平板/手机，新主机接管后 `cert_fp` 保持连续，**全家人手机无需重新扫码即可自动无感重连新主机**。
3. **会话级 RBAC 与高危动作成年人当次核身**：
   - 每个配对客户端会话与外部 MCP Token 均显式绑定 `MemberRole`（`ADMIN` / `MEMBER` / `CHILD` / `GUEST`）：
     - `ADMIN`：可编辑隐私遮罩、成员名册、导出/导入整家加密快照、设置应用级成年审批 PIN 码及审批高危动作；
     - `MEMBER`（成年家庭成员）：日常控家、修改普通记忆；确认 `PendingApproval` 执行开锁/撤防等 `Irreversible` 动作时，**在个人随身私人手机上强制调起 Android `BiometricPrompt` 当次核身；而在客厅公共常驻平板/旧手机看板上（为防止同一平板系统账号录入了儿童指纹），默认禁用系统指纹放行，必须输入应用级独立成年审批 PIN 码或一键转发至家人私人手机确认**；
     - `CHILD` / `GUEST` 及无声纹核身的室内音箱环境语音：**硬性拒绝批准任何 `Irreversible` 动作、拒绝调用 `set_home_note` 篡改永久家庭规则、拒绝读取监控关键帧与完整审计日志**。
4. **单连接多路复用增量 WebSocket（`/ws?since_seq=...`）**：
   - 伴随手机锁屏唤醒重连时携带本地最后收到的 `since_seq`，服务端一次性补齐期间增量的设备变化、管家决策摘要与待审批卡片，省电且零状态闪烁。
5. **官方 Kotlin MCP SDK `/mcp`（局域网/隧道 Host 头显式放行）与双向推送托管准入**：
   - 通过 `io.modelcontextprotocol:kotlin-sdk` 在 `/mcp` 暴露且仅暴露 **3 个高层委派工具**（强制 `Authorization: Bearer <token>` 鉴权，并**显式关闭 SDK 默认仅限 `localhost` 的 `DnsRebindingProtection` 或注入本机局域网/Tailscale/Tunnel `allowedHosts` 白名单**，确保超级小爱 / MiClaw / Claude 可跨局域网与受控隧道正常调用）：
     1. `ask_butler(request: String)`：自然语言委派跨房间控家或现场核实（如“帮我看下厨房火关没关”、“我快到家了先把客厅空调打开”）；
     2. `get_home_summary(scope?: String)`：获取紧凑全屋态势、在场概况与近期管家动作摘要；
     3. `set_home_note(note: String, expiresAt?: String)`：写入临时或长期家庭交代（需 `ADMIN`/`MEMBER` 角色 Token；如“今晚爸妈住客卧，半夜起夜走廊灯调到 15%”）。
   - **防提醒黑洞硬门槛**：外部主助手请求将通知模式从 `STANDALONE` 切换为 `DELEGATED`（由主助手统一把关日常提醒）时，服务端强制向其注册的 **A2A 入站唤醒端点或签名 Webhook 发送一次双向连通性探活 Challenge**——校验通过且周期心跳正常才移交日常通知权；纯单向拉取式 `/mcp` 客户端一律保持 `STANDALONE`，确保“暴雨没关窗”等主动服务提醒绝不被黑洞吞没。

---

## 六、客户端与设备治理（`:app` Jetpack Compose：手机锁竖屏 + 平板横竖屏自适应）

### 1. 同包启动自动主客选角状态机（`AppBootCoordinator`）
同一个 `.apk` 安装打开后按三步零困惑定角：
1. **已绑定状态直入**：若本机 `DataStore` 已记为 `HOME_HOST` → 确保 `HostForegroundService` 运行并渲染主机控制台/看板；若已配对远端主机 `COMPANION_CLIENT` → **完全不启动本地 `HostForegroundService` 与 `:inference` 进程（零后台常驻耗电）**，直连家庭主机。
2. **首次启动局域网自动嗅探（`1.5s` `NsdManager` 扫描）**：
   - 若发现局域网内已有活跃 Miloco 主机 → 首屏高亮一键推荐**「发现家中的家庭管家主机（如客厅小米平板），扫码作为随身客户端接入」**；
   - 若局域网尚无主机 → 提供清晰双选：**「将本设备（推荐插电闲置手机或客厅平板）设为本宅家庭管家主机」** 或 **「输入远程隧道地址接入已有主机」**。

### 2. 手机竖屏锁定 vs 平板横竖屏双自适应工程实现（解耦物理形态与分屏窗口宽度）
严格区分 **「物理屏幕尺寸决定旋转策略」** 与 **「当前窗口宽度决定单双栏布局」**，避免平板进入窄分屏时错误触发方向锁死：
- **旋转策略判定（按物理屏幕最大窗口短边 `WindowMetricsCalculator.computeMaximumWindowMetrics()`）**：物理短边 `< 600dp` 判定为**手机硬件**（锁定竖屏）；物理短边 `>= 600dp` 判定为**平板/大屏硬件**（始终允许横竖屏自由旋转，分屏下亦不改方向锁）。
- **布局自适应判定（按当前实时窗口 `WindowWidthSizeClass`）**：`Compact (<600dp)` 渲染单栏底栏布局（涵盖手机竖屏与平板窄分屏），`Medium/Expanded (>=600dp)` 渲染双栏/多宫格大屏布局。

| 物理终端形态 | 屏幕方向控制（`MainActivity`） | Compose 自适应布局与专属交互 |
| :--- | :--- | :--- |
| **手机硬件**<br>(物理屏幕短边 `< 600dp`，如 `Redmi K90 Pro Max` 或闲置旧手机) | **运行期强制锁定竖屏**<br>`requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT` | • **单栏紧凑布局 + 底部导航栏（Bottom NavigationBar）**：单手拇指热区完成概览、房间设备卡片、管家对话/透明记忆、事件与接管审计切换；<br>• **竖屏纯黑待机看板**（旧手机插电立在支架当主机时）：上方大字时钟/温湿度/全屋状态，中部极简管家最后一条静默日志，底部受生物识别/PIN 保护的唤醒与审批入口。 |
| **平板 / 中控屏硬件**<br>(物理屏幕短边 `>= 600dp`，如 `Xiaomi Pad`) | **横竖屏自由旋转全支持**<br>`requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER` | • **横屏全屏（`Expanded`）**：左侧常驻 `NavigationRail` + **主副双栏/三宫格客厅中控布局**（左栏全屋房间实时态势与快捷开关，右栏实时融合时间线 / 管家对话与透明记忆同屏并排，零层级跳转）；<br>• **竖屏或分屏（`Medium / Compact`）**：平滑回流为双列网格或单栏布局，不跳变屏幕方向；<br>• **横竖自适应纯黑 OLED 常驻中控看板**：纯黑 `#000000` 背景 + **每 60 秒 `±6dp` 正弦像素微移防烧屏** + 夜间环境光联动超低亮度（高危审批强制走生物识别/PIN 或转交私人手机）。 |

### 3. 安卓主机 7×24 保活（Android 15 `targetSdk 35` 合规）与 `BatteryManager` 三级温控阶梯
当手机或平板切换为 `HOME_HOST` 主机模式时：
- **合规前台服务保活（严禁使用有 6 小时限额的 `dataSync`）**：在 `AndroidManifest.xml` 中同时声明 `FOREGROUND_SERVICE_CONNECTED_DEVICE` 与 `CHANGE_WIFI_MULTICAST_STATE` / `CHANGE_WIFI_STATE` 满足 Android 14/15 前置权限校验，`HostForegroundService` 默认且仅以 **`connectedDevice`** 类型启动（无每日 6 小时时长限制，合法支持 `BOOT_COMPLETED` 开机后台自启；专职插电主机向导推荐关闭系统锁屏密码以消除断电重启后的 Direct Boot 待解锁空窗）；后台自启尚未回到前台前仅保持 IoT/MQTT 与 RTSP 在线并显式提示“待首次点亮前台恢复本机 `CameraX`/`AudioRecord`”，回到前台后再动态叠加 `camera | microphone` 类型，绝不后台强绑本机镜头引发崩溃。
- **长时插电温控与电池保护三级阶梯（严格遵守 `EgressPolicy` 逐模态授权）**：
  - **正常态（电池温度 `< 39.0°C`）**：全功能运行（本地守门 `1~3m` 巡检 + 正常抽帧 + 允许夜间 `Dreaming`）；长时插电满电时温和引导开启澎湃 OS 系统级「智能充电保护 / 80% 限充」；
  - **温升节流态（`39.0°C ~ 42.0°C`）**：抽帧降至 `0.5 fps`、平稳期巡检拉长至 `5~10 分钟`、推迟夜间 `Dreaming` 并暂停本地 `:inference` 重负载——**若 `allowTextStateEgress == true` 则经 `EgressGate` 按授权裁剪（未开图片授权则仅发纯文本黑板）切远端网关；若 `zeroEgress == true` 或禁文本外发则绝不违约上传，自动退守低功耗 0-Token 传感器/门锁融合待温度回落**；
  - **过热保护态（`> 42.0°C`）**：立即暂停所有视频抽帧与本地模型进程，仅保留极低功耗的米家 MQTT 传感器/门锁监听、快轨硬安防告警直通与客户端控制服务，并发主机散热提醒，温度回落至 `38.0°C` 以下自动恢复。

---

## 七、官方 Fork 零侵入扩展接口与垂直切片开发顺序

### 1. 七大官方 Fork 替换缝隙（`:core-domain` Kotlin `interface`，零改动 `:core-harness` 与 UI）
1. `HomeDriver`：开源提供 `MiotHomeDriver` + `HomeAssistantDriver`；官方可替换为米家内部高速直连 SDK 与原生米家自动化规则一键下发接口。
2. `CameraSource`：开源提供 `CameraXSource`（本机镜头）+ `RtspCameraSource`；官方可直接插入签名版 **Android 米家私有相机 P2P SDK** 瞬间解锁全系米家摄像头。
3. `ContextSource`：开源提供局域网 Wi-Fi/NSD 到家探测与天气；官方可接入澎湃 OS 系统级来电状态、小米手环/手表入睡事件、小米汽车返程 ETA 与全屋小爱声场定位。
4. `GateModel` & `InferenceBackend`：开源提供弹性多模型云端路由（任意 OpenAI 兼容网关 / 小米 MiMo）与独立 `:inference` 进程 `LocalServerSocket` 隔离推理监督器（内建真 NDK 编译的 `llama.cpp + libmtmd + 共享 KV MTP` JNI 桥接：面向骁龙 8 至尊版五代旗舰内置 **Qualcomm Hexagon HTP NPU（`v73`–`v85`）→ Adreno OpenCL GPU → Vulkan 1.3 GPU → 动态多变体 Arm64 CPU** 自动级联加速、单模型“一鱼两吃”统一显存/内存管理，以及按需 HTTPS + 流式 `SHA-256` 校验的开源 GGUF 模型中心）；官方可进一步替换为私有签名 QNN / 玄戒 NPU HAL 或自训时序 JEV 模型。
5. `SpeechTranscriber`：开源提供 `EgressPolicy` 门禁网关 `/v1/audio/transcriptions` + **独立 `:inference` 进程真实 `Sherpa-ONNX v2.0.3` 离线中文 Paraformer ASR（优先尝试 Android `NNAPI` 下沉骁龙 Hexagon NPU，自动回退大核 CPU；未安装离线权重时诚实返回未就绪绝不偷跑系统默认云端 `SpeechRecognizer`）**；官方可替换小爱端云协同 ASR + 家庭成员声纹核身。
6. `CompanionRelay` / `CloudAgentIngress`：开源提供局域网直连 + Tailscale/Tunnel/自建中继；官方替换为小米云端加密通道与超级小爱云端入口。
7. `NotificationChannel`：开源提供局域网米家音箱/中枢警报、本机声光与客户端 WS 强提醒；官方替换为澎湃 OS 强提醒通知、超级小爱 A2A 双向主动播报与紧急电话触达。

### 2. 纯原生 Kotlin Android 一步到位开发顺序（Slice 1 → Slice 6）

| 垂直切片 | 交付内容与工程闭环标准 |
| :--- | :--- |
| **Slice 1 · 纯原生安卓双形态底座、融合心脏与温控保活** | 清理旧跨端原型，立起纯 Kotlin Android Gradle 多模块工程（`:core-domain` / `:core-storage`[`sqlite-bundled`] / `:core-fusion` / `:core-server`[Ktor Netty 仅绑 `127.0.0.1` 回环] / `:app`）；跑通双游标 `EventQueue`、0-Token 融合黑板、Fail-Closed `ActuationGuard`（RBAC + 应用级成年审批 PIN）、精确 `OverrideDetector`、带 `home_epoch` 原子快照、`HostForegroundService`(`connectedDevice`) + `BatteryManager` `>42°C` 温控熔断，以及**手机锁竖屏 + 平板横竖屏自适应 Compose 界面与防烧屏纯黑看板**；在 Linux 宿主机跑通 `./gradlew test` 并打出首个 `app-debug.apk`。 |
| **Slice 2 · `ButlerHarness` 大脑 + `RiskRouter` + 记忆/Dreaming + MCP + 离线评测** | 完成 `:core-inference`（网关弹性路由器 + 方言抹平）、`:core-harness`（三段式 KV-Cache、`4+1` 步主动感知循环、`set_watch` 挂起续跑、动作前四道关卡与 `action_ledger` 幂等账本、**本机 `RiskRouter` 快轨直通与双阶段 `6s/18s` 超时复核状态机**、四层记忆 `FTS5`、夜间 `DreamingJob`）、官方 Kotlin MCP SDK `/mcp` 3 工具（仅回环/Bearer 鉴权），以及 `:eval` 纯 JVM 离线回放 Benchmark CLI（完整输出 6 项硬指标）。 |
| **Slice 3 · 接通真实米家全屋设备 + 局域网在场探测（单机主机闭环）** | 完成 `:core-miot`（小米免密扫码 OAuth2、单宅 `homeId` 隔离、`MiotSpecResolver` SQLite 缓存与 Fail-Closed 语义映射、已触发硬安防接入即直通 `RiskRouter` + 支持 `/api/websocket` 局域网实时推送的 `HomeAssistantDriver`）与局域网 Wi-Fi 到家 `ContextSource`；在未开启局域网配对前 Ktor 保持仅绑 `127.0.0.1` 本机且默认锁定一切 `Irreversible` 写操作需本机成年 PIN 确认，安全开启单主机接管真实米家设备 7×24 试运行。 |
| **Slice 4 · 局域网配对安全与加密搬家 + 本机镜头/RTSP 视听管线** | 开放 `:core-server` 局域网 TLS `18443`（`PKCS12` 密钥库 + `NsdManager` mDNS 自动主客分角 + QR/SPAKE2 原生证书钉扎配对 + 私人手机 `BiometricPrompt` 一次性高危审批令牌 + 继承 `cert_fp` 的 `AES-256-GCM` 整家加密快照搬家），并完成 `:core-media-android`（`CameraX` + `MediaCodec` RTSP、前置涂黑、块级帧差、音频静音门与 VAD→ASR），打通视听传感全模态高危防误报闭环。 |
| **Slice 5 · 手机 + 平板多真机协同打磨与真实数据飞轮** | 实机联调“平板横屏/闲置手机作主机 + `K90 Pro Max` 作纯伴随客户端”全链路（锁屏重连增量补齐、跨网 Tailscale/Tunnel 访问、导出即退位防双主切换、沉淀米家规则提案卡片），导出脱敏真实家庭 Episode 扩充 `:eval` 基准集。 |
| **Slice 6 · 独立 `:inference` 进程隔离推理协议、模型包校验与 Shadow Mode 飞轮** | 完成 Android `:inference` 独立进程 `LocalServerSocket`（同 UID 强校验 + 帧级令牌鉴权 + `Application.onCreate` 进程隔离 + 崩溃自愈监督器）、流式 `SHA-256` 按需模型包校验隔离器（`OnDemandModelPackManager`）与 `NativeInferenceEngineHook`（`llama.cpp` / `Sherpa-ONNX` NDK 挂载缝隙，保持基础 APK `< 50MB` 免捆绑百兆权重）、校准 JEV Logit 特征门禁 Shadow Mode 监控，通过 `:eval` 验证重型调用削减 `>= 90%` 且关键险情零退化。 |
| **Slice 7 · 骁龙 8 至尊版五代真实 NDK 原生推理引擎（Hexagon NPU + Adreno OpenCL/Vulkan + Sherpa-ONNX）** | 面向红米 K90 Pro Max 等骁龙旗舰交叉编译并打包真实 `llama.cpp` 动态后端（`libggml-hexagon.so` + `libggml-htp-v73..v85.so` + `libggml-opencl.so` + `libggml-vulkan.so` + 全 7 档 `libggml-cpu-android_*.so`）、`Sherpa-ONNX v2.0.3` 与 `libmiloco_native_inference.so`；支持 `Hexagon NPU → Adreno OpenCL → Vulkan → Oryon CPU` 零崩溃自动降级级联、单 GGUF “一鱼两吃”（零生成单步 JEV `"WAKE"/"SLEEP"` Logit + 本地 ChatML Tool-Calling 对话）及 3 档推理路由模式（端云协同 / 纯本地大模型 / 纯云端轻量）与近三个月开源模型一键下载校验热加载。 |
| **Slice 8 · 经典米家 & 小米风格全量 UI 重构（单机一体机优先）** | 启动即直入单机一体机模式，取消无提示虚假样板间与极客调试术语；采用经典米家浅灰白画布（`#F5F6F8`）+ 圆角浮卡（`#FFFFFF`）+ 米家绿（`#00B578`）+ 小米橙（`#FF6900`），重塑四栏（`首页/米家`、`管家`、`智能`、`我的`）：大白话实时看家英雄卡、米家房间筛选与独立电源键设备瓷砖（弹窗调亮度/温度/音量）、可视化拖拽摄像头隐私涂黑画板、骁龙 NPU/GPU/模型进度条中心及折叠式开发者实验室。 |
