# Miloco Harness v2 架构重构与 100 题质量闭环实施计划

> **状态（优先级已重排）**：Slice 1 已完成并合入 `main`（`9bd3e2c`）。按最新第一性原理对齐，**Slice 2（评测收口）与 Slice 3（`SILENT_MEMORIZE` 收敛 + 声画对齐）已主动暂停**——绝对最高优先级调整为 **P0（Android 真机看真实小米书房摄像头 + 手机桌面临时环境耳端到端验收）**，随后重新从第一性原理设计「白天记忆分类 + 夜间 LLM Dreaming」统一架构。
> **目标**：彻底跳出「打补丁修单个报错」的惯性，基于真实 100 样本实测 + 独立教师 Subagent 6 分类全量复审暴露出的根因，对 Miloco 的 **Harness 调度架构、上下文编排、渠道/角色治理、摄像头管线（移除隐私遮罩 & 规划声画时空对齐）以及 100 题评测基准** 做一次干净、减法优先、保护 Prefix KV-Cache 的系统性升级。

---

## 一、问题总览与根因重新分诊（含纠偏：哪些「假方案」必须立刻否决）

在 Run 6（RTX 3090 本地 `gemma-4-E4B-it-Q4_0.gguf`，代码断言 95/100）后，独立强教师 Subagent 对全部 100 条完整轨迹与未截断回复做了 6 分类复审（详见 `/data/miloco-study-audit/teacher_audit_run6_6bucket.md`）：
- **① 达标**：62 条（占 91 条真实 LLM 样本 68.1%；占 83 条未泄题样本 74.7%）
- **② 工程 / 管线 Bug（代码断言全漏检）**：2 条（`S61`, `S94`）+ Run 3 暴露并已初步修复的 C++ JNI 4 字节 Emoji 乱码（`S50`）与同轮重复控家死循环（`S37/S38/S82/S83/S89`）
- **③ 上下文 / Prompt / 工具设计问题**：8 条（`S11, S12, S60, S65, S89, S92, S95, S100`）
- **④ 评测用例 / 仿真失真**：17 条（9 条未跑真实 LLM 的 `KERNEL_CONTRACT` 单测 + 8 条明文喂入 ID/坐标/关键词的泄题真 LLM 考题 + 41 条漏录 `stepCount/userInput`、`S92/S94` 漏录 `spoken`）
- **⑤ 4B 模型能力上限（应沉淀进微调池）**：7 条（`S04, S05, S09` AQI 误判可用确定性标签根治；真正属于 4B 能力硬骨头的是 `S34, S39, S59, S69`）
- **⑥ 其他（风格 / 产品边界）**：4 条（`S08, S18, S40, S80`）

### 必须立刻否决的 3 个「错误分诊 / 有害补丁」（防越改越乱！）

在写代码前，先明确划掉 3 个看似聪明、实则制造更大灾难的方案：

| 曾考虑的假方案 | 为什么它是错误分诊 / 会造成更大问题 | 正确的系统解法 |
|---|---|---|
| **反模式 A：按用户消息关键词动态隐藏或拦截 `ask_via_speaker`**（例如 App 文字消息没匹配到「音箱/播报」就藏工具，或在执行器里用 `explicitlyRequestsSpeakerBroadcast` 拦截 `BLOCKED_TEXT_CHAT_SPEAKER`） | 1. **脆弱误杀真实需求**：住户在 App 打字「叫楼下儿子下来吃饭」「跟客厅说外卖到了」「提醒书房里的林女士吃药」不含关键词，工具被藏掉或执行器被拦截后管家根本无法发声！<br>2. **摧毁 Prefix KV-Cache**：Gemma 4 的工具声明位于 `<\|turn>system` 开头（原生推理引擎 `seq_id = 1` 单槽固定缓存前缀）。工具列表随消息动态变动或按成年人 `TEXT_CHAT`/`AMBIENT_AUDIO` 拆表，都会触发前缀失效并反复驱逐 3,000+ Token 系统缓存。 | **删除工作区残留的 `explicitlyRequestsSpeakerBroadcast` / `BLOCKED_TEXT_CHAT_SPEAKER` 拦截器（`ButlerHarness.kt:3442`）**；**成年人 `TEXT_CHAT` 与 `AMBIENT_AUDIO` 共享字节级完全一致的 `FULL_BUTLER_TOOLS` 前缀**（保护 `seq_id = 1` 跨渠道缓存命中，环境语音限制由既有执行端 `RBAC_DENIED` 守门）；仅对本身已有独立 `<caller_boundary>` 的 `CHILD/GUEST` 隐藏写类与隐私工具。 |
| **反模式 B：在 `EXECUTED:` 回执或用户消息头里堆负面禁令**（如「请直接用文字回答」「勿调 XXX」「请勿重复调用」） | 已在 Run 4 / Run 5 实测证伪：4B 小模型对紧贴用户指令或回执里的否定词高度敏感，直接引发全局工具调用抑制，导致 12–16 条正常多轮控家跳过 `control_device` 空口说「已经为您打开了」。 | 回执保持简洁中性（`EXECUTED: dev.prop=val`）；重复调用只靠 Harness 内存状态去重熔断，且不将 `ALREADY_*` 噪声写入 `session_turns` 历史。 |
| **反模式 C：试图用复杂代码补丁硬糊所有 4B 智商短板**（如给多键开关写死正则、给长对话加多层重试猜意图） | 补丁叠补丁会让 Harness 状态机失控，且掩盖真正该进教师微调数据池的样本。 | Harness 只做确定性事实（AQI 中文分级、同轮防重发、标点安全截断、渠道隔离、权限边界）；属于 4B 多步注意力/常识局限的样本（如 `S34/S39/S59/S69`）如实归入 ⑤ 类，交给后续「强教师示范 + 微调」闭环解决。 |

