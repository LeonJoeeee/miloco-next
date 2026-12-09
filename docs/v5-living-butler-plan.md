# [历史归档] Miloco v5 — 活的家庭管家大脑、多模态情景认知与心智透视调试台实施计划（评审修订版）

> **[历史归档说明]**：本文档为 v5 阶段实施记录，其中部分早期方案（如摄像头像素涂黑/隐私遮罩、旧版单麦 ASR 等）已被后续版本移除或重构。当前有效需求、架构与真实状态请以 `docs/requirements.md`、`docs/architecture.md` 与 `README.md` 为准。

## 1. 背景与核心目标

Miloco v4 已打通 Linux 优先 / 四端（Linux / macOS / Windows / Android）同核的底层管道（纯 Kotlin 洁净室 `MISS+CS2` 摄像头音视频直连、本地 CPU `SenseVoiceSmall` 离线转写、4s/15s 自适应 MIoT 轮询、48h/14d 气象与 1:1 米家风格 Web UI）。但在真实家庭使用中，暴露出当前「大脑」仍停留在「安防审计员」形态的 5 个根因缺陷：

1. **厨电误报**：`MiotSpecResolver` 将微蒸烤一体机等厨电归为 `POWER_PLUG` 并将其腔体温度映射到室温 `temperature`，导致 `WorldBlackboard` 在加热升温期间反复触发「厨房室温 5 分钟突变」并促使管家连续播报废话提醒。
2. **冷却红牌反拒主人直令**：虽然内核 `MilocoEngine` 已允许成年直令绕过 30 分钟手工冷却，但 `PromptAssembler` 在直聊上下文里仍注入冷却红牌并写死禁触指令，导致大模型连住户明确打字要求关灯/覆盖时都自我审查拒执行。
3. **语音近音无纠错 + 机械强播报**：ASR 将「管家关灯」误识为「管家关东」时，大脑不结合当前房间亮灯状态纠偏；且 `ButlerHarness` 硬编码只要是 `VOICE_CAMERA` 就无条件经音箱朗读回复，未能区分「眼前肉眼可见操作（静默执行）」与「跨房/不可见操作或问答（简短口语回执）」。
4. **缺少持续运转的「家庭情景认知（Living Situation State）」**：大脑看到的是碎片事件而非连贯的人类情景——不清楚屋里是谁（成员与常客）、刚才在聊什么、正在做什么家务（热饭/办公/聊天）、接下来有哪些时间节点（饭点/吃药），也未在主动视觉变化时真正将脱敏帧喂给多模态模型刷新认知。
5. **调试台画面体验与 Web 功能缺口**：`工程模式 → 视觉机位` 每 3 秒随 WS 销毁重建 DOM 导致闪烁甚至 `onerror` 永久隐藏，缺少流畅实况流与「管家心智透视」；后端已具备的家庭档案、三层记忆管理、定时提醒/看护编辑、隐私遮罩、感知休眠与上下文预览尚未暴露到 Web UI。

**v5 目标**：把 Miloco 从「被动工具箱 + 神经质安防员」升级为「24 小时默默感知全屋的真人感家庭老管家」——知道屋里是谁、在聊什么、在做什么、快到什么点；平时隐身不插嘴、热心但有分寸；眼前能看到的动作静默做好，跨房或需要交代的事简短回一句；人不在绝不空房间瞎提醒；并且在调试台能直接流畅看实时摄像头与管家的实时心智决策。

**默认偏好（已与住户对齐）**：
- 唯一语音唤醒词：`管家`（不与原装小爱音箱冲突）。
- 主动介入初始风格：偏热心贴心（默认起始 `PROACTIVE`，配套严格防复读冷却，用户随时可切 `BALANCED` / `QUIET`）。
- 人物认识方式：家庭成员与常客文字档案 + 可选每人 1 张本地参考照（上传控件处明确提示仅在已授权视觉看图且未开零出网时用于多模态识人，随时可删；严守反身份继承与不瞎猜红线）。

---

## 2. 总体架构与核心不变量

