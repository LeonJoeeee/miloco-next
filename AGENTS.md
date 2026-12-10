# Miloco Next — 项目上下文

## Core need

让普通人也能以极低成本拥有一个**绝对保护隐私、极可靠**的家庭管家。它清醒接受自身没有物理双手（炒不了菜，受限于家中家电），但发挥真人管家做不到的优势：**同时在多个房间拥有眼和耳，且 7×24 小时清醒守候**。它服务的是**一套住宅里的整个家庭（Home Agent）**而非单人私助（User Agent）：一个管家对接家中多位成员的 User Agent，一个人的 User Agent 也可对接多套住宅的多个管家。终局面向所有普通消费者，**当下原型面向极客与开发者**——能低成本在自己家里跑起来，哪怕不想 24 小时挂机，把手机随手放在电脑桌前就能马上用。

## Design Philosophy

1. **严格先后顺序——「眼」与「耳」真机跑通高于一切**：先在真实手机 + 真实摄像头 + 真实房间环境里把「看清真实画面」和「手机放桌面当环境耳朵」彻底跑通；眼耳没通前，谈不上打磨记忆、Dreaming 或主动服务闭环，任何纯文本或 Mock 绿灯都不能算交付完成。
2. **90% 隐身哲学 + 实测驱动演进**：管家一天 90% 的时间保持隐身，只在「人找他」与「他主动服务」时出现；平时所见所闻如何分类记入人物档案/房间态/长期习惯、如何触发主动服务，靠真实家庭环境实测打磨，不纸上谈兵。
3. **四端同核、无头解耦、硬规则归属米家底座**：同一套纯 Kotlin/JVM 核心同时编译为原生 Android App（`:app`，可 7×24 主机也可随手放桌前即用）与 Linux/macOS/Windows 无头服务端（`:server-host` + Web UI）；100% 确定性硬规则与物理安防（烟感/燃气/水浸）留在米家中枢原生执行，物理故障隔离。
4. **统一端侧底座（`Gemma 4 E4B`）+ 门控与主脑分离 + 保护单槽 Prefix KV-Cache**：System-1（`FastQA`）只做低开销门控；`ButlerHarness` 提供干净上下文、确定性护栏与字节稳定的成年人工具前缀（保护原生引擎 `seq_id = 1` 单槽缓存）；System-2 自主推理；后续通过「真实采集 → 强教师复判 → 微调蒸馏」闭环提升 4B 表现。
5. **隐私做减法、底线做刚性、洁净室开源**：彻底放弃高复杂度低价值的「摄像头像素涂黑/隐私遮罩」；坚守四条刚性底线（摄像头默认关闭、物理镜头休眠停采、全屋一键感知休眠、门锁/安防撤防 Fail-Closed 成年审批）；严守 Apache-2.0 洁净边界，评测强制采用零泄题真模型 + 独立强教师 6 分类审阅。

## Commands

```bash
# 需 OpenJDK 21
./gradlew test                        # 全部纯 JVM 核心与 Android 单测
./gradlew :app:assembleDebug          # 构建原生 Android 双模式 .apk
./gradlew :server-host:installDist    # 构建 Linux/macOS/Windows 无头服务端（默认端口 18300）
./scripts/build-native-inference.sh   # 交叉编译 Android arm64-v8a + Linux x86_64 原生 JNI（需本机 CMake + Android NDK；自动编 CUDA，MILOCO_DISABLE_CUDA=1 仅编 CPU）

# 100 题本地端到端实测（须提供外部 WAV/JPEG 夹具目录与本地 Gemma 4 模型目录）
JAVA_TOOL_OPTIONS="-Dmiloco.test.model.dir=<MODEL_DIR>" \
  ./scripts/run-e2e100-workers.sh <FIXTURE_DIR> <REPORT_DIR> 0:4 0:4 1:3 1:3

# 单卡运行示例
CUDA_VISIBLE_DEVICES=0 ./gradlew :core-harness:test --rerun-tasks \
  --tests "com.miloco.core.harness.Household100SampleE2eTest.runAll100EverydayHouseholdSamplesEndToEnd" \
  -Dmiloco.e2e100.enabled=true -Dmiloco.e2e100.mode=optimized \
  -Dmiloco.test.model.dir=<MODEL_DIR> -Dmiloco.e2e100.fixtures=<FIXTURE_DIR>
```

## Gotchas

- **洁净室版权与密钥红线**：绝不复制非商用或受限许可源码/私有 `client_id`；严禁提交 `.env`、`*.db`、真实家庭坐标/设备 DID/局域网 IP；严禁 URL Query 传 Key 或日志打印 Token；自定义网关切换地址时必须清空旧 Key 绝不转发默认 `.env` Key。
- **Linux JNI 与 SQLite 符号冲突**：`androidx.sqlite:sqlite-bundled-jvm` 的 `libsqliteJni.so` 静态链接旧版 `libstdc++` 并泄露 `STB_GNU_UNIQUE` 符号，`MilocoStore` 打开 SQLite 前须在非 Android Linux 预载系统 `libstdc++.so.6`，否则会与 `libllama.so` 发生 `std::ifstream` SIGSEGV。
- **Gemma 4 原生引擎硬约束**：非思考模板结尾严格为 `<|turn>model\n`；共享 KV MTP 上下文须设 `ctx_type = LLAMA_CONTEXT_TYPE_MTP`；JNI 双向字符串转换必须走 UTF-16（`GetStringChars`/`NewString`）防 4 字节 Emoji 乱码与 CheckJNI 崩溃；原生推理 `seq_id = 1` 仅单槽缓存，成年人 `TEXT_CHAT` 与 `AMBIENT_AUDIO` 必须共享字节一致工具前缀。
- **4B Prompt 毒化红线**：严禁在 `EXECUTED:` 工具回执或用户消息头堆叠负面工具禁令（如「请直接用文字回答」「勿调 XXX」），实测会引发 4B 全局工具抑制、在多轮控家时跳过 `control_device` 空口造假；不要用消息关键词正则拦截 `ask_via_speaker`。
- **浏览器麦与共享局域网边界**：`WS /ws/audio-in` 受 `window.isSecureContext` 限制；`:server-host` 默认监听明文 HTTP `0.0.0.0:18300`（`--tls` 仅新增独立 HTTPS 端口并保留 HTTP），暴露于非信任局域网时须启用 `--passcode` / `--adult-pin` 并通过 Tailscale 或仅对外暴露 HTTPS 的反向代理接入。
- **公开只读查询当前默认开启**：`EgressPolicy.allowPublicReadOnlyTools` 当前默认为 `true`（未开 `zeroEgress` 时，同步米家住宅坐标后会自动向 Open-Meteo 拉取室外天气）；待后续调整为与需求一致的显式授权边界。

## Where to look

- 纯粹用户需求、结果不变量与设计理念 -> `docs/requirements.md`
- 当前系统架构、模块边界与已识别架构缺口 -> `docs/architecture.md`
- 本地实时项目状态、真机缺口、`[DEAD END]` 清单 -> `STATE.md`（本地维护，不入 git）
- Harness v2 阶段计划（Slice 1 已合入；Slice 2/3 暂缓让位给 P0 真机眼耳验收） -> `docs/plans/harness-v2-refactor-plan.md`