---

## 二、7 个真实高频家庭场景端到端推演（检验架构设计是否自洽）

### 场景 1（核心架构辨析）：家人闲聊「明天早上九点飞三亚玩三天」—— `SILENT_MEMORIZE` 的真实逻辑与去留推演

#### 1.1 先澄清现状代码到底怎么跑（不是「不用 LLM 的管线代码」）
在当前代码（`ButlerHarness.kt:1355-1392` + `FastQaDecisionRouter.kt:530-538`）里：
1. 手机/主机麦克风录到 16kHz PCM 原声片段 → 送入本地 Gemma 4 做一次多模态 Prefill；
2. `FastQA` 在该 KV-Cache 上做毫秒级探针打分：`p_need_react = 0.06 (NO)`、`p_danger = 0.01 (NO)`、`p_memorize = 0.94 (YES)`；
3. 命中 `SILENT_MEMORIZE` 后，Harness 回滚探针 Token（保留音频的温热 KV-Cache），**仍然调用同一个本地 Gemma 4 模型**，就地续写 ≤ 64 Token 的一句话客观笔记（提示词：「用一句简短客观的中文记下其中值得记住的家庭日程、习惯或重要状态变化」），耗时 ~300ms、不加载任何工具声明；
4. 代码把生成的这 1 句话写入 `LivingSituationState.conversationNotes` 与 SQLite FTS5 记忆表；全程 0 工具暴露、0 控家、0 音箱发声。

#### 1.2 深度推演：这条独立路线到底是好设计，还是画蛇添足？
把「家人聊到明天去三亚玩」和「主人直接叫管家」放到同一张表里推演 3 种架构选择：

| 架构方案 | 运行机制 | 优点 | 真实缺陷 / 隐患 |
|---|---|---|---|
| **方案 1A（现状三分支）**：`FastQA` 拆出 `SILENT_MEMORIZE` + `LOCAL_SHARED_KV`（3 工具迷你续写）+ `System-2`（完整 16 工具） | 同一模型维护 3 套形态不同的生成路径 | `SILENT_MEMORIZE` 极快（~300ms）且物理隔离工具 | 1. **架构分裂**：维护 3 套提示词、3 套工具集、3 套解析逻辑；<br>2. **能力被阉割**：`SILENT_MEMORIZE` 只能干写 45 字笔记，无法在听到「明天飞三亚」后顺手查一下三亚明天是不是台风暴雨；<br>3. `LOCAL_SHARED_KV` 的 3 工具残缺分支无法查天气/看摄像头/设提醒，且与完整 System-2 职责重叠。 |
| **方案 1B（极简双层：Decisions 只当唤醒门控，唤醒后全进唯一 System-2）** | `FastQA` 只算 2 个布尔门控：`p_danger`（急情）与 `p_wake`（是否值得唤醒：直呼管家 OR 重要家庭日程/状态变化）。一旦 `p_wake=YES`，统一交由唯一的完整 System-2 LLM 自主决定「默默记笔记 / 顺手查天气 / 控家 / 轻声回复」 | 1. **职责极致纯粹**：完全贯彻「Decisions 只决定要不要叫 LLM，叫了之后 LLM 自己决定做什么」；<br>2. **能力上限最高**：听到「明天去三亚」，LLM 自己可以静默记下并顺手 `get_weather("三亚")`，下雨才提醒带伞、晴天保持静默；<br>3. 删掉 `SILENT_MEMORIZE` + `LOCAL_SHARED_KV` + `PASSIVE_OBSERVER` 多余分支，Harness 代码量大幅瘦身！ | 1. **4B 失控风险（当前阶段最现实的风险）**：未经微调的 4B 模型在完整工具集面前，遇到「甲乙闲聊科幻电影」这类非直呼场景时，容易忍不住乱调 `ask_via_speaker` 插嘴或耗时 3~5 秒占用本地推理锁；<br>2. **延迟略增**：单次闲聊记一笔从 ~0.3s 变成 ~1.5~2.5s（有 Prefix KV 缓存时 Prefill 仍很快，但比原地热 KV 续写慢）。 |
| **方案 1C（Codex + 我们一致推荐：保留零工具热 KV 静默摘录 + 砍掉残缺 `LOCAL_SHARED_KV` + 保留单步只读旁听）** | 1. **0-Decode 静默丢弃**（95% 无关噪音/日常水话）；<br>2. **热 KV 零工具静默摘录**（当 `p_need_react=NO && p_memorize=YES` 时，复热 KV 300ms 写 1 句笔记，物理零工具、绝对不乱插嘴、不堵主对话锁；后续微调成熟如需顺手查三亚天气，只需加低优后台只读查询）；<br>3. **唯一完整 System-2**（当 `p_need_react=YES` 时，砍掉残缺的 3 工具 `LOCAL_SHARED_KV` 迷你分支，统一转交完整 System-2，并严格保留现有 `pSensitive` 高敏感控家拦截）；<br>4. **保留单步只读 `PASSIVE_OBSERVER`**：专供 `--legacy-camera-asr` 历史模式（`MilocoServerMain.kt:262`）归并旁听，但修复为成功写 1 条状态即确定性结案（1 步结束，不再 4 步空转）。 | 1. 规避了方案 1B「把被动闲聊直接放进拥有控家/发声权的 System-2」的高风险（Codex `[P1]` 指出 1B 会让闲聊获得执行权）；<br>2. 彻底消灭残缺 3 工具 `LOCAL_SHARED_KV` 与 4 步旁听空转；<br>3. 保留 `pSensitive` 拦截与旧摄像头 ASR 只读落点；未来 4B 经教师微调成熟后仍可平滑演进。 | 仍保留 `p_memorize` 探针与轻量的 300ms 零工具摘录路径（但在未微调 4B 阶段这是性价比最高的物理防误插嘴护栏）。 |