```
┌─────────────────────────────────────────────────────────────────────────┐
│                    Layer A: 0-Token 边缘感知守门                         │
│  MISS+CS2 实流 ──▶ 16×16 灰度帧差（滤除开关灯光影、采前锁遮罩代际）        │
│                ──▶ 自适应 VAD + 回声静音门 ──▶ 本地 CPU SenseVoiceSmall  │
│  MIoT 4s 轮询  ──▶ 室温(CLIMATE_SENSOR) vs 厨电状态机(KITCHEN_APPLIANCE) │
└───────────────────────────────┬─────────────────────────────────────────┘
                                ▼
┌─────────────────────────────────────────────────────────────────────────┐
│    Layer B: 按住宅隔离的情景工作记忆 (LivingSituationState[homeId])       │
│  • roomSituations: 每房 [谁在场 / 活动描述 / 在场置信度 / 最近视觉时间]    │
│  • conversationThreads: 近期听到的日常对话要点（仅归并工具，零控家权限）   │
│  • ongoingTasks: 进行中厨电/家务状态（微蒸烤加热中 → 完成后温和提醒）      │
│  • outreachLedger: 主动关怀防复读账本 + 离家待办延迟队列(DEFERRED_ABSENT)  │
└───────────────────────────────┬─────────────────────────────────────────┘
                                ▼
┌─────────────────────────────────────────────────────────────────────────┐
│      Layer C: 高情商管家大脑 (ButlerHarness + Few-Shots + 统一发声预算)    │
│  • 静态 Layer-1 前缀：真人管家宪章 + 10 组 Few-Shots + 家庭档案/成员备注   │
│  • 动态 Layer-3 当前轮：按角色过滤的情景状态 + 实况设备 + 48h/14d 天气     │
│    + 去重后的新脱敏帧（附参考照；每轮仅发 1 次不随工具步重复上传，落库剥离）│
│  • 统一发声控制：复用 ask_via_speaker 统一单回合 1 句上限 + 严格同房匹配   │
│  • 在场核验硬门禁：人不在家/不在屋里 → 持久化 DEFERRED_ABSENT 绝不空房播报 │
└───────────────────────────────┬─────────────────────────────────────────┘
                                ▼
┌─────────────────────────────────────────────────────────────────────────┐
│               Layer D: 1:1 米家 Web UI + 管家心智透视调试台              │
│  • /api/cameras/{id}/stream.mjpg 流畅实时画面（绑定会话吊销即时断流）      │
│  • 工程模式：心智状态 | 推理与实图(增量上下文预览/Effort) | 听觉 | 视觉 | 神经│
│  • 我的/智能全功能补齐：成员与参考照 / 记忆管理 / 提醒看护编辑 / 隐私遮罩  │
└─────────────────────────────────────────────────────────────────────────┘
```

### 必须死守的工程不变量
1. **Prefix KV-Cache 与出网流量双重可控**：
   - `LivingSituationState`、当前轮实时设备、48h/14d 天气与临时图片**仅在 Layer-3 当前轮注入**，绝不污染静态 Layer-1 系统前缀；
   - 落库 `session_turns` 时强制剥离图片与大块瞬时快照；
   - **出网图片预算统计在真实发往 LLM 的出口层**：记录 `submittedVisionFrameIds` 防旧帧在多次唤醒中重复提交，并在多步工具循环的后续步骤剥离已处理过的 Step-1 base64 图片（仅保留新调用 `inspect_camera` 的图），配合单机位每日出网帧上限（默认 180 帧/天）。
2. **权限、隐私与多宅隔离底线不降级**：
   - **被动对话归并隔离**：90 秒日常聊天归并轮仅授予只读/更新情景工具（`SITUATION_OBSERVER_ONLY_TOOLS`：`update_situation_state` + `finish_turn`），**严禁授予 `control_device`/`trigger_scene` 等控家工具**，杜绝普通闲聊绕过唤醒词误触场景；
   - **RBAC 全链路覆盖**：`/api/situation` 显式纳入 `isRouteAllowedForRole` 仅允许 `ADMIN`/`MEMBER`；`CHILD`/`GUEST` 对话拼装 Prompt 前过滤掉成人对话摘要 `conversationNotes`；
   - **多宅彻底隔离**：`LivingSituationState` 按当前活跃 `homeScopeId` 独立存储，切换多住宅（如主宅 ↔ 度假宅）互不串台，且提交写回前校验 `homeScopeId` 未漂移；
   - **帧缓存代际校验**：主动视觉抽帧在解码前记录机位代际，解码完成后与落盘/出网前双重复核代际，移除机位或导入快照时旧帧立即作废；
   - **房间音频 100% 本地离线**：继续保持零云端 ASR 外发；未勾选摄像头绝不拉流；门锁/撤防 100% Fail-Closed 成年审批；
   - **MJPEG 实时流与会话吊销联动**：每帧校验 `securityManager.isSessionActive(sessionId)` 并注册会话吊销回调，会话吊销、停用机位或断开连接均毫秒级停流。
3. **四端兼容（Android / Linux / macOS / Windows）**：全部核心改动位于纯 Kotlin/JVM `:core-*`，每个切片落地均验证 `./gradlew test :server-host:installDist :app:assembleDebug` 100% 通过。