> **待 Leon 拍板确认 #1**：Codex 评审明确指出方案 1B 会把日常闲聊暴露给具备控家/发声权的 System-2，因此推荐 **方案 1C**（保留 300ms 零工具热 KV 静默摘录 + 砍掉残缺 3 工具 `LOCAL_SHARED_KV` + 保留 `pSensitive` 拦截与单步只读 `PASSIVE_OBSERVER`）。你确认采纳 **方案 1C**，还是坚持一步到位做 **方案 1B**？

---

### 场景 2：书房指着空调说「管家把这个关了吧」（声画时空对齐）

- **真实时间线推演**：
  - `t = 0.0s`：住户抬手指着墙上空调，开口说「管家把这个关了吧」；
  - `t = 1.6s`：说完并放下手；
  - `t = 2.2s`：VAD 静音结束，切出 PCM 音频段（带精确 `speechStartMs = 0.0s`, `speechEndMs = 1.6s`）；
  - `t = 2.6s`：System-1 FastQA 判出 `p_wake = YES`，唤醒 System-2 LLM；
  - `t = 2.8s`：LLM 看到输入「管家把这个关了吧」且附带时间戳 `[10:30:00.0 ~ 10:30:01.6]`，发现近两轮无设备指代 → **LLM 自主调用** `inspect_camera(cameraId="cam_study", aroundTimestampMs=1796783400800)`；
  - **关键点**：如果底层只保留「此刻最新 1 帧（`t = 2.8s`）」，抓回来时住户的手早就放下了！
- **管线设计（零 SD 卡、纯 RAM 压缩 GOP 环缓 + 按需局部解帧 + 绝不静默误回退）**：
  - *（已吸收 Codex `[P1]` 纠偏）*：现有 `notifyRoomVoiceActivity` 在整段语音**结束后**才触发（`MilocoServerMain.kt:472`），且 MISS 解包器当前会丢弃 P 帧（`MiotMissCameraClient.kt:812`），因此「等说完再提频解码」抓不到说话过程中的手势，且静默回退到最新帧会导致关错家电！正确方案改为：
  1. **10 秒纯内存压缩 Annex-B GOP 环形缓冲**：`MiotMissCameraClient` 保留完整压缩码流（I 帧 + P 帧，仅 ~200KB–1MB/机位，**平时零额外解码 CPU，零写盘**，感知休眠 / 移除机位 / 导入快照时立即清空）；
  2. **按需局部解码回看**：仅当 LLM 调用 `inspect_camera(cameraId, aroundTimestampMs)` 时，截取覆盖 `aroundTimestampMs` 的那 1 个压缩 GOP（从最近前导 I 帧到目标时间点），在内存中按需解出距 `aroundTimestampMs` 最近的 1 帧返回；
  3. **显式缺失语义（严禁静默顶替最新帧）**：若目标语音时间窗 `[speechStartMs, speechEndMs]` 内没有覆盖帧（例如刚开机/断流），`captureSnapshotAround` 必须显式返回 **`NO_FRAME_IN_TIME_WINDOW`**，绝不静默返回说话结束后的最新 JPEG（避免手已放下误指别的电器）；
  4. **上下文注入与 Prompt**：音频进上下文时显式带上 `[语音录制时段: HH:mm:ss.S ~ HH:mm:ss.S]`；`inspect_camera` 新增可选 `aroundTimestampMs`（或 `lookbackSecs`）；System Prompt 只需 1 句清晰正向原则：「遇到『这个/那个/这里』等空间指代且上文未提设备时，可调 `inspect_camera` 回看说话时刻的画面并结合机位空间备注辨认；若无该时段画面或仍拿不准，轻声确认一句，不要瞎关」。
- **依赖前置**：删除隐私遮罩后，解码路径不再做像素涂黑和 `maskEpoch` 锁校验，按需 GOP 解帧路径会极度简洁轻快。

---

### 场景 3：单轮/多轮控家、多键开关与长对话抗幻觉（`S21–S39, S81–S89`）

- **现状问题**：
  - `S37/S38/S82/S83/S89` 曾在 Run 3 陷入 4~7 次重复调用死循环；加了同轮去重熔断后，`S37` 从 25.8s/7 次降到 3.9s/1 次，`S38` 从 12.2s/5 次降到 2.4s/1 次，`S82/S83` 均为 1 次精准执行；
  - `S61`（`PASSIVE_OBSERVER`）暴露出 **2 个隐藏 Bug**：① `ButlerHarness.kt:2215` `forceTextFinalization` 排在 `isPassiveObserver` 之前，把 `FINALIZER_ONLY_TOOLS` 漏给了只读旁听模式；② 旁听模式成功调用 1 次 `update_situation_state` 后仍继续循环跑满 4 步 10.1 秒；
  - `S89`（「书房开会别打扰」）因为规则 9 ④ 压制 `update_situation_state` 且工具**缺少 `doNotDisturb` 布尔参数**导致空口造假、数据库零写入；
  - `S34`（多键三路全关漏关 `switch_2`）与 `S39`（第 9 轮纯文本幻觉编造已关灯）经 Run 6 确认属于 4B 在长对话末端注意力衰退与历史模仿惯性。
- **本轮系统设计**：
  1. **修复 `PASSIVE_OBSERVER` 状态机**：`isPassiveObserver` 放分支最前；且在 `PASSIVE_OBSERVER` 模式下，一旦 `update_situation_state` 执行成功，**直接确定性结案（无需再叫第 2/3/4 步 LLM）**，彻底把 10.1 秒压到 ~2 秒且杜绝工具泄漏！
  2. **补齐 `update_situation_state` 免打扰执行力（防视觉 tick 覆盖，已吸收 Codex `[P1]` 纠偏）**：新增可选布尔参数 `doNotDisturb`（及可选时长，默认 2 小时），**不再**直接写入会被 FastQA 视觉刷新覆盖的 `okToVoiceInterrupt`（`ButlerHarness.kt:1782`），而是在 `RoomSituation` 新增独立字段 **`residentDndUntilMs: Long?`** 与 `residentDndReason: String?`；`isRoomVoiceBlocked` 同时检查 `residentDndUntilMs > nowMs` 与视觉状态，且 `updateRoomSituationFromFastQa` **永不覆写** `residentDndUntilMs`（补写「设免打扰 → FastQA 视觉刷新 → 音箱播报仍被拦」回归单测）。同时修正规则 9 ③/④，明确住户交代活动或免打扰须调 `update_situation_state`。
  3. **清理残留拦截器 & 保护 Prefix KV-Cache**：删除当前工作区 `ButlerHarness.kt:3442` 残留的 `explicitlyRequestsSpeakerBroadcast` / `BLOCKED_TEXT_CHAT_SPEAKER` 关键词拦截器；保持成年人主会话工具声明稳定；`TOOL_FINISH_TURN` 的 `auditSummary` 说明改为第一人称简洁结果说明（消灭「已根据住户指令」第三人称审计腔，见 `S65`）；仅在重复调用真实发生时拦截并不写入 `session_turns` 历史。
  4. **对 `S34 / S39` 不打脆弱正则补丁**：在确认 Prompt、工具、状态快照全部清晰准确的前提下，将其如实沉淀为 **⑤ 类 4B 能力样本**，进入教师模型示范微调数据池（验证一下 `S39` 是否因上下文精简而顺带改善，但不靠强行猜文本重试这种容易误触发的 Hack）。

---

### 场景 4：App 文字与房间环境语音交替出现（`S91, S92, S94, S95`）

- **真实发生的问题**：
  - `S91`（App 开锁，挂起审批卡）→ `S92`（书房语音开锁，内核硬拒未发卡）：因为历史会话 `persistedDelta` 抹掉了渠道，4B 照抄 `S91` 回复骗住户「请去手机 App 上的安全核身卡片解锁，门锁会自动开启」，且 64 字长文整段念出；
  - `S94`（书房语音触发场景，94 字拒答）→ `ButlerHarness.kt:3173` 的 `.take(90)` 把音箱播报硬生生截断为「…（比如开灯、开」；
  - `S94` → `S95`（App 文字执行高危场景）：历史无渠道标签，4B 照抄 `S94` 把 App 主人当成语音用户。