---

## 3. 分阶段垂直切片实施计划

### Slice 1：根治感官误报（厨电状态机 + 室温隔离）与冷却直令语义修复
- **目标**：彻底消灭「微蒸烤加热当火情连环播报」和「主人直令关灯被冷却红牌顶嘴拒绝」两大体验硬伤。
- **核心改动**：
  1. `core-domain/Models.kt`：`DeviceCategory` 新增 `KITCHEN_APPLIANCE`；`AppliancePhase` 支持温控加热态（`IDLE` / `RUNNING` / `JUST_FINISHED`）。
  2. `core-miot/MiotSpecResolver.kt` & `core-server/MiotBridgeManager.kt`：
     - 识别烤箱、微蒸烤、蒸箱、电饭煲、电水壶、净饮机、空气炸锅等厨电 URN/model 为 `KITCHEN_APPLIANCE`，将其内部温度映射为 `appliance_temp`（绝不再冒充室温 `temperature`）；
     - 升级 `MiotBridgeManager.kt` 持久化缓存键（`miot_spec_cache_v2` → `miot_spec_cache_v3`）确保旧缓存自动平滑重解析。
  3. `core-miot/MiotAuthAndCloudDriver.kt` & `core-fusion/WorldBlackboard.kt`：
     - 在 `MiotAuthAndCloudDriver.kt` 中将 `appliance_temp` 纳入 `IOT_TELEMETRY` 标量集合（确保真实米家轮询确实进入 `WorldBlackboard.recordScalar`，而不是走 `IOT_STATE` 旁路！），并同步透传 `target_temp` 供厨电状态机读取；
     - `WorldBlackboard.recordScalar` 仅对 `DeviceCategory.CLIMATE_SENSOR` 产生「房间温度 5 分钟突变」告警；对 `KITCHEN_APPLIANCE` 的 `appliance_temp` 建立确定性加热状态机（达到加热升温态转 `RUNNING` 且 0 报警，仅当结束回落或状态归零时发 1 次温和 `JUST_FINISHED` 事件）；
     - Web UI 室内均温条（`app.js`）仅统计 `CLIMATE_SENSOR`。
  4. `core-harness/PromptAssembler.kt`：
     - `isDirectChat == true`（文字直聊或显式「管家」语音直令）时不再注入可逆设备 30 分钟冷却红牌，并明确系统规则「30 分钟冷却仅约束无人问津的后台自主巡检，住户明确直令必须直接执行」。
- **验收标准**：
  - 真实 MIoT 轮询路径单测验证：微蒸烤 `appliance_temp` 经 `IOT_TELEMETRY` 进入 `recordScalar`，`36 → 107°C`（目标 `120°C`）期间 0 条室温突变告警且 `appliances` 正确进入 `RUNNING`，结束后仅触发 1 次 `JUST_FINISHED`；
  - 单测验证：书房灯带在 30 分钟冷却期内，住户直令「关灯」/「override」直接调 `control_device` 成功执行。

---