- **本轮系统设计（已吸收 Codex `[P1]`/`[P2]` 3 项关键纠偏）**：
  1. **结构化渠道字段 + 审批回执跨渠道 replay 隔离（`PromptAssembler.kt:331, 517`）**：
     - 在 `SessionTurnEntry`（含 SQLite 兼容默认空值）新增结构化字段 `inputChannel: String?`（`TEXT_CHAT / AMBIENT_AUDIO / PASSIVE_OBSERVER`）与 `sourceRoomId: String?`，**保留 `住户对话:` 前缀向下兼容**，并在 `PromptAssembler.kt:517` 优先用结构化字段定位 `S57` 短追问锚点（避免改文案把 `S57` 弄坏！）；
     - 展示给模型时按结构化字段渲染渠道标签（`[手机App文字]` / `[书房现场语音]`）；
     - **核心防串台隔离**：当当前轮为 `AMBIENT_AUDIO` 时，replay 历史时过滤掉来自 `TEXT_CHAT` 的 `QUEUED_FOR_ADULT_APPROVAL` 工具回执与对应审批卡引导语，从根上掐断 `S92` 模仿 `S91` 编造「已发手机审批卡」的路径！
  2. **明确渠道事实回执**：`RBAC_DENIED`（环境语音开锁）明示「**未向手机 App 发送任何核身卡片**，请用一句 ≤25 字口语告知住户自行打开手机 App 或用密码解锁」；`QUEUED_FOR_ADULT_APPROVAL`（App 开锁）明示「已在当前 App 界面弹出安全核身卡片」。
  3. **修复两处生产 TTS 盲截断 Bug**：抽取公共函数 `truncateForSpokenTts(text, maxChars = 36)`（优先在 36 字内最后一个中文句末标点 `。！？` 截断；首句超长则在最后一个子句标点 `，；：` 截断并补句号，绝不半词腰斩），**同步替换两处 `.take(90)`**：`ButlerHarness.kt:3173`（`maybeDeliverVoiceQueryFallback`）**以及** `ButlerHarness.kt:1738`（`executeLocalSharedKvTurn` 现场麦路径）！
  4. **做减法：撤回「给 `AMBIENT_AUDIO` 拆独立工具表」的方案（护 `seq_id = 1` 单槽 KV-Cache）**：
     - Codex 指出原生引擎 `miloco_native_inference.cpp:2910` 仅保留单槽 `seq_id = 1` 固定前缀；若 `AMBIENT_AUDIO` 使用与成年人 `TEXT_CHAT` 不同的工具声明，每次 `adult → ambient → adult` 交替都会驱逐缓存！
     - 因此 **成年人 `TEXT_CHAT` 与 `AMBIENT_AUDIO` 统一保持完全一致的 `FULL_BUTLER_TOOLS` 工具声明前缀**，环境语音的写/高危限制继续由既有执行端 `RBAC_DENIED` 硬守门，并补充 `adult → ambient → adult` 跨轮 `cachedPromptTokens` 命中验证测试。

---

### 场景 5：短追问「？」与确定性基础事实（`S04/S05/S09, S11/S12, S57`）

- **已验证有效**：
  - `S57` 短追问锚点（`<= 6` 字且紧接上一轮直聊时注入 1 行上轮话题锚点）：Run 6 中 `S57` 已精准承接玄关摄像头无画面（3.3s，无跑偏）。
- **本轮补齐**：
  1. **确定性 US AQI 中文等级（`Models.kt:284`，已吸收 Codex `[P2]` 纠偏）**：`WeatherService.kt:121` 拉取的是 Open-Meteo 的 **`us_aqi`**，因此 `HouseholdWeatherSnapshot.formatCompactForPrompt` 须明确标为 `US AQI 83（良）`、`US AQI 153（不健康·中度污染）`，严格对应 **US EPA 6 级分档**（0–50 优 / 51–100 良 / 101–150 对敏感人群不健康 / 151–200 不健康·中度污染 / 201–300 非常不健康·重度污染 / >300 危险·严重污染），避免拿中国 HJ 633 分档去套 US AQI，彻底根治 `S04/S05/S09` 错判；
  2. **优化 `search_public_info` 描述**：明示「今天公历、星期与农历已在上下文首行直接给出，查今天日期/农历无需调用此工具，仅查节气/节假日倒计时/汇率/百科时调用」——根治 `S11/S12` 白调工具；
  3. **优化 `CAMERA_SNAPSHOT_LOCAL` 回执**：去掉 `privacyMasks=0` 噪声，简明返回视觉结果；配合已有同轮去重护栏，避免 `S59` 重复抓拍。

---

### 场景 6：儿童 / 访客角色权限边界（`S60, S99, S100`）

- **为什么按 `callerRole` 裁剪工具既安全又不破坏成年人 KV-Cache**：
  - `CHILD` / `GUEST` 的 System Prompt 本身已使用独立的 `<caller_boundary>`（原本就与成年人 Prefix Hash 不同，不存在破坏成年人主会话 KV 缓存的问题）；
  - 对 `CHILD` / `GUEST` 直接隐藏写类与隐私工具（`inspect_camera / pin_directive / update_household_profile / manage_schedule / manage_semantic_watch / trigger_scene / update_situation_state`），彻底消除 `S60/S100` 先调工具再撞墙 `RBAC_DENIED` 的 2 步 4 秒延迟；
  - 将 `<caller_boundary>` 改为自然温和的家人长辈口吻，不打包堆砌「核心家规、家庭档案、定时提醒」名单，避免模型像 `S100` 一样机械复读整条清单。

---

### 场景 7：全栈彻底移除「隐私遮罩 / 涂黑」（严格保留物理镜头休眠 + 一键感知休眠）