### Slice 2：按宅隔离的活情景认知模型（`LivingSituationState`）+ 人物认识 + 多模态视觉闭环 + 离家延迟提醒
- **目标**：让管家脑子里真正长出连贯的「谁在哪、聊了啥、在干嘛」情景认知，打通主动视觉实图送审与「人不在不提醒」闭环。
- **核心改动**：
  1. `core-domain/HarnessModels.kt` & `Models.kt`：
     - 新增 `LivingSituationState`（`homeScopeId`、`roomSituations`、`conversationNotes`、`ongoingTasks`、`recentOutreach`、`updatedAtMs`）；
     - 扩展 `HouseholdMemberProfile`：`relationTag`（主人/家人/常客）、`appearanceNotes`、`referencePhotoId`；
     - 扩展 `ScheduledReminder` 支持持久化 `deferredUntilMs` / `deferredReason`（区分 `DELIVERED` / `DEFERRED_ABSENT` / `FAILED`）。
  2. `core-harness/ButlerHarness.kt` & `PromptAssembler.kt`：
     - 按 `homeScopeId` 隔离持久化 `living_situation_state_v1_<homeScopeId>`，超过 6 小时自动衰减陈旧在场信息；写入前校验当前活跃住宅未切换；
     - 新增 `update_situation_state` 工具与专用受限工具集 `SITUATION_OBSERVER_ONLY_TOOLS`（供 90 秒日常聊天归并与纯视觉情景刷新使用，**零控家/零场景权限**）；
     - `PromptAssembler` 对 `CHILD`/`GUEST` 角色过滤 `conversationNotes`；
     - **主动视觉闭环与出网预算去重**：后台视觉轮真实附带去重后的新脱敏帧（最多 2 帧）+ 已上传成员参考缩略图（`<= 384px`，最多 4 张，须满足 `egressPolicy.canSendKeyframes && !zeroEgress`）；多步工具循环的后续步骤自动剥离旧步 base64 图片；出网视觉预算（默认 180 帧/天）在 LLM 实际发送层计数；
     - **「人在才提醒，人不在不提醒」三态闭环**：到点提醒前检查真实在场状态（`LivingSituationState` + 传感器 + 近期交互）——无人时标记 `DEFERRED_ABSENT` 持久延迟等待（不触发 `deliverGuaranteedReminderFallback` 空房播报，2 小时内有人回家则温和补提，超时自然结束）；有人时精准投递到**人当前所在房间**的在线小爱音箱。
  3. `server-host/LiveCameraMediaHub.kt`：
     - 补齐遮罩代际先锁后解码防 TOCTOU；
     - 多级视觉触发：静止 5s `16×16` 帧差（0 Token）→ 显著进出/变化（`>= 18/256`，60s 冷却）→ 有新对话且距上次看图 `>= 3m` 或活跃房每 `5m` 轻量刷新；
     - 日常非唤醒语音经 90 秒去抖触发只读情景归并（仅更新心智板，绝不打断谈话）。
  4. `core-server/MilocoHttpServer.kt`：
     - 新增 `GET /api/situation`（显式纳入 `isRouteAllowedForRole`，仅限 `ADMIN`/`MEMBER`）；
     - 新增 `POST/GET/DELETE /api/profile/members/{id}/photo`（服务端缩放压缩 `<= 384px` 存储至 `~/.local/share/miloco4/member_refs/`，仅限 `ADMIN`/`MEMBER`）。
- **验收标准**：
  - 单测覆盖：90s 日常对话归并轮无法调用 `trigger_scene`/`control_device`；跨宅切换情景状态零串台；`CHILD`/`GUEST` 无法访问 `/api/situation` 且聊天 Prompt 不含成人对话摘要；遮罩并发修改拒收旧代际帧；同一视觉帧跨多步/多轮唤醒不重复上传；全屋无人时定时吃药提醒进入 `DEFERRED_ABSENT` 且 0 音箱播报，人回家后精准在所在房间播报。

---

### Slice 3：真人管家行为宪章 + 10 组真实 Few-Shots + 统一大脑自主发声控制
- **目标**：让管家举止自然有分寸，精准实现「眼前关灯静默执行、跨房关空调简短回执、语音近音纠错、热心不唠叨」。
- **核心改动**：
  1. `core-harness/ButlerHarness.kt`：
     - 移除 `VOICE_CAMERA` 结束后无条件强播 `finalSummary` 的硬编码；
     - **做减法统一发声通道**：不另造重复的第 3 个播报工具，而是统一复用 `ask_via_speaker` + `notify_owner` 接入**单回合共享语音预算（非紧急每回合最多播报 1 句）**，且所有常规房间播报强制 `strictRoomMatch = true`（只有 `EMERGENCY` 安全警报允许跨房兜底）；
     - 当 `inputChannel == VOICE_CAMERA` 时：
       - 若大脑执行了当前房间可见的设备操作（如书房关灯）且选择不调用 `ask_via_speaker` → **真正静默完成，0 语音废话**；
       - 若大脑决定向住户交代（如跨房关了主卧空调、执行失败或主动关怀）→ 调用 `ask_via_speaker(roomId = 来源房间, prompt = "主卧空调关好了")` 播报一句极简口语；
       - 兜底防哑巴：若住户是纯信息提问（未执行任何设备控制，也未调用 `ask_via_speaker`），自动在来源房间播报简短口语答复。
     - 主动灵敏度默认起始 `PROACTIVE`（保留设置页一键切换 `PROACTIVE` / `BALANCED` / `QUIET`），配合 `LivingSituationState.recentOutreach` 主题防复读冷却。
  2. `core-harness/PromptAssembler.kt`：
     - 重写静态 Layer-1 系统提示词为「高情商真人老管家行为宪章」；
     - 植入 **10 组高信号真实 Few-Shots**（1. 书房喊「管家关灯」静默关灯；2. ASR 近音「管家关东」结合书房亮灯纠偏静默关灯；3. 书房喊「管家把主卧空调关了」跨房执行+播报一句「主卧空调关好了」；4. 主人直令覆盖 30m 冷却立刻执行；5. 微蒸烤加热升温静默记态、完成温和提醒；6. 朋友闲聊静默吸收人物与话题不插嘴；7. 饭点/吃药点人在家温和提醒一次；8. 到点人不在家静默推迟不空房大喊；9. 热心克制环境建议不擅自乱调；10. 真实安全险情立刻核实强复核）。