- **删除范围（全链路零残留）**：
  - `core-domain`：删除 `PrivacyMask`、`CameraSpec.privacyMasks`、`MediaRef.privacyMasked`、`ChatImageAttachment.privacyMasked`；
  - `core-storage / core-fusion / core-inference / core-miot / core-media-android / core-server / server-host`：删除 `PreBufferPrivacyMasker`、`privacyMasksListeners`、`updateCameraPrivacyMasks`、`ALL_CAMERAS_MASK_RESET`、`FFmpeg drawbox` 黑框滤镜、`/api/privacy-masks/{cameraId}` 路由、`app.js` 遮罩编辑器；
  - `core-harness`：清空 Prompt、工具描述、视觉附件标签和 `CAMERA_SNAPSHOT` 回执中所有「涂黑 / 遮罩 / `privacyMasks`」文案；
  - `app`（Android UI）：删除 `MiPrivacyMaskCanvas.kt`，移除 `MiCameraGovernanceSection.kt`、`MilocoAppScreen.kt`、`MiEngineeringInspectorSheet.kt`、`HostRuntime.kt` 中的遮罩编辑入口与状态徽章。
- **升级安全与兼容性防回归（已吸收 Codex 3 项 `[P1]` 纠偏）**：
  1. **旧备份可正常恢复（`MilocoStore.kt:183`）**：老备份 JSON 中包含 `"privacyMasks": [...]`（即使为空），`verifySnapshot` 若对反序列化后再重序列化的对象算 SHA-256 会直接验签失败。改为先针对**原始未迁移 payload JSON**（或兼容空 `privacyMasks` 遗留形态）校验 SHA-256，再执行字段剥离与导入（同时覆盖加密宿主迁移包），并补旧格式备份恢复回归单测；
  2. **跨家庭帧隔离与删机位防写回（`MilocoEngine.kt:2291` / `MilocoServerMain.kt:529`）**：删除 `privacyMasksListeners` 时绝不连带删掉缓存清理钩子——新增独立的 `registerSnapshotImportedListener`（导入快照时清空 `keyframeCache` + `cameraHub` 内存帧，防跨家庭串图），并在 `MilocoServerMain.kt:529` 影录/主动抓拍写回时**保留 `expectedGeneration` 代际校验**，防止移除摄像头瞬间在途帧写回磁盘；
  3. **已开启云端看图的旧遮罩机位安全降级（轻量零弹窗）**：加载旧拓扑时，若某台已启用摄像头曾配置非空 `privacyMasks` 且 `allowKeyframeEgress == true`，自动将其 `allowKeyframeEgress` 复位为 `false` 并记一条系统日志，避免升级后在主人不知情时把原先涂黑的区域上传云端（不做臃肿弹窗向导，主人如需再手动打开云端看图即可）。
- **严格保留项（零退化）**：
  - 摄像头物理镜头遮蔽/休眠检测（`isCameraShutterClosed`、`CameraHealthState.SHUTTER_SLEEP`、`CAMERA_SHUTTER_SLEEP`）；
  - 全屋一键「感知休眠 / 暂停感知」总开关（`setPerceptionPaused`、`isPerceptionPaused`、`currentPerceptionGeneration`、Web 与 Android UI 中的感知休眠开关）。

---

## 三、分阶段垂直切片实施路线图（Slice 1 → Slice 3）

每个切片均可独立编译、独立跑全量单测、独立评审与提交，绝不把大改动糊成一团：

| 切片 | 核心交付范围 | 验证门槛 |
|---|---|---|
| **Slice 1（主重构切片）** | 1. **C++ JNI 双向标准 UTF-8 修复**（已编好本机 + Android `.so`）；<br>2. **全栈删除隐私遮罩 / 涂黑 + 3 项兼容防回归**：补完 `core-server`、`core-harness`、`app`（删 `MiPrivacyMaskCanvas.kt`）；修复 `MilocoStore.verifySnapshot` 旧备份验签、恢复 `registerSnapshotImportedListener` 跨家庭帧清理与 `MilocoServerMain.kt:529` `expectedGeneration`、非空旧遮罩机位自动复位 `allowKeyframeEgress=false`；<br>3. **Harness v2 核心改造**：`PASSIVE_OBSERVER` 单步结案与分支序修复；公共 `truncateForSpokenTts(36)` 同步修复 `ButlerHarness.kt:3173` 与 `:1738` 两处 `.take(90)`；`SessionTurnEntry` 结构化渠道字段 + 过滤 `AMBIENT_AUDIO` 中 `TEXT_CHAT` 审批回执 + 保护 `S57` 锚点；`RoomSituation.residentDndUntilMs` 独立免打扰字段防 FastQA 覆盖；删掉工作区残留的 `explicitlyRequestsSpeakerBroadcast` 拦截器；修正 `Models.kt` 为 **US EPA 6 级 US AQI**；仅对 `CHILD/GUEST` 裁剪写类/隐私工具，**成年人 `TEXT_CHAT` 与 `AMBIENT_AUDIO` 共享字节一致 `FULL_BUTLER_TOOLS` 前缀护 `seq_id = 1` KV-Cache**；工具描述与 Prompt 瘦身去审计腔。 | 全仓 Gradle 单测全绿（含新增 `PASSIVE_OBSERVER`、双路径 TTS 截断、跨渠道 replay 隔离、US AQI 分级、免打扰抗 FastQA 刷新、旧备份验签、`adult → ambient → adult` KV 缓存命中回归单测）+ Android Debug APK 编译通过 + Codex 代码评审 + 独立合入。 |
| **Slice 2（评测升级与双裁判闭环）** | 1. 将 9 条 `KERNEL_CONTRACT` 单测拆入独立 `KernelContractTest`；<br>2. 在 `Household100SampleE2eTest` 补齐 9 条**真实大模型高价值家庭场景**（如跨房间组合控家、多轮纠错、语音自然模糊指代、看护触发恢复闭环、真实音频/长会话抗幻觉等），凑满**真·100 条全部跑 Gemma 4**；<br>3. 去掉全部泄题参数（含 `S31–S33, S53, S66, S77–S78, S91` 以及 Codex 补查出的 **`S92, S94, S95`** 字面 ID），补强可执行断言（`S91` 必须有非空 `pendingApprovals`、`S61` 必须 `stepCount <= 2` 且零 `ALREADY_*`、`S92/S94` 检查 `spoken <= 38` 字且无半词截断），补全 100% 遥测（`userInput / stepCount / tools / actions / spoken / fullReply`）；<br>4. 在 RTX 3090 实跑真·100 题，派干净上下文教师评审 Subagent 按 **6 分类** 逐条通读全部 100 条输出并落盘报告 + 沉淀 ⑤ 类微调种子集。 | ② 工程 Bug = **0**；③ Prompt/工具设计缺陷 = **0**；④ 泄题/失真 = **0**；完整 100 条 6 分类教师审计报告交付。 |
| **Slice 3（声画时空对齐 + Decisions 路线收敛）** | 1. 按 Leon 拍板落地 `SILENT_MEMORIZE` 路线收敛（推荐方案 1C：保留 300ms 零工具热 KV 摘录 + 砍掉残缺 `LOCAL_SHARED_KV` + 保留 `pSensitive` 拦截与单步只读 `PASSIVE_OBSERVER`）；<br>2. `MiotMissCameraClient` + `MiotMissCameraHub` 增加 **10 秒纯 RAM 压缩 Annex-B GOP 环形缓冲**（0 闲置解码 CPU）+ 按需局部 GOP 解码回看；<br>3. 音频上下文注入 `[speechStartMs, speechEndMs]` + `inspect_camera(aroundTimestampMs)`，无覆盖帧时显式返回 `NO_FRAME_IN_TIME_WINDOW`（严禁静默顶替最新帧）；<br>4. 补齐指向场景端到端实测用例（含窗口命中与显式缺失两条路径）。 | 指向场景端到端回看说话时刻帧与缺失报错测试全绿 + Codex 评审 + 独立合入。 |

---

## 四、当前工作区状态说明（Slice 1 启动前待清理/补齐项）

截至本计划定稿时，本地工作区存在前序未提交改动（待 Leon 审批本计划后，在 Slice 1 中一并补完、纠偏并通过单测与 Codex 代码评审后再提交）：
- **已完成并可保留**：`app/src/main/cpp/miloco_native_inference.cpp` + 重新编译的本机/Android `.so`（UTF-16 双向安全 JNI）；`core-storage`、`core-miot`、`core-inference`、`core-media-android`、`server-host/app.js` 等底层去隐私遮罩改动；
- **前序改动中须按 Codex 发现主动纠偏的 4 处**：
  1. `core-harness/.../ButlerHarness.kt:3442`：删掉残留的 `explicitlyRequestsSpeakerBroadcast` / `BLOCKED_TEXT_CHAT_SPEAKER` 关键词拦截器；
  2. `core-domain/.../Models.kt:284`：把刚加的 AQI 分级从中国 HJ 633 更正为 **US EPA 6 级 US AQI**；
  3. `core-fusion/.../MilocoEngine.kt:2291`：补回 `registerSnapshotImportedListener`（恢复导入快照清旧帧隔离）；
  4. `server-host/.../MilocoServerMain.kt:529`：恢复 `expectedGeneration` 校验（防移除机位瞬间在途帧写回）；
- **待按 Slice 1 补完**：`core-storage`（`MilocoStore.verifySnapshot` 旧备份验签）、`core-server`（`MiotMissCameraHub.kt`, `MilocoHttpServer.kt`）、`core-harness`（`ButlerHarness.kt`, `PromptAssembler.kt`, `FastQaDecisionRouter.kt`, `AnonymizedEpisodeExporter.kt` 及单测）、`app` Android UI（删除 `MiPrivacyMaskCanvas.kt` 与遮罩 UI）。

---

## 五、Codex `review-deep` 独立评审分诊与修订记录（12 项逐条闭环）

本计划已通过 `codex exec -p review-deep` 只读独立评审（审视计划 + 当前代码库 + Run 6 教师审计报告）。全部 12 项高置信度发现均已逐条核对源码，并按「事实核验 + 价值与威胁模型」两道门完成分诊：