- **验收标准**：
  - 单测 + 真网关 `gpt-6.1-terra` 离线回放验证：
    - 书房语音 `"管家关东。"`（书房灯亮）→ 纠偏关书房灯 + **0 音箱播报**；
    - 书房语音 `"管家，把主卧空调关了"` → 关主卧空调 + 书房音箱播报 1 句回执（绝不双播、绝不串房）；
    - 书房语音 `"管家，明天天气怎么样"` → 书房简短播报天气；
    - 厨房微蒸烤升温 `36 → 107°C` → `NO_OP` 静默更新状态，0 播报 0 告警；
    - 朋友日常闲聊 → 静默记录情景，0 插嘴 0 误控设备。

---

### Slice 4：流畅实时摄像头流（MJPEG）+ 管家心智透视调试台 + Web UI 全功能补齐
- **目标**：彻底修好调试台实时看画面体验，让管家的「眼、耳、脑」完全透明可视，并补齐缺失的日常管理入口。
- **核心改动**：
  1. `core-server/MilocoHttpServer.kt` & `server-host/LiveCameraMediaHub.kt`：
     - 新增 `GET /api/cameras/{id}/stream.mjpg`（`multipart/x-mixed-replace; boundary=frame`，~1.5 fps 复用已涂黑缓存帧限并发 `<= 4` 路，严格校验 `ADMIN`/`MEMBER` RBAC 与 `cam.enabled`，并绑定 `securityManager` 会话吊销回调实现吊销即毫秒级断流）；
     - 确认/补齐 Web UI 所需的标准接口封装（`/api/perception/pause`、`/api/privacy-masks`、`/api/memories`、`/api/schedules`、`/api/semantic-watches`、`/api/proposals`、`/api/settings/ai` 支持自定义 OpenAI 兼容网关 / 本地 Ollama·vLLM 模型地址）。
  2. `server-host/src/main/resources/web/`（`index.html` / `styles.css` / `app.js`）：
     - **工程模式升级（5 页签）**：
       1. **`心智状态`**：实时展示 `LivingSituationState`（每房在场人物与活动、最近对话脉络、进行中的厨电与待办、主动关怀冷却与离家延迟提醒）；
       2. **`视觉机位`**：直接播放 `/api/cameras/{id}/stream.mjpg` 流畅实时画面（彻底移除 3 秒重建 DOM 闪烁与 `onerror="display:none"` 隐身 Bug，支持「启停实流 / 手动抓拍 / 快捷开关视觉与拾音 / 遮罩入口」）；
       3. **`推理与实图`**：保留真实送图证据，补齐诚实标注的 **本轮增量上下文预览（`turnContextPreview`，前 4000 字）**、单轮临时切换 **Reasoning Effort**、一键复制 JSON Trace、以及「静默执行 / 音箱播报 / 静默记录」徽标；
       4. **`听觉流`**：修正顶部提示文案为唯一唤醒词 **`管家`**，标注每句是否唤醒及是否已吸收进心智板；
       5. **`设备增量`**：区分环境温湿度与厨电工作态变化。
     - **「我的」补齐清爽二级抽屉（延续 1:1 米家分组风格）**：
       - **家庭档案与常客认识**：增删改成员/常客、关系与外貌备注、上传/预览/删除 1 张参考照（附清晰授权说明）、作息/饭点/吃药习惯与禁断电清单；
       - **管家记忆中心**：L1 置顶规矩增删、人工红线浏览、候选记忆一键确认/删除；
       - **隐私遮罩与感知休眠**：一键「感知总休眠」总闸、摄像头遮罩框选编辑、AI 引擎自定义网关 / 本地模型（Ollama / vLLM）配置入口。
     - **「智能」页补齐管理能力**：支持新建/启停/删除定时提醒（含吃药提醒）与视觉语义看护，支持采纳/忽略 Dreaming 习惯提案。
- **验收标准**：
  - 全 10 模块 `./gradlew test :server-host:installDist :app:assembleDebug` 100% 通过；
  - 真 Chrome DevTools（手机 `390×844` 浅/深色 + 桌面 `1280×800`）逐屏审计截图：MJPEG 实流流畅无闪烁、心智状态实时更新、成员参考照上传预览正常、0 控制台报错、0 失败请求；
  - 真实硬件端到端验收（严守白名单：不触碰书房灯/主卧/门锁，用授权走廊灯、书房摄像头、书房小爱音箱与仿真厨电验证完整闭环）。