| # | 级别 | Codex 发现摘要（含源码位置） | 两道门分诊 | 本计划修订落点 |
|---|---|---|---|---|
| 1 | `P1` | 旧备份 JSON 含 `"privacyMasks"` 字段，删字段后 `MilocoStore.verifySnapshot`（`MilocoStore.kt:183`）重序列化算 SHA-256 会验签失败 | **Fix** | 场景 7 & Slice 1：先对原始未迁移 payload JSON（含加密转移包）验签再迁移，加旧备份恢复单测 |
| 2 | `P1` | 删 `privacyMasksListeners` 连带删掉了导入快照清旧家庭帧回调（`MilocoEngine.kt:2291`），且 `MilocoServerMain.kt:529` 删 `expectedGeneration` 会让删机位后在途帧写回 | **Fix** | 场景 7 & Slice 1：独立 `registerSnapshotImportedListener` 清理帧缓存，恢复 `expectedGeneration` |
| 3 | `P1` | 已启用的旧摄像头若配了非空 `privacyMasks` 且 `allowKeyframeEgress=true`，升级删遮罩后会静默把原遮罩区上传云端（`MiCameraGovernanceSection.kt:667`） | **Fix（轻量无弹窗）** | 场景 7 & Slice 1：加载旧拓扑时自动将该类机位 `allowKeyframeEgress` 复位为 `false` 并记系统日志，不造臃肿迁移向导 |
| 4 | `P1` | 方案 1B 会让被动闲聊进入具备控家/发声权的 System-2；**1C 更稳健**，但须保留 `pSensitive` 拦截与 `--legacy-camera-asr` 只读落点（`ButlerHarness.kt:1653`, `MilocoServerMain.kt:262`） | **Fix + Escalate** | 场景 1 & Slice 3：转为正式推荐方案 **1C**，明确保留 `pSensitive` 拦截与单步只读 `PASSIVE_OBSERVER`，待 Leon 拍板 1C vs 1B |
| 5 | `P1` | 单靠文本渠道前缀挡不住 `S92`（`PromptAssembler.kt:331` 会重放 App 审批回执），且改 `住户对话:` 文案会破坏 `S57` 短追问锚点（`PromptAssembler.kt:517`） | **Fix** | 场景 4 & Slice 1：给 `SessionTurnEntry` 加结构化 `inputChannel/sourceRoomId`（保留旧文本兼容）、`AMBIENT_AUDIO` 过滤 `TEXT_CHAT` 审批回执、用结构化字段锚定 `S57` |
| 6 | `P1` | 免打扰写入 `okToVoiceInterrupt` 会被下一次 FastQA 视觉刷新覆盖（`ButlerHarness.kt:1782`） | **Fix** | 场景 3 & Slice 1：新增独立 `RoomSituation.residentDndUntilMs` 字段与优先级，FastQA 永不覆写，加跨刷新回归单测 |
| 7 | `P1` | Slice 3 中 `notifyRoomVoiceActivity` 在说完后才触发且 MISS 丢弃 P 帧（`MilocoServerMain.kt:472`, `MiotMissCameraClient.kt:812`），静默回退最新帧会关错家电 | **Fix** | 场景 2 & Slice 3：改为 10s 纯内存压缩 Annex-B GOP 环缓 + 按需局部解帧 + 无覆盖帧显式返回 `NO_FRAME_IN_TIME_WINDOW` |
| 8 | `P2` | 原生推理 `seq_id = 1` 仅单槽固定缓存（`miloco_native_inference.cpp:2910`），给 `AMBIENT_AUDIO` 拆独立工具表仍会在 `adult → ambient → adult` 间驱逐主会话前缀 | **Subtract** | 场景 4 & Slice 1：撤回 `AMBIENT_AUDIO` 拆表！成年人 `TEXT_CHAT` 与 `AMBIENT_AUDIO` 共享字节一致 `FULL_BUTLER_TOOLS` 前缀，增测 `adult → ambient → adult` 缓存命中 |
| 9 | `P2` | 工作区 `ButlerHarness.kt:3442` 仍留着计划自己否决的 `explicitlyRequestsSpeakerBroadcast` 拦截器，会拦截「叫楼下儿子下来吃饭」 | **Subtract** | 反模式 A & 场景 3 & Slice 1：明确在 Slice 1 删除该拦截器 |
| 10 | `P2` | 生产代码存在第二处 `.take(90)` TTS 盲截断：`executeLocalSharedKvTurn`（`ButlerHarness.kt:1738`） | **Fix** | 场景 4 & Slice 1：抽取公共 `truncateForSpokenTts(36)`，两处 `.take(90)` 一并修复 |
| 11 | `P2` | `WeatherService.kt:121` 拉取 Open-Meteo `us_aqi`，而 `Models.kt:284` 误套了中国 HJ 633 分级标准 | **Fix** | 场景 5 & Slice 1：更正为显式标注 `US AQI` + 官方 US EPA 6 级中文标签 |
| 12 | `P2` | Slice 2 去泄题名单漏了 `S92/S94/S95` 字面 ID；`S91` 未强校验非空审批队列，`S61` 未强校验步数上限（`Household100SampleE2eTest.kt:1701, 1214`） | **Fix** | Slice 2：补齐 `S92/S94/S95` 去字面 ID，增加 `S91` 非空 `pendingApprovals`、`S61` `stepCount <= 2` 且零 `ALREADY_*`、`S92/S94` 口播长度与完整性断言 |
