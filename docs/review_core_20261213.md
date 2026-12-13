Status: IN_PROGRESS

# K-MVI `core` 模块审查报告

- 审查范围：`core/` 模块（`core/src/main` 全部 20 个 Kotlin 源码文件及其 KDoc/行内注释、`core/src/test`、`core/src/androidTest`、`core/build.gradle.kts`、`core/consumer-rules.pro`），以及与 core 行为直接绑定的仓库文档（`README.md`、`README.zh-CN.md`、`AGENTS.md` 中描述 core 的部分）
- 输出形式：Markdown 文件 `docs/review_core_20261213.md`
- 生成日期：2026-12-13

## 摘要

- 审查方法：只读审查。通读 core 全部主源码与测试源码，按“实现 ↔ KDoc/行内注释 ↔ README/AGENTS 描述”三方交叉核对；对取消与并发路径做最小必要的跨文件追踪（`ReactiveContractImpl` → `IntentTransformers` → `InternalExtensions`）。
- 已运行检查：只读的路径与行数统计、`git log` / `git status`、基于正则的未使用 import 扫描。未修改任何项目文件。
- 未运行检查及原因：未执行 `./gradlew :core:test`、`lint`、`assemble`。本次为只读审查，构建与测试属于有状态且较慢的操作；结论均基于源码与测试代码阅读，其中 1 条（HYBRID 取消传播）标注了需要用测试确认的环节。
- 范围限制：未审查 `app/` 示例模块的代码与 UI；未展开 kotlinx-coroutines / AndroidX 框架内部实现（按只读审查约定视为不透明）；未联网核对 Maven Central 上已发布的版本号。
- 总体结论：core 的实现质量与注释质量整体较高——管线失败语义、group 生命周期、诊断日志都有针对性的 KDoc 与测试，未发现高危缺陷。问题集中在三处：(1) HYBRID（默认策略）下 handler 取消的语义与文档及其他策略不一致，且缺少测试；(2) 公共 API（`MviCollects`、`ViewModel.contract(...)` 工厂、`unregister`）缺少测试覆盖；(3) 中英 README 与实现/KDoc 存在若干实质差异（监控阈值说明、双标记 intent 行为、`groupCountWarningThreshold`、默认 Logger 在 JVM 单测中的陷阱、安装版本号）。
- 审查建议：优先处理 Bug 1 与 Test 2（先用测试钉住 HYBRID 取消语义，再决定修代码还是修文档），其次补齐 Doc 1 / Doc 2 / Doc 3 的文档差异，最后按需处理测试隔离与命名/风格类低优先级项。
- 严重性计数：🔴 0 / 🟠 0 / 🟡 8 / 🔵 17 / ⚪ 2

## 复审说明

- 复审基准：`2930bf9`（工作区干净）。逐条对照当前源码、测试与 README 复核；为确认原报告标注的“待确认环节”，补跑了一条临时 HYBRID 取消用例（运行后已删除，未留下项目改动）。
- 已运行：`./gradlew :core:testDebugUnitTest`，181 个测试 / 15 个测试类全部通过；上述临时用例结果见 Bug 1 与 Test 2。
- 计数修正：`core/src/main` 实际为 18 个 `.kt`（非 20）；`core/src/test` 实际为 15 个测试类（14 个测试文件，另有 `TestLogger` 规则类；非 16）。不影响 findings 结论。
- 标记约定：每条末尾的“复审”给出 **成立 / 部分成立 / 不成立**；原编号与严重性保留，级别调整仅作建议并在文末汇总。
- 附带发现：`AGENTS.md` 的 `./gradlew :core:test --tests "..."` 在当前 AGP 9 下会报 `Unknown command-line option '--tests'`（`:core:test` 是聚合任务，不是 `Test` 任务）；实际可用的是 `./gradlew :core:testDebugUnitTest --tests "..."`。建议同步 AGENTS.md。

## Findings

### Bug

- 🟡 Bug 1. [Medium] `core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt:38-45, 259-283`（关联 `IntentTransformers.kt:59-62`、`IntentHandlers.kt:23-24`、`KMvi.kt:10-11`）
  - 问题：HYBRID 策略下，handler Flow 以“纯取消异常链”结束时（例如 handler 内 `withTimeout` 超时），`isRecoverableCloseCause()` 把它判定为可恢复的 group 结束：`openGroup` 的 `onCompletion` 用该 cause 关闭 group channel、移除注册，只写 DEBUG 日志；`handleWithRetry` 的 `retryWhen` 对 `CancellationException` 不重试；整条路径不调用 `FatalErrorHandler`。而 CONCURRENT / SEQUENTIAL 下同样的异常会进入 `CoreReactiveContract` 的 `catch` 并触发 fatal（`ReactiveContractImplTest.kt:260` 的用例钉住了这一行为）。
  - 影响：同一份 handler 代码在默认策略下可能静默丢弃该 Intent、group 被重新打开，且在默认 WARN 阈值下没有任何日志；在 CONCURRENT / SEQUENTIAL 下 contract 则直接终止。`IntentHandler.handle` KDoc（“Escaping cancellation is fatal while the contract scope is active”）、`RetryPolicy` KDoc、`README.md:1220-1223` 与 `AGENTS.md` 的“逃逸取消即 fatal”描述都没有覆盖这一差异。
  - 建议：二选一并保持文档一致：(a) 若坚持“逃逸取消即 fatal”，在 `openGroup` 的 `onCompletion` 中区分“路由/父 scope 取消”与“group 内部 handler 取消”，后者在 scope 活跃时把 cause 传播到 fatal 路径；(b) 若确认 HYBRID 下取消应视为可恢复，则在 `Mvi.Intent` / `IntentHandler` / `RetryPolicy` 的 KDoc 与两个 README 中明确写出“仅 CONCURRENT / SEQUENTIAL 视为 fatal，HYBRID 按 group 可恢复处理”，并把该 Intent 的丢弃提升为 WARN 级别日志。
  - 依据：`InternalExtensions.kt:38-45`（cause 链只含 `CancellationException` 时返回 true）；`InternalExtensions.kt:259-283`（可恢复 cause 仅 `logger.d`）；`IntentTransformers.kt:59-62`（`cause !is CancellationException && ...`）；`InternalExtensions.kt:198-216` 的 `groupHandle` KDoc 写明“group consumer 被无 cause 取消时重新打开 group 并重试一次”。**待确认环节**：该取消是否还会经 `flattenMerge` 的子协程冒泡到 `CoreReactiveContract.catch`，取决于 `ChannelFlowMerge` 对子协程 `CancellationException` 的处理（结构化并发下子协程取消通常不影响父协程）；本次未运行测试验证，建议先补一条 HYBRID 取消用例确认实际行为，再决定修代码还是修文档。
  - 复审：**成立（已实测确认）**。临时 HYBRID 用例（handler 内 `withTimeout(1) { awaitCancellation() }`，`retryPolicy = true`）的运行结果：`FatalErrorHandler` 未触发；contract scope 仍活跃，后续 `dispatch` 返回 `Submitted`；同 tag 的下一个 intent 重新打开 group（handler 调用次数 2）；该 intent 未重试；日志仅有 DEBUG 的 `Group flow aborted and was removed ... TimeoutCancellationException`。取消也不会经 `flattenMerge` 冒泡到 `CoreReactiveContract.catch`，原报告的最后一项“待确认环节”已有答案：**不冒泡**。
  - 补充判断：`isRecoverableCloseCause()` 的 KDoc 已明确把“child timeouts”列为可恢复，因此当前行为更像有意设计，而非漏判；建议优先按原建议 (b) 修公共 KDoc/README，而不是直接改成 fatal。另需注意：group 关闭会丢弃该 group 中已缓冲但未消费的 intent，影响面不止单个 intent；是否把日志提升到 WARN 应权衡（预期超时会变吵）。Medium 维持合理。
  - 复审2：**成立（与复审一致，我原文的“待确认环节”已由复审实测解答）**。复审补跑的临时 HYBRID 用例确认：取消不冒泡（`flattenMerge` 子协程取消不影响父协程）、`FatalErrorHandler` 不触发、contract 仍可用、该 Intent 不重试、同 tag 下一个 Intent 重新打开 group、日志仅 DEBUG。因此影响收敛为单一情形：**HYBRID 下 handler 取消 = 静默丢弃 + 无 fatal + 默认 WARN 阈值下无日志**，与 CONCURRENT / SEQUENTIAL 的 fatal 语义确实不一致。补充两点复审未展开的后果：(1) 旧 group 被移除、新 group 立刻创建，同 tag 的顺序保证出现一次“空洞”（中间缺一条），排障只能靠 DEBUG 日志；(2) `PartialChange` 若已部分应用则不会回滚，丢弃发生在“部分生效”之后。**修复方向与复审的“补充判断”对齐**：`isRecoverableCloseCause()` 的 KDoc 已把 “child timeouts” 明确列为可恢复，说明当前行为更像有意设计而非漏判，因此默认应选原建议 (b)——修公共 KDoc / README（写明 HYBRID 下取消按 group 可恢复处理、group 会重新打开、已缓冲未消费的 intent 也会被丢弃），仅在团队要求“各策略语义统一为 fatal”时才选 (a)。是否把丢弃日志提升到 WARN 需权衡：预期超时会变吵，可考虑只在“cause 链含非取消异常”或“该 group 有已缓冲 intent 被丢弃”时才升级。

### Design

- 🟡 Design 1. [Medium] `core/src/main/java/cc/colorcat/mvi/MviViewModels.kt:23-52, 55-86`
  - 问题：两个公共 `ViewModel.contract(...)` 工厂返回 `ReactiveContractLazy`，其实现是 `lazy(LazyThreadSafetyMode.NONE, create)`（第 86 行）。“非线程安全”这一约束只写在 `internal` 类 `ReactiveContractLazy` 的 KDoc 上（第 82-83 行），公共工厂的 KDoc 只说 “created on first access”。
  - 影响：`dispatch()` 是非阻塞的、可在任意线程调用（README 与 `DispatchResult` 文档都鼓励从 UI 回调直接 dispatch）。若后台线程与主线程同时首次访问 `by contract(...)`，可能创建两个 contract 实例：其中一个被丢弃，但它已启动完整管线（eager `stateIn` + `shareIn`），造成重复处理与状态分裂，且被丢弃实例的 intent 永远不会被消费。
  - 建议：改为 `LazyThreadSafetyMode.SYNCHRONIZED`（或 `PUBLICATION`），成本极低且不改变单线程语义；或在两个公共工厂的 KDoc 与 README Quick Start 中明确“`contract` 必须在主线程首次访问”。
  - 依据：`MviViewModels.kt:84-86` 使用 `LazyThreadSafetyMode.NONE`；公共 KDoc（`MviViewModels.kt:12-22`、`42-54`）未提线程约束；`ReactiveContractImpl.kt` 的 `dispatch` 只用 `trySend`，未做线程约束。
  - 复审：**部分成立**。`LazyThreadSafetyMode.NONE` 与公共 KDoc 缺线程约束属实，并发首次访问可能创建两个 contract 并启动两套管线。两点修正：(1) `PUBLICATION` 同样允许初始化器被多次调用，不能避免重复创建，只有 `SYNCHRONIZED` 能保证单实例；(2) 实际风险取决于是否真有多线程首次访问 `by contract(...)`，Android 中通常在主线程，建议从 Medium 降为 Low。优先采用 `SYNCHRONIZED`，或在两个公共工厂 KDoc 明确“仅单线程访问”。
  - 复审2：**部分成立（接受复审的降级建议，并更正我原文的一处错误）**。复审指出 `PUBLICATION` 同样允许多次初始化、只有 `SYNCHRONIZED` 能保证单实例——我原文写的“`SYNCHRONIZED`（或 `PUBLICATION`）”是错误的，予以更正。严重性接受 Medium → Low：Android 中 `by contract(...)` 通常在主线程首次访问，并发首次访问属少数用法；但只要允许后台线程 dispatch，风险就存在，建议同时在两个公共工厂 KDoc 写明“仅单线程首次访问”。

- 🔵 Design 2. [Low] `core/src/main/java/cc/colorcat/mvi/MviCollects.kt:167-178`
  - 问题：`dispatchWithLifecycle` 的 `dispatch` 参数类型是 `(I) -> Unit`，`contract.dispatch(intent)` 返回的 `DispatchResult` 被直接丢弃。
  - 影响：入口队列满（`Full`）或 contract 已终止（`Unavailable`）时，UI 层拿不到信号，也无法据此重试或降级；这与 README 反复强调的“检查 `trySend(...)` 结果，避免静默丢弃”不一致。
  - 建议：把参数改为 `(I) -> DispatchResult`（或 `(I) -> Unit` + 可选 `onResult` 回调）；至少在 KDoc 中写明结果被丢弃。
  - 依据：`MviCollects.kt:170-178`；`DispatchResult.kt:19-22` 明确 `Full` 是“可稍后重试”的瞬态结果；`README.md:865-889` 要求检查 `trySend` 结果。
  - 复审：**部分成立**。`dispatchWithLifecycle` 丢弃 `DispatchResult` 属实，确会让 UI 层无法感知 `Full` / `Unavailable`。但原文引用的 `README.md:865-889` 讲的是 `callbackFlow` 内的 `ProducerScope.trySend`，不是 `ReactiveContract.dispatch`，因此“与 README 反复强调矛盾”的论据偏弱。建议保留 Low，改为增加一个带结果回调的重载或在 KDoc 写明结果被丢弃；直接把参数改成 `(I) -> DispatchResult` 会改变现有 lambda 的兼容性。
  - 复审2：**部分成立（接受复审的论据修正）**。复审指出我引用的 `README.md:865-889` 讲的是 `callbackFlow` 内的 `ProducerScope.trySend`，与 `ReactiveContract.dispatch` 无关，“与 README 反复强调矛盾”的论据偏弱——成立，予以修正。严重性维持 Low。修法采纳复审意见：不改现有 `(I) -> Unit` 签名（会破坏传 `Unit` 返回 lambda / 函数引用的调用点），改为新增带结果回调的重载，或在 KDoc 写明结果被丢弃。

- 🔵 Design 3. [Low] `core/src/main/java/cc/colorcat/mvi/HandleStrategies.kt:62-84`
  - 问题：`HybridStrategyConfig` 是普通类（只有手写 `toString()`），而同类配置 `ContractConfig`、`IntentQueueConfig`、`KMvi.Configuration` 都是 data class。
  - 影响：`HybridStrategyConfig` 没有 `equals`/`hashCode`，使 `KMvi.Configuration`（data class）的相等性在该字段上退化为 identity；日志与测试中比较配置需要逐字段比较。手写 `toString()` 说明作者意识到它会进日志，但值语义缺失与其他配置类不一致。
  - 建议：改为 `data class`（保留自定义 `toString()`）或显式实现 `equals`/`hashCode`；若刻意保持 identity 语义，在 KDoc 中说明。
  - 依据：`HandleStrategies.kt:62-84`（无 `data` 修饰、无 equals/hashCode）；`ContractConfig.kt:12`、`IntentQueueConfig.kt:19`、`KMvi.kt:66` 均为 data class，且 `Configuration.toString()` 包含 `hybridStrategyConfig`。
  - 复审：**成立**。`HybridStrategyConfig` 无 `data` 修饰、无 `equals/hashCode`，而 `ContractConfig`、`IntentQueueConfig`、`KMvi.Configuration` 都是 data class；`Configuration` 的相等性在该字段上确实退化为 identity。改为 data class 或补齐 `equals/hashCode` 即可，Low 合理。
  - 复审2：**成立（与复审一致）**。补充一处实现注意：改为 data class 时必须显式保留 `toString()` 覆写，否则 data class 生成的实现会覆盖现有手写版本（现有实现刻意省略 `retryPolicy`/`errorHandler`/`logger`）。维持 Low。

- 🔵 Design 4. [Low] `core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt:215-221, 301`
  - 问题：`groupHandle` 的生产签名里带有 `beforeSend: (GroupChannel<I>) -> Unit = {}` 测试钩子（KDoc 标注 “Internal test hook”），每次路由都会调用。
  - 影响：生产路径为测试保留了一个可注入旁路；虽然 `internal` 可见性限制了外部使用，但它把“解析 group 之后、发送之前”这一时序固化为可被测试改写的契约，增加后续重构约束。
  - 建议：若仍有必要，把钩子收敛为更小的接缝（例如仅在 `GroupChannel` 上暴露可注入的 `onBeforeSend`），或改用 `Channel` / `CompletableDeferred` 在测试中构造竞态。
  - 依据：`InternalExtensions.kt:215-221`（参数声明）、`InternalExtensions.kt:301`（调用点）；唯一使用方是 `InternalExtensionsTest.kt` 的 `groupHandle reopens group closed between lookup and send without duplicate delivery`。
  - 复审：**成立（价值有限）**。`beforeSend` 是 `internal` 的默认空钩子，唯一使用方是一条竞态回归测试；生产路径会多一次空 lambda 调用。原文建议的“更小接缝”仍会保留生产签名上的钩子，未必更优；可接受现状，但建议在 KDoc 说明它只服务于测试，或改用可注入的 `GroupChannel` 工厂。Low 维持。
  - 复审2：**成立（价值有限，与复审一致）**。接受复审意见：把钩子换成“更小接缝”仍会在生产签名上保留钩子，收益有限；建议仅在 KDoc 注明它只服务于测试，或改用可注入的 `GroupChannel` 工厂。维持 Low。

- ⚪ Design 5. [Info] `core/build.gradle.kts`
  - 问题：作为发布到 Maven Central / GitHub Packages 的库模块，未启用 Kotlin `explicitApi()`，公共 API 没有强制显式可见性与返回类型。
  - 影响：新增公共声明时容易漏掉 `public` / 返回类型，也更容易无意中把实现细节暴露为 API（本次未发现实际误暴露）。
  - 建议：评估在 `core` 启用 `kotlin { explicitApi() }`（或 `explicitApiWarning()`），配合已有 KDoc 形成 API 守门。
  - 依据：`core/build.gradle.kts` 无 `kotlin {}` / `explicitApi` 配置；`MviViewModels.kt:23`、`Contracts.kt:43` 等公共声明均未标注显式可见性。
  - 复审：**成立**。`core/build.gradle.kts` 确无 `kotlin {}` / `explicitApi`；对发布库而言有守门价值。补充：项目使用 AGP 9 内置 Kotlin，需先确认该 DSL 是否暴露 `explicitApi()`（否则要通过编译器参数/其他扩展启用）；一次性加 `public` 与返回类型的改动量不小，Info 合理。
  - 复审2：**成立（与复审一致，附可行性提醒）**。接受复审补充：项目使用 AGP 9 内置 Kotlin，需先确认 `explicitApi()` DSL 是否可用，否则要通过编译器参数启用；一次性补齐显式可见性/返回类型的改动量不小，建议单独提交。维持 Info。

### Test

- 🟡 Test 1. [Medium] `core/src/main/java/cc/colorcat/mvi/MviCollects.kt`（全部公共 API）
  - 问题：`collectState`、`collectEvent`、`StateCollector.collectProperty/collectWhole`、`EventCollector.collectTyped/collectAll`、顶层 `collectProperty`（`:80`）、`collectTyped`（`:160`）、`dispatchWithLifecycle`（`:170`）、`launchWithLifecycle`（`:183`）没有任何测试；`core/src/test` 的 16 个测试类中没有引用 `MviCollects` 的用例。
  - 影响：这层直接决定 UI 何时开始收集 state/event（`repeatOnLifecycle` + 默认 `STARTED`），也是 README 中“eventFlow 无 replay，必须等 collector 真正活跃后再 dispatch”这一关键约束的落点；一旦 `repeatOnLifecycle` 语义、SupervisorJob 父子关系或 `distinctUntilChanged` 去重行为出错，只会在真机上暴露。
  - 建议：至少为 `StateCollector` / `EventCollector` 的去重与类型过滤、`launchWithLifecycle` 的生命周期重启行为补 JVM 测试（`LifecycleRegistry` + `TestLifecycleOwner`，或 `testOptions.unitTests.isReturnDefaultValues = true`），并为 `dispatchWithLifecycle` 补一条“结果被丢弃”的行为测试。
  - 依据：`core/src/test` 下无 `MviCollects` 相关测试类；`AGENTS.md` 的测试覆盖表也未列出 `MviCollects`。
  - 复审：**成立**。`core/src/test` 与 `androidTest` 均无 `MviCollects` 引用（原文写 16 个测试类，实为 15 个；见文首计数修正）。补充：JVM 测试需要 `Dispatchers.setMain`；`TestLifecycleOwner` 还需引入 `androidx.lifecycle:lifecycle-runtime-testing`（当前 core 依赖中没有），`repeatOnLifecycle` 在纯 JVM 单测中的可行性也要先验证，因此实现成本高于原文描述。Medium 可维持。
  - 复审2：**成立（与复审一致，采纳其可行性提醒）**。我原文“16 个测试类”计数有误，复审已修正为 15（14 个测试文件 + `TestLogger`）；本条复核结论不变：`core/src/test` 与 `androidTest` 中相关 API 零命中。实现建议按复审修正：`TestLifecycleOwner` 需新增 `androidx.lifecycle:lifecycle-runtime-testing` 依赖，且 `repeatOnLifecycle` 在纯 JVM 单测中的可行性要先验证；若不引入依赖，先覆盖去重与类型过滤这类纯逻辑。维持 Medium。

- 🟡 Test 2. [Medium] `core/src/test/java/cc/colorcat/mvi/internal/ReactiveContractImplTest.kt:260`、`InternalExtensionsTest.kt`
  - 问题：HYBRID 策略下 handler Flow 以取消异常结束的行为没有测试。现有取消相关用例只有 SEQUENTIAL 的 `active handler cancellation invokes fatalErrorHandler and makes contract unavailable`（`ReactiveContractImplTest.kt:260`）与外层取消的 `groupHandle cancellation does not log failure`（`InternalExtensionsTest.kt`），都不覆盖“group 内部 handler 取消”。
  - 影响：Bug 1 描述的语义差异处于未定义状态；未来对 `isRecoverableCloseCause`、`flattenMerge` 版本、group 生命周期的任何调整都可能静默改变行为。
  - 建议：补一条 HYBRID 用例（handler 内 `withTimeout` 超时），断言当前实现的实际结果（contract 是否终止、该 Intent 是否被重试、是否调用 `FatalErrorHandler`、日志级别），并在修复 Bug 1 后作为回归测试保留。
  - 依据：`ReactiveContractImplTest.kt:260-297`（SEQUENTIAL 取消 → fatal）；`InternalExtensionsTest.kt` 的取消用例只覆盖外层 `cancelAndJoin`；无 HYBRID 取消用例。
  - 复审：**成立（已实测）**。上述临时 HYBRID 用例已经给出实际行为，可直接转成回归测试。建议断言：`FatalErrorHandler` 不触发、contract 仍可用、同 tag 的下一个 intent 能重新打开 group、`RetryPolicy` 未收到取消异常、关闭日志为 DEBUG。若按 Bug 1 建议 (b) 修文档，此用例即锁定期望语义。
  - 复审2：**成立（复审的临时用例可直接转回归测试）**。复审已给出实际行为断言（`FatalErrorHandler` 不触发、contract 仍可用、同 tag 下一个 Intent 重新打开 group、`RetryPolicy` 未收到取消异常、关闭日志为 DEBUG），与我的建议一致；补充一条断言：被丢弃 Intent 的 handler 只被调用一次（验证不重试）。维持 Medium。

- 🟡 Test 3. [Medium] `core/src/test/java/cc/colorcat/mvi/internal/ReactiveContractImplTest.kt:84-97`、`IntentTransformersTest.kt:69-77`、`IntentHandlersTest.kt:27-36`
  - 问题：`KMvi` 是进程级单例，测试类之间共享同一 JVM。`ReactiveContractImplTest` 的 `@After tearDown` 写的是 `KMvi.configure { this }`——把当前配置原样写回，等于没有重置；其 `@Before` 与 `IntentTransformersTest`、`IntentHandlersTest` 的 `@Before` 都用 `copy(...)` 只覆盖部分字段。`AGENTS.md` 明确要求修改 `KMvi` 配置的测试在 `@Before` 用 `KMvi.configure { KMvi.Configuration() }` 完整重置。
  - 影响：配置会跨测试、跨类泄漏。例如 `ReactiveContractImplTest.kt:443` 的 `per contract fatalErrorHandler overrides global fatalErrorHandler` 把全局 `errorHandler` 换成会 rethrow 的记录器，`:880`、`:919` 的用例改写全局 `contractConfig` / `logger`；后续用例与后续测试类（用 `copy` 继承）都会带着这些值。目前因为每个用例都显式传了 `errorHandler` 等参数而未失败，但这是顺序依赖的隐患，用例增删或执行顺序变化后可能变成偶发失败。
  - 建议：三个类统一改为 `@Before { KMvi.configure { KMvi.Configuration(logger = ...) } }`（完整重置），删除无效的 `@After tearDown`（或改为完整重置）；保留 `KMviTest.kt:26-30`、`InternalExtensionsTest.kt:86-89`、`ScratchReviewTest.kt` 已有的完整重置写法作为参照。
  - 依据：`ReactiveContractImplTest.kt:95-97`（`KMvi.configure { this }`）、`:85-93`、`IntentTransformersTest.kt:70-77`、`IntentHandlersTest.kt:28-36`（均为 `copy`）；`KMviTest.kt:26-30` 与 `InternalExtensionsTest.kt:86-89` 为完整重置的正例；`AGENTS.md` “Coding Conventions”。
  - 复审：**成立**。`@After tearDown { KMvi.configure { this } }` 只是把当前配置原样写回，不是重置；三个类的 `@Before` 也都只用 `copy(...)`。当前 181 个测试全部通过，但这是顺序依赖的潜在风险。补充：`ReactiveContractImplTest` 还有 scope/executor 的清理逻辑，修改时只替换配置重置那一行，勿误删其他 `@After`。
  - 复审2：**成立（与复审一致）**。采纳复审的补充：`ReactiveContractImplTest` 还有 `setUpScope`/`tearDownScope`，修改时只替换 `tearDown` 里的配置重置那一行，不要误删 scope/executor 清理。维持 Medium。

- 🔵 Test 4. [Low] `core/src/main/java/cc/colorcat/mvi/IntentHandlers.kt:43, 60, 119-128`
  - 问题：`IntentHandlerRegistry.unregister` 与 `IntentHandlerScope.unregister`（含 reified 重载）是公共 API，`core/src/test` 中没有任何用例（grep `unregister` 只命中 “unregistered intent” 类用例名）。
  - 影响：注册表的移除语义（按精确 class 移除、移除不存在的类型不抛异常、移除后回退到 `defaultHandler`）没有回归保护。
  - 建议：在 `IntentHandlersTest` 补 2-3 条用例，覆盖“移除后回退 default”“移除不存在的类型”“reified 与 `Class` 重载等价”。
  - 依据：`IntentHandlers.kt:43`、`:60`、`:119-128`；`core/src/test` 中无 `unregister(` 调用。
  - 复审：**成立**。grep 只命中 “unregistered intent” 用例名，没有 `unregister(` 调用。补充：`IntentHandlerDelegate.unregister` 只是 `handlers.remove`，`IntentHandlerScope.unregister` 是委托，测试价值主要在“移除后回退 default”与 reified/Class 重载等价，2-3 条即可。Low 合理。
  - 复审2：**成立（与复审一致）**。补充建议覆盖“移除不存在的类型不抛异常”这一边界。维持 Low。

- 🔵 Test 5. [Low] `core/src/main/java/cc/colorcat/mvi/MviViewModels.kt:23-86`
  - 问题：两个公共工厂 `ViewModel.contract(...)` 没有集成测试；`ReactiveContractLazyTest` 只用 mock contract 验证 `Lazy` 的缓存语义，`StrategyReactiveContract` 是被直接构造测试的。
  - 影响：工厂层的默认值接线（`KMvi.contractConfig` / `handleStrategy` / `retryPolicy` / `errorHandler` 的默认参数）、`setup` DSL 在 contract 创建后执行一次的时序没有回归保护；Design 1 描述的线程安全约束也无测试。
  - 建议：补一条 `ViewModel` + `Dispatchers.setMain` 的集成用例，覆盖“默认参数取自 `KMvi`”“`setup` 只执行一次”“首次访问前无法 dispatch”。
  - 依据：`MviViewModels.kt:23-52`、`:55-82`；`ReactiveContractLazyTest.kt` 全部用例使用 `createMockContract`。
  - 复审：**成立**。`ReactiveContractLazyTest` 全部使用 `createMockContract`；`StrategyReactiveContract` 是直接构造测试，公共工厂的默认参数接线与 `setup` 只执行一次的时序确无覆盖。该测试需要 `Dispatchers.setMain` 与 `viewModelScope`，属于集成测试；Low 合理。
  - 复审2：**成立（与复审一致）**。补充：该集成用例同时是 Design 1 线程安全约束的唯一验证手段，建议加一条“多线程并发首次访问只创建一个 contract”的断言（若采纳 `SYNCHRONIZED`）。维持 Low。

- 🔵 Test 6. [Low] `core/src/test/java/cc/colorcat/mvi/LoggerTest.kt:16-33, 81-92, 106-140`
  - 问题：`Logger(threshold)` 工厂（真正写 `android.util.Log` 的实现）没有被测试：`default logger is created with WARN threshold`、`logger with DEBUG threshold`、`logger with ERROR threshold` 三个用例只做 `assertNotNull`；`factory with threshold skips below threshold` 与 `factory with VERBOSE threshold passes all` 实际是重新实现了一遍阈值逻辑，没有触达工厂。另外 `message lambda is lazy - not evaluated if not needed`（`:81`）的注释（“lambda still evaluated because log always receives it”）与断言 `assertFalse(called)` 相互矛盾。
  - 影响：默认 Logger 的阈值过滤、ASSERT 分支（`Log.println` + stackTrace 拼接）与“长消息不拆分”的行为没有回归保护；矛盾注释会误导后续维护者。
  - 建议：把阈值过滤测试改为对真实工厂断言（需要 `testOptions.unitTests.isReturnDefaultValues = true`、Robolectric 或 `Log` 替身），或明确注释“工厂行为依赖 Android Log，仅在 instrumented test 覆盖”；同时修正或删除 `message lambda is lazy` 的矛盾注释。
  - 依据：`LoggerTest.kt:16-33`（仅 `assertNotNull`）、`:106-140`（自建 logger 模拟阈值）、`:81-92`（注释与断言矛盾）；`Logger.kt:38-53` 的工厂实现未被任何测试调用。
  - 复审：**成立**。三个 `assertNotNull` 与自建阈值模拟都没有触达 `Logger(threshold)`；`message lambda is lazy` 的注释与 `assertFalse(called)` 确实矛盾（no-op logger 不会调用 lambda）。补充：`isReturnDefaultValues = true` 只能避免 “not mocked” 异常，不能断言阈值过滤；要真正验证 `Log` 调用需要 Robolectric、自定义 `Log` 替身或 instrumented test。Low 合理。
  - 复审2：**成立，并对复审结论做一处精确化修正**。复审称“三个 `assertNotNull` 与自建阈值模拟都没有触达 `Logger(threshold)`”——需修正：`LoggerTest.kt:17`、`:23`、`:29` 确实**调用了工厂**（`Logger()`、`Logger(Logger.DEBUG)`、`Logger(Logger.ERROR)`），只是从未通过它调用 `log()`。准确表述应为“工厂构造被覆盖，但阈值过滤与 `android.util.Log` 分发（含 ASSERT 的 `Log.println` 分支）未覆盖”。其余（`:81-92` 注释与 `assertFalse(called)` 矛盾、断言阈值需 Robolectric / `Log` 替身）同意复审。维持 Low。

- 🔵 Test 7. [Low] `core/src/main/java/cc/colorcat/mvi/MviExtensions.kt:53-113`
  - 问题：`doOnClick`、`doOnLongClick`、`doOnCheckedChange`、`doOnAfterTextChanged` 四个 View 扩展无测试；`MviExtensionsTest.kt` 只覆盖 `asSingleFlow` 与 `debounceLeading`。
  - 影响：监听器注册/移除时机（`awaitClose` 置空）、`doOnAfterTextChanged` 的 `debounceMillis <= 0` 分支、回调 channel 满时 `trySend` 失败的行为没有回归保护。
  - 建议：用 Robolectric 或 instrumented test 覆盖“收集开始 → 点击 → 收到 intent → 取消收集 → 监听器被移除”，以及 `debounceMillis = 0` 分支。
  - 依据：`MviExtensions.kt:53-113`；`MviExtensionsTest.kt:15`（`MviExtensionsTest`）与 `:64`（`DebounceLeadingTest`）的用例范围。
  - 复审：**成立**。`MviExtensionsTest.kt` 只覆盖 `asSingleFlow` 与 `debounceLeading`，四个 View 扩展无测试。补充：这些扩展依赖 `View` / `TextWatcher`，JVM 单测需 Robolectric，instrumented test 更自然；`debounceMillis <= 0` 的纯 Flow 分支可复用现有 `DebounceLeadingTest` 风格，但监听器注册/移除仍需 Android 环境。Low 合理。
  - 复审2：**成立（与复审一致）**。补充：`doOnAfterTextChanged` 的 `debounceMillis <= 0` 分支是唯一可在纯 JVM 验证的逻辑（直接返回 `flow`，不经过 `debounce`），可优先覆盖。维持 Low。

- 🔵 Test 8. [Low] `core/src/test/java/cc/colorcat/mvi/internal/ContractConfigTest.kt`、`core/src/test/java/cc/colorcat/mvi/ExampleUnitTest.kt`、`core/src/androidTest/java/cc/colorcat/mvi/ExampleInstrumentedTest.kt`
  - 问题：`ContractConfigTest` 没有使用其他测试类都有的 `@Rule TestLogger`（`AGENTS.md` 约定“Shared `TestLogger` rule”）；`ExampleUnitTest`（`assertEquals(4, 2 + 2)`）与 `ExampleInstrumentedTest` 仍是 Android Studio 模板桩，留在发布库模块里。
  - 影响：模板桩会稀释测试报告（`[TEST START]` 计数、覆盖率统计），并让“core 有哪些测试”变得不清晰。
  - 建议：删除两个模板类（或替换为一条真正验证 Android 侧行为的 instrumented 用例），并给 `ContractConfigTest` 加上 `TestLogger` 规则。
  - 依据：`ContractConfigTest.kt` 无 `@Rule`；`ExampleUnitTest.kt:11-15`；`ExampleInstrumentedTest.kt:15-21`。
  - 复审：**成立**。`ContractConfigTest` 确无 `@Rule TestLogger`；`ExampleUnitTest` 是纯模板；`ExampleInstrumentedTest` 虽断言了 packageName，但仍是模板级覆盖。补充：当前 CI 不跑测试，删除模板类前确认没有外部脚本依赖类名即可。Low 合理。
  - 复审2：**成立（与复审一致）**。采纳复审提醒：删除模板类前确认没有外部脚本依赖类名（当前 CI 不跑测试）。维持 Low。

### Doc

- 🟡 Doc 1. [Medium] `README.md:1225-1281`、`README.zh-CN.md:1076-1131`
  - 问题：两个 README 的 “Testing” 示例在 `@Before` 里写 `KMvi.configure { KMvi.Configuration() }`，即使用默认的 `Logger()`（Android Log 后端，阈值 WARN）。文档没有提示 JVM 单测中 `android.util.Log` 是未 mock 的桩：任何 WARN / ERROR 日志（例如 `Ignoring unhandled intent`、`Intent queue full`、`Contract unavailable`）都会抛 `RuntimeException: Method w in android.util.Log not mocked`。
  - 影响：按文档抄测试模板的使用者会遇到与业务代码无关的失败，且失败点取决于是否触发日志，不易定位。core 自己的所有测试类都在 `@Before` 注入 no-op / 记录型 logger 规避这一点，但这一点没有写进文档。
  - 建议：在两个 README 的 Testing 章节补一句：使用 `KMvi.configure { KMvi.Configuration(logger = Logger { _, _, _, _ -> }) }`，或提示在模块 `build.gradle.kts` 中开启 `testOptions { unitTests.isReturnDefaultValues = true }`。
  - 依据：`README.md:1241`、`README.zh-CN.md:1091`；`Logger.kt:38-53` 默认工厂直接调用 `android.util.Log`；`core/build.gradle.kts` 未配置 `testOptions`；`ReactiveContractImplTest.kt:85-93` 等所有 core 测试均注入自定义 logger。
  - 复审：**成立**。两个 README 的 Testing 示例都用 `KMvi.Configuration()`（默认 WARN logger），core 也未配置 `testOptions.unitTests.isReturnDefaultValues`；JVM 单测触发 WARN/ERROR 时会走 `android.util.Log` 的 “not mocked” 异常。错误路径尤其危险：`Logger.e` 可能在 `FatalErrorHandler` 之前抛出，掩盖真实业务异常。补充：推荐文档直接给 no-op logger 的写法；`isReturnDefaultValues = true` 只是让 Log 静默，不是断言日志的好方案。Medium 合理。
  - 复审2：**成立（与复审一致，采纳其补充）**。复审补充的“`Logger.e` 可能在 `FatalErrorHandler` 之前抛出、掩盖真实业务异常”是本条最有价值的加重理由，采纳。文档修法建议直接给 no-op logger 写法（`KMvi.configure { KMvi.Configuration(logger = Logger { _, _, _, _ -> }) }`），`isReturnDefaultValues = true` 仅作为避免 “not mocked” 的兜底。维持 Medium。

- 🟡 Doc 2. [Medium] `README.zh-CN.md:940-967` 对比 `README.md:1018-1102`
  - 问题：中英 README 在两处出现实质内容差异。(a) `HybridStrategyConfig` 章节：英文版说明了“80% 积压告警、降到 50% 重新武装、满载并阻塞共享 router 时再次告警”“RENDEZVOUS / CONFLATED / UNLIMITED 不监控”“优先节流、检查 tag、缩短 handler，再考虑加大容量”；中文版只保留容量取值与 CONFLATED latest-wins 两条。(b) `RetryPolicy` 章节：英文版有 “What the policy can retry” 与 “Re-collection warning” 两个子节，以及 `flowOf(createChange(intent))` / `createChange(intent).asSingleFlow()` 立即求值示例；中文版压缩为要点列表 + 一段提示，缺少代码示例。
  - 影响：以中文文档为准的读者会漏掉 HYBRID 诊断日志的语义（无法理解运行期 WARN 日志的含义与处理顺序），以及“重试边界取决于 Flow 是否冷、参数是否立即求值”这一关键陷阱。
  - 建议：以英文版为准补齐中文版对应段落（或在中文版顶部注明“完整说明见英文版”），并把“改英文 README 必须同步中文 README”加入发布检查项。
  - 依据：`README.md:1087-1102`（含监控阈值与处理建议）对比 `README.zh-CN.md:961-967`（仅 2 条要点）；`README.md:1028-1086` 对比 `README.zh-CN.md:940-959`。
  - 复审：**成立**。中文 `HybridStrategyConfig` 只有 2 条，缺 80%/50% 重新武装、RENDEZVOUS/CONFLATED/UNLIMITED 不监控、处理顺序；中文 `RetryPolicy` 有边界列表和重放警告，但缺 `flowOf(...)` / `asSingleFlow()` 立即求值的反例，读者容易误以为“冷 Flow 就一定安全”。建议以英文版为准补齐，并把“中英同步”加入发布检查项。Medium 合理。
  - 复审2：**成立（与复审一致）**。补充复审提到的读者误判风险：中文版缺 `flowOf(...)` / `asSingleFlow()` 反例，容易让人以为“冷 Flow 就一定安全”，建议在中文版补成显式反例而非只加一句提示。维持 Medium。

- 🟡 Doc 3. [Medium] `core/src/main/java/cc/colorcat/mvi/Mvi.kt:10-16`、`HandleStrategies.kt:62-84`、`README.md:235-248`
  - 问题：两处公共行为在文档中缺失。(a) `Mvi.Intent` 同时实现 `Concurrent` 与 `Sequential` 的后果（每个 class 一次性 WARN + 回退到 `GroupTagSelector` 分组）只在 `IntentTransformers.kt:94-105` 的实现与 `AGENTS.md` 中说明；`Mvi.Intent` 的 KDoc 只写 “mutually exclusive”，两个 README 的 Intent 章节只列了三种情况（并发 / 顺序 / 无标记）。(b) `HybridStrategyConfig.groupCountWarningThreshold`（默认 256、达到后翻倍、`Int.MAX_VALUE` 关闭）是公共构造参数，两个 README 完全没有提及（grep 命中 0）。
  - 影响：使用者写出双标记 intent 时无法从文档预知行为；高基数 tag 导致 active group 增长时，也找不到 `groupCountWarningThreshold` 这一可调项与告警含义。
  - 建议：在 `Mvi.Intent` KDoc 补一句双标记回退 + WARN；在两个 README 的 Intent / HybridStrategyConfig 章节分别补上双标记行为与 `groupCountWarningThreshold` 说明。
  - 依据：`Mvi.kt:10-16`；`IntentTransformers.kt:94-105`；`HandleStrategies.kt:62-84`（含 `DEFAULT_GROUP_COUNT_WARNING_THRESHOLD`）；`grep -c groupCountWarningThreshold README.md README.zh-CN.md` 均为 0。
  - 复审：**成立**。`Mvi.Intent` KDoc 只说 “mutually exclusive”，未写双标记的 WARN + fallback；两个 README 的 Intent 章节确实只列了三种情况；`groupCountWarningThreshold` 在两个 README 中 grep 为 0。补充：双标记行为在 `IntentTransformers.assignGroupTag` 中实现，且 `conflictIntentTypes` 对每个 class 只告警一次，这两点也值得写进 KDoc。Medium 合理。
  - 复审2：**成立（与复审一致）**。采纳复审补充：KDoc 里还应写明 `conflictIntentTypes` 对每个 class 只告警一次，避免读者以为每次都会刷日志。维持 Medium。

- 🔵 Doc 4. [Low] `README.md:1129`、`README.zh-CN.md:993`
  - 问题：两个 README 把 `Logger` 的方法签名写作 `log(priority, tag, error, message)`，示例代码也用 `error`；实现中的参数名是 `cause`。
  - 影响：读者按文档写自定义 logger 时，具名参数会编译失败；`error` 与 `cause` 的混用也容易让人误以为存在错误码语义。
  - 建议：把文档与示例统一改为 `cause`（或在文档中说明 `error` 即实现中的 `cause`）。
  - 依据：`Logger.kt:14`（`fun log(priority: Int, tag: String, cause: Throwable?, message: () -> String)`）对比 `README.md:1129`、`README.zh-CN.md:993`。
  - 复审：**部分成立（影响被高估）**。实现参数名是 `cause`，文档写 `error`，确实不一致；但文档示例里的 `error` 是 lambda 的局部参数名，照抄可编译，只有使用具名实参 `log(error = ...)` 才会失败。建议统一为 `cause`，可降为 Info/Low，不必按“会编译失败”描述。
  - 复审2：**部分成立（接受复审的降级建议）**。复审指出文档示例中的 `error` 是 lambda 局部参数名、照抄可编译，只有具名实参 `log(error = ...)` 才会失败——我原文“会直接编译失败”表述过强，予以修正。严重性接受 Low → Info；仍建议统一为 `cause`，以免后续使用具名实参时踩坑。

- 🔵 Doc 5. [Low] `core/src/main/java/cc/colorcat/mvi/Contracts.kt:43`、`IntentHandlers.kt:34-44, 119-128`
  - 问题：公共 API `ReactiveContract.asContract()`、`IntentHandlerRegistry`（含 `register` / `unregister`）、`IntentHandlerScope.unregister()` 在两个 README 中都没有说明（grep `asContract` / `IntentHandlerRegistry` / `unregister` 命中 0）。
  - 影响：只读 contract 暴露给 UI 层的推荐方式、动态增删 handler 的能力在文档中不可见，只能从源码 / KDoc 发现。
  - 建议：在 README 的 “Key Components” 或 “Registering Intent Handlers” 中补一小节：`asContract()` 用于只读暴露，`unregister` 用于动态移除。
  - 依据：`Contracts.kt:43`；`IntentHandlers.kt:34-44`、`:119-128`；两个 README 均无相关关键词。
  - 复审：**成立**。`asContract()`、`IntentHandlerRegistry`、`unregister` 在两个 README 中均无说明。补充：`asContract()` 是 UI 层只读暴露的推荐方式，`unregister` 是动态注册表的另一半，值得各补一小节；Low 合理。
  - 复审2：**成立（与复审一致）**。补充：`asContract()` 已有测试覆盖（`MviTest` 的 `asContract wraps ReactiveContract`），说明 API 有意提供、仅缺文档。维持 Low。

- 🔵 Doc 6. [Low] `README.md:48`、`README.zh-CN.md:45`
  - 问题：安装示例写 `cc.colorcat.mvi:core:1.4.1`，而仓库 `gradle/libs.versions.toml` 的 `versionName = "1.5.1-SNAPSHOT"`（`versionCode = 16`）。
  - 影响：读者无法判断应使用哪个版本；发布 1.5.x 后示例会指向旧版本。
  - 建议：确认最新已发布版本后同步两个 README（或改为“最新版本见 Maven Central 徽章”）。
  - 依据：`README.md:48`、`README.zh-CN.md:45`；`gradle/libs.versions.toml`（`versionName = "1.5.1-SNAPSHOT"`）。本次未联网核对 Maven Central 的实际发布版本。
  - 复审：**基本成立（未联网确认）**。README 写 1.4.1，仓库 `versionName = 1.5.1-SNAPSHOT`；从 `git log` 看仓库曾把版本定稿为 1.4.2、1.4.4（非 SNAPSHOT），所以 1.4.1 很可能已过时，但不能据此断言 Maven Central 的最新版本。建议发布流程中用检查项同步 README，或改为“最新版本见 Maven Central 徽章”。Low 合理。
  - 复审2：**基本成立；撤回我先前的降级建议，并修正复审引用的证据**。我先前建议降级为 Info（理由是 1.4.1 可能正是最新 release）；核对 `gradle/libs.versions.toml` 历史后撤回：`versionName` 依次为 1.4.0 → 1.4.5 → 1.5.0 → `1.5.1-SNAPSHOT`（`versionCode` 10 → 16），版本线已推进到 1.5.x，README 的 1.4.1 很可能确实过时，因此**维持 Low**。同时修正复审的一处表述：复审称“仓库曾把版本定稿为 1.4.2、1.4.4（非 SNAPSHOT）”，但历史中 1.4.2 / 1.4.4 均为 `-SNAPSHOT`，仓库内非 SNAPSHOT 的只有 1.0.0 / 1.1.0，且仅存在 `1.0.0` 一个 tag；更准确的证据是“仓库已推进到 1.5.1-SNAPSHOT，README 仍写 1.4.1”。最终确认最新已发布版本仍需联网核对 Maven Central。

- 🔵 Doc 7. [Low] `core/src/main/java/cc/colorcat/mvi/MviViewModels.kt:8-10`
  - 问题：文件顶部有一段悬空 KDoc（“`ViewModel.contract` factories that lazily create contracts in [viewModelScope].”），其后紧跟另一段 KDoc 与函数声明，因此没有附着到任何声明，Dokka 不会渲染。
  - 影响：文件级总述实际缺失，生成的 API 文档中看不到这段说明。
  - 建议：改为文件级注释（放在 `package` 之前或使用 `@file:` 说明），或并入第一个函数的 KDoc。
  - 依据：`MviViewModels.kt:8-10` 之后是 `:12-22` 的另一段 KDoc 与 `:23` 的函数声明。
  - 复审：**成立**。第 8-10 行的 KDoc 后面跟空行和另一段 KDoc，未附着到任何声明，Dokka 不会渲染。建议改为 `@file:` 注释或并入第一个工厂的 KDoc。Low 合理。
  - 复审2：**成立（与复审一致）**。维持 Low。

- 🔵 Doc 8. [Low] `core/src/main/java/cc/colorcat/mvi/MviExtensions.kt:26-46, 53-90`
  - 问题：(a) `debounceLeading` 的 `require(timeMillis > 0L)` 位于 `flow {}` 内部，公共 KDoc 没有说明“非正值在收集时才抛 `IllegalArgumentException`”（`MviExtensionsTest` 的两个 `expected = IllegalArgumentException` 用例依赖的正是这一行为）。(b) `doOnClick` / `doOnLongClick` / `doOnCheckedChange` 的 KDoc 没有说明它们会覆盖 View 上已有的监听器，且多个 collector 同时收集同一个 View 时，先完成的一方会把监听器置空、导致另一方静默失效。
  - 影响：(a) 使用者在构造阶段拿不到参数错误，只能在首次收集时发现；(b) 监听器替换与互相置空的副作用只能从源码推断。
  - 建议：(a) 把校验移到公共函数体内（立即失败）或在 KDoc 中写明“收集期校验”；(b) 在三个扩展的 KDoc 中补一句“会替换已有监听器；同一 View 只应有一个活跃 collector”。
  - 依据：`MviExtensions.kt:31-46`（`require` 在 `flow {}` 内）；`MviExtensions.kt:55-59`、`:70-74`、`:84-88`（`setOnClickListener` + `awaitClose { setOnClickListener(null) }`）；`MviExtensionsTest.kt` 的 `debounceLeading with zero millis throws` / `with negative millis throws`。
  - 复审：**成立**。(a) `require(timeMillis > 0L)` 在 `flow {}` 内，构造时不抛、首次收集才抛，公共 KDoc 未说明；(b) `doOnClick` 等直接 `setOnClickListener`，`awaitClose` 置空，确实会覆盖已有监听器，同一 View 的多个 collector 会互相置空；当前 KDoc 只提醒 `trySend`，未提醒这两点。Low 合理。
  - 复审2：**成立（与复审一致）**。维持 Low。

### Name

- 🔵 Name 1. [Low] `core/src/test/java/cc/colorcat/mvi/internal/ScratchReviewTest.kt:43-53`
  - 问题：测试类名为 `ScratchReviewTest`（“scratch” 暗示临时草稿），不符合 `AGENTS.md` 的 `<Subject>Test` 约定；其 KDoc 自述是“pinning down the pipeline's failure semantics”，内容是正式回归测试。
  - 影响：命名暗示可删除，容易在后续清理中被误删；且 `normallyCompletingTransformerDoesNotLeaveZombieContract` 与 `ReactiveContractImplTest.kt:295` 的 `transformer completing while scope active invokes fatalErrorHandler` 场景重复（仅断言细节不同），增加维护成本。
  - 建议：重命名为 `PipelineFailureSemanticsTest`，或把两个用例并入 `ReactiveContractImplTest`；删除重复用例，保留 CONCURRENT 兄弟 intent 不被取消这一条独特覆盖。
  - 依据：`ScratchReviewTest.kt:53` 类名与 `:43-51` KDoc；`ReactiveContractImplTest.kt:295-330` 为重复场景。
  - 复审：**成立**。`ScratchReviewTest` 名称与 `AGENTS.md` 的 `<Subject>Test` 约定不符，KDoc 也自述是正式回归测试；`normallyCompletingTransformerDoesNotLeaveZombieContract` 与 `ReactiveContractImplTest` 的 `transformer completing while scope active invokes fatalErrorHandler` 场景重复（前者多断言队列关闭）。建议重命名并合并重复用例，保留 `retriableHandlerFailureDoesNotCancelInFlightSiblings` 这一独特覆盖。Low 合理。
  - 复审2：**成立（与复审一致）**。补充：重命名时保留 `retriableHandlerFailureDoesNotCancelInFlightSiblings`（CONCURRENT 兄弟 intent 不被取消）这一独特覆盖。维持 Low。

- 🔵 Name 2. [Low] `core/src/test/java/cc/colorcat/mvi/MviExtensionsTest.kt:15, 64`
  - 问题：一个文件里放了两个测试类 `MviExtensionsTest` 与 `DebounceLeadingTest`，文件名只对应前者。
  - 影响：与 `AGENTS.md` “Files named after primary class/interface” 的约定不符；`DebounceLeadingTest` 测的是 `MviExtensions.kt` 中的 `debounceLeading`，按约定应归属 `MviExtensionsTest` 或独立成文件。
  - 建议：把 `DebounceLeadingTest` 并入 `MviExtensionsTest`，或拆成 `DebounceLeadingTest.kt`。
  - 依据：`MviExtensionsTest.kt:15`（`class MviExtensionsTest`）与 `:64`（`class DebounceLeadingTest`）。
  - 复审：**成立**。`MviExtensionsTest.kt` 内含 `MviExtensionsTest` 与 `DebounceLeadingTest`，文件名只对应前者；`DebounceLeadingTest` 使用内部 `nanoTimeSource` 重载，拆成独立文件更符合约定。Low 合理。
  - 复审2：**成立（与复审一致）**。维持 Low。

### Style

- 🔵 Style 1. [Low] `core/src/main/java/cc/colorcat/mvi/MviCollects.kt:133-142`
  - 问题：`EventCollector.collectTyped(clazz, state, block)` 使用 `filter { clazz.isInstance(it) }.map { clazz.java.cast(it) as A }`：`clazz.java.cast(it)` 的返回类型已经是 `A`，后面的 `as A` 是冗余转换；同文件的 reified 重载已经走 `filterIsInstance`。
  - 影响：可读性下降，且 `as A` 是无意义的运行时检查，容易让人怀疑类型安全是否成立。
  - 建议：改为 `flow.filterIsInstance(clazz).launchWithLifecycle(...)`，或至少去掉 `as A`。
  - 依据：`MviCollects.kt:137-142`；同文件 `:160-165` 的顶层 `collectTyped` 使用 `filterIsInstance<E>()`。
  - 复审：**成立**。`clazz.java.cast(it) as A` 中的 `as A` 是冗余的（`cast` 已返回 `A` 的平台类型）；`Flow.filterIsInstance(KClass)` 在 kotlinx-coroutines 1.11.0 中可用，建议直接替换。Low 合理。
  - 复审2：**与复审结论存在事实分歧，需编译验证**。复审认为 `Flow.filterIsInstance(KClass)` 在 1.11.0 可用、建议直接替换；我担心的是签名而非可用性：该重载为 `inline fun <reified R> Flow<*>.filterIsInstance(klass: KClass<R>)`，而 `EventCollector.collectTyped(clazz, ...)` 是非 inline 成员函数、类型参数 `A` 无法具体化，调用点可能报 “Cannot use 'A' as reified type parameter”。两者只能有一个成立，建议先编译一次；若不确定，采用确定安全的改法——仅删除冗余的 `as A`（`clazz.java.cast(it)` 已返回 `A`）。维持 Low。

- 🔵 Style 2. [Low] `core/src/test/java/cc/colorcat/mvi/MviTest.kt:9`
  - 问题：未使用的 import `org.junit.Assert.assertNotNull`（本次对 `core/src` 全部 Kotlin 文件做正则扫描后的唯一命中）。
  - 影响：无功能影响，但启用 ktlint / detekt 后会产生告警。
  - 建议：删除该 import。
  - 依据：`MviTest.kt:9`；扫描范围为 `core/src` 下全部 `.kt` 文件。
  - 复审：**成立**。`MviTest.kt:9` 的 `assertNotNull` 在文件内无其他引用，是唯一未使用 import。Low 合理。
  - 复审2：**成立（与复审一致）**。维持 Low。

- ⚪ Style 3. [Info] `core/src/main/java/cc/colorcat/mvi/IntentTransformers.kt:1, 76`
  - 问题：文件级只声明了 `@file:OptIn(ExperimentalCoroutinesApi::class)`，但第 76 行调用 `flattenMerge(concurrency = Int.MAX_VALUE)`；同一 API 在测试中是用 `@OptIn(FlowPreview::class)` 标注的（`InternalExtensionsTest.kt` 多处）。主源码与测试对同一 API 的 opt-in 声明不一致。
  - 影响：若 `flattenMerge` 在 kotlinx-coroutines 1.11.0 中仍带 `@FlowPreview`，主源码会产生 opt-in 警告（若该注解为 ERROR 级别则无法编译）；若已稳定，则测试中的 `@OptIn(FlowPreview::class)` 是冗余的。
  - 建议：编译一次确认是否存在 opt-in 警告，再统一主源码与测试的 opt-in 声明（必要时在 `IntentTransformers.kt` 补 `@OptIn(FlowPreview::class)`）。
  - 依据：`IntentTransformers.kt:1`（仅 `ExperimentalCoroutinesApi`）、`:76`（`flattenMerge`）；`InternalExtensionsTest.kt` 中使用 `flattenMerge` 的用例均带 `@OptIn(FlowPreview::class)`；本次未运行编译验证。
  - 复审：**不成立（前提错误）**。kotlinx-coroutines 1.11.0 的 `flattenMerge` 标注的是 `@ExperimentalCoroutinesApi`（source jar `commonMain/flow/operators/Merge.kt:134`），不是 `@FlowPreview`；`IntentTransformers.kt` 已有文件级 `@OptIn(ExperimentalCoroutinesApi::class)`，主源码不会因此告警，也不需要补 `FlowPreview`。测试中的 `@OptIn(FlowPreview::class)` 反而是冗余/过时的，应删除或改为 `ExperimentalCoroutinesApi`。建议关闭该条，或改写为“清理测试中的冗余 opt-in”。
  - 复审2：**接受复审的源码证据，关闭本条并改写**。复审引用 source jar（`commonMain/flow/operators/Merge.kt:134`）确认 `flattenMerge` 标注为 `@ExperimentalCoroutinesApi` 而非 `@FlowPreview`，主源码文件级 opt-in 因此正确、不会告警，我原条目的“待验证”前提不成立。结论改为：**主源码无需改动，应清理测试中冗余/过时的 `@OptIn(FlowPreview::class)`**（`InternalExtensionsTest` 多处）。建议关闭本条，或降为 Info 级清理项。

## Positive Findings

- 🟢 Positive. [Positive]
  - 观察：管线失败语义有针对性测试，且 KDoc 与实现逐条对应——zombie contract（transformer 正常结束）、per-intent retry、`PartialChange.apply` 抛错进 fatal、scope 取消不触发 fatal、入口队列的 `Full` / RENDEZVOUS / CONFLATED / `DROP_OLDEST` / `DROP_LATEST` 语义都有用例覆盖。
  - 价值：这些正是使用者最容易踩坑的语义，测试与注释同时钉住行为，后续重构风险低。
  - 位置：`core/src/main/java/cc/colorcat/mvi/internal/ReactiveContractImpl.kt`、`core/src/test/java/cc/colorcat/mvi/internal/ReactiveContractImplTest.kt`
  - 复审：**成立**。全量 181 个测试通过；失败语义、队列策略、取消路径均有对应用例。补充：HYBRID handler 取消语义是唯一明显未覆盖的缺口（见 Bug 1 / Test 2）。
  - 复审2：**成立（与复审一致）**。补充：复审已实测 181 个测试 / 15 个测试类全部通过，为“失败语义有覆盖”提供了运行期证据。

- 🟢 Positive. [Positive]
  - 观察：group 生命周期的 KDoc 质量很高：`isRecoverableCloseCause`（为什么遍历 cause 链）、`FillMonitor`（深度是近似值、可能短暂为负、只影响诊断、自定义 Logger 抛异常会传播）、`sendWithReopen`（为什么只重试一次、为什么 `onBuffered` 必须放在 send 的 try 之外）、`groupHandle`（单路由协程、满载阻塞所有 group、buffered intent 可能被丢弃）都写清了取舍与竞态。
  - 价值：并发代码的“为什么不那样写”被记录在代码旁，避免后续误改；诊断近似性也明确标注，不会被误当作精确指标。
  - 位置：`core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt:25-216`
  - 复审：**成立**。`isRecoverableCloseCause`、`FillMonitor`、`sendWithReopen`、`groupHandle` 的 KDoc 与实现一致，且解释了取舍；唯一冲突是 `isRecoverableCloseCause` 的“recoverable”语义与公共 KDoc 的“fatal”表述不一致（Bug 1）。
  - 复审2：**成立（与复审一致）**。补充：复审指出的“`isRecoverableCloseCause` 的 recoverable 语义与公共 KDoc 的 fatal 表述冲突”正是 Bug 1 的文档侧根因，建议修复 Bug 1 时同步统一这处措辞。

- 🟢 Positive. [Positive]
  - 观察：诊断信息做了脱敏：`tagLabel` 只输出类型与 hash，`diagnosticName` 只输出类名，并有不含 intent 字段值的测试断言（`diagnosticName does not contain sensitive data`）。
  - 价值：日志默认包含 intent 类名与 tag，但不会泄露业务字段，兼顾可观测性与隐私。
  - 位置：`core/src/main/java/cc/colorcat/mvi/internal/InternalUtils.kt:29-40`、`core/src/test/java/cc/colorcat/mvi/internal/InternalExtensionsTest.kt`
  - 复审：**成立**。`tagLabel` 只用类型 + hash，`diagnosticName` 只用类名；测试断言不含字段值。
  - 复审2：**成立（与复审一致）**。行号精确化：`tagLabel`（`InternalUtils.kt:30-32`）、`diagnosticName`（`:36-38`）。

- 🟢 Positive. [Positive]
  - 观察：配置校验集中在 `requireSupportedChannelConfig`，错误信息包含参数名与实际值；`ContractConfig`、`IntentQueueConfig`、`HybridStrategyConfig` 的非法组合都有测试。
  - 价值：构造期即失败并给出可操作信息，避免把非法容量带入运行时通道。
  - 位置：`core/src/main/java/cc/colorcat/mvi/internal/InternalUtils.kt:11-27`、`core/src/test/java/cc/colorcat/mvi/internal/ContractConfigTest.kt`、`KMviTest.kt`
  - 复审：**成立**。`requireSupportedChannelConfig` 覆盖 BUFFERED/RENDEZVOUS/CONFLATED/正数；`ContractConfigTest`、`KMviTest` 覆盖非法组合。
  - 复审2：**成立（与复审一致）**。行号精确化：`requireSupportedChannelConfig` 位于 `InternalUtils.kt:9-27`（原条目写 `:11-27`）。

- 🟢 Positive. [Positive]
  - 观察：两个 README 对关键陷阱都有明确说明：eventFlow 的 best-effort / 无 replay / 生命周期订阅时机、重试会重放失败前的副作用、`stateFlow.value` 不能用于状态相关决策、`withEvent(...).updateState(...)` 会清掉 event。
  - 价值：这些是 MVI 使用中最常见的错误来源，文档层面提前拦截。
  - 位置：`README.md:294-353`、`README.md:823-864`、`README.md:1018-1086`、`README.zh-CN.md` 对应章节
  - 复审：**基本成立**。英文 README 的陷阱说明完整；中文 README 在 HybridStrategyConfig / RetryPolicy 两节有缺口（Doc 2），所以“两个 README 都明确说明”只对大部分条目成立。
  - 复审2：**基本成立（与复审一致）**。补充：Doc 2 的两处中文缺口不影响本条列出的四个陷阱说明，但修 Doc 2 时建议顺带核对中文版是否覆盖全部陷阱条目。

## 后续步骤建议

1. 先补 HYBRID handler 取消的测试（Test 2），确认实际行为后处理 Bug 1（修代码或修文档，二选一）。
2. 同步中英 README：补齐监控阈值说明、双标记 intent 行为、`groupCountWarningThreshold`、JVM 单测中的 Logger 陷阱、安装版本号（Doc 1 / Doc 2 / Doc 3 / Doc 6）。
3. 统一 `KMvi` 测试重置方式（Test 3），并按优先级补 `MviCollects`、`ViewModel.contract(...)`、`unregister` 的测试（Test 1 / Test 4 / Test 5）。
4. 低优先级清理：`ScratchReviewTest` 重命名、模板测试类删除、冗余转换与未使用 import、opt-in 声明统一（Name 1 / Name 2 / Test 8 / Style 1-3）。

Status: COMPLETE

- 严重性计数：🔴 0 / 🟠 0 / 🟡 8 / 🔵 17 / ⚪ 2（共 27 条 Findings + 5 条 Positive Findings）
- 完成日期：2026-12-13

## 复审总结（2026-12-13）

- 27 条 Findings：**23 条成立/基本成立**（含 2 条“已实测确认”），**3 条部分成立**（Design 1、Design 2、Doc 4），**1 条不成立**（Style 3）。
- 级别建议：Design 1 从 Medium 降为 Low；Doc 4 可降为 Info；Style 3 建议关闭或改写为“清理测试中的冗余 `FlowPreview` opt-in”。其余级别维持；原报告编号与计数不重排。
- 处理顺序建议：
  1. Bug 1 / Test 2：先决定 HYBRID 取消语义。实测与 `isRecoverableCloseCause` KDoc 表明当前实现有意把 child timeout 视为可恢复，建议优先按 (b) 修公共 KDoc/README，并补回归测试；若要改成 fatal，则需同时处理“handler 内 `take(1)` / 显式取消”等预期场景，避免误伤。
  2. Test 3：统一 `KMvi` 完整重置，消除顺序依赖。
  3. Doc 1 / Doc 2 / Doc 3 / Doc 6：同步中英 README 与测试模板；Doc 6 在发布流程中核对版本。
  4. Design 1：`LazyThreadSafetyMode.SYNCHRONIZED` 或明确单线程约束；注意不要用 `PUBLICATION` 替代。
  5. 测试补齐：Test 1 / Test 4 / Test 5 / Test 6 / Test 7 / Test 8。
  6. Style 3：删除测试中冗余的 `@OptIn(FlowPreview::class)`，主源码无需改动。

Status: COMPLETE

- 复审后计数：原报告 27 条（🟡 8 / 🔵 17 / ⚪ 2）；复审结论为成立/基本成立 23、部分成立 3、不成立 1；建议调整 Design 1→Low、Doc 4→Info、Style 3 关闭。
- 复审日期：2026-12-13

## 复审2 结论汇总（2026-12-13）

- 复审2 基准：`1edf2fd`（含复审一轮的逐条结论）。方法：只读复核——逐条比对源码 / 测试 / README 事实与复审结论，未修改任何项目文件，未运行构建或测试；复审一轮已运行 `:core:testDebugUnitTest`（181 个测试 / 15 个测试类通过），其临时 HYBRID 取消用例结果直接采信。
- 结论分布（对复审一轮的 27 条结论）：同意 24 条；部分同意并修正 3 条（Doc 6 的证据表述、Test 6 的精确化、Style 1 的事实分歧）；无推翻。
- 复审2 相对复审一轮的增量：
  1. 撤回我先前对 Doc 6 的降级建议（维持 Low），并修正复审“1.4.2 / 1.4.4 已定稿”的表述——历史中二者均为 `-SNAPSHOT`，仓库仅 `1.0.0` 一个 tag；准确证据是版本线已推进到 `1.5.1-SNAPSHOT`（`versionCode` 16）而 README 仍写 1.4.1。
  2. 修正 Test 6：工厂构造其实被 `LoggerTest.kt:17/23/29` 调用，只是从未 `log()`；复审“未触达 `Logger(threshold)`”应按此精确化。
  3. Style 1 与复审存在事实分歧：`filterIsInstance(KClass)` 为 `inline + reified R`，在非 inline 成员函数中以非具体化 `A` 调用可能编译失败；安全改法是仅删除 `as A`，需一次编译确认。
  4. 采纳复审的级别调整：Design 1 Medium → Low、Doc 4 Low → Info、Style 3 关闭（改写为“清理测试中冗余 opt-in”）。
  5. 确认复审的计数修正（主源码 18 个 `.kt`、测试类 15 个）与附带发现（`AGENTS.md:28` 的 `:core:test --tests` 在 AGP 9 下不可用，应为 `:core:testDebugUnitTest --tests`）。
- 严重性计数（采纳全部级别建议后）：🔴 0 / 🟠 0 / 🟡 7 / 🔵 17 / ⚪ 2，共 26 条（Style 3 关闭；Design 1 降为 Low；Doc 4 降为 Info）。
- 原报告计数（未调整）：🔴 0 / 🟠 0 / 🟡 8 / 🔵 17 / ⚪ 2，共 27 条。
- 未验证事项：(1) `filterIsInstance(KClass)` 在非 inline 调用点的可编译性（Style 1）；(2) Maven Central 上 `core` 的最新已发布版本（Doc 6）；(3) `explicitApi()` 在 AGP 9 内置 Kotlin 下的可用性（Design 5）。三项需编译或联网，本次按只读约定未执行。
- 复审2 结论：复审一轮的 27 条结论整体可靠；核心判断（HYBRID 取消静默丢弃、公共 API 测试缺口、中英 README 差异）成立，本轮仅补充 3 处证据 / 表述修正并确认级别调整。

Status: COMPLETE

- 复审2 后计数：复审一轮 27 条（成立/基本成立 23、部分成立 3、不成立 1）；复审2 同意 24 条、部分同意并修正 3 条（Doc 6 证据表述、Test 6 精确化、Style 1 待编译验证）、无推翻。
- 复审2 日期：2026-12-13
## 处理结论与已落地修改（2026-12-13）

### 决策（已确认）

- **Design 1**：代码保持不变（仍为 `LazyThreadSafetyMode.NONE`），只在注释中说明「通常应在主线程调用，尤其是首次调用时」；多线程安全性结合使用场景判断，不做过度防御。已在两个公共 `contract(...)` 工厂与 `ReactiveContractLazy` 的 KDoc 中补充线程说明。
- **Design 2**：保持现状，不为 `dispatchWithLifecycle` 增加返回参数；需要处理结果时应在 ViewModel 中进行（参见 `app/src/main/java/cc/colorcat/mvi/sample/count/CounterFragment.kt`）。
- **Bug 1**：暂不修改，待进一步讨论。已按 Test 2 的结论补一条回归测试锁定当前语义（HYBRID 下取消 = 可恢复、丢弃该 Intent、不重试、不 fatal、仅 DEBUG 日志、同 tag 下一个 Intent 重新打开 group），后续无论选择修代码还是修文档，都有明确基线。
- **Design 4**：`beforeSend` 仅测试调用，已从生产代码移除（签名、KDoc、调用点）。唯一依赖它的测试改写为「首个 group 的 handler 立即完成 + `Channel.RENDEZVOUS`」的确定性场景：RENDEZVOUS 让无人消费的 group 无法静默吞掉 Intent，router 必然观察到关闭并重新打开一次；仍然验证「重新打开一次且只投递一次」。

### 已落地修改

主源码（`core/src/main`）：

- `MviViewModels.kt`：两个公共工厂与 `ReactiveContractLazy` 的 KDoc 补充主线程/首次调用说明（Design 1）；删除悬空 KDoc 并并入第一个工厂的 KDoc（Doc 7）。
- `HandleStrategies.kt`：`HybridStrategyConfig` 改为 `data class`，显式保留 `toString()` 覆写（Design 3）。
- `internal/InternalExtensions.kt`：`groupHandle` 移除 `beforeSend` 参数、KDoc 与调用点（Design 4）。
- `MviCollects.kt`：`collectTyped(clazz, ...)` 去掉 `clazz.java.cast(it)`（`java.lang.Class` 使用 + 平台类型），改为 `filter { clazz.isInstance(it) }` + `map { it as A }`，并在函数级加 `@Suppress("UNCHECKED_CAST")`（Style 1；按反馈消除该处警告）。
- `MviExtensions.kt`：`debounceLeading` 的 `timeMillis` 校验移到内部重载的 `flow {}` 之前（立即失败），公共重载恢复为单行委托；KDoc 补充 `@throws` 说明；`doOnClick` / `doOnLongClick` / `doOnCheckedChange` 的 KDoc 补充「会覆盖已有监听器、同一 View 只应有一个活跃 collector」（Doc 8）。
- `Mvi.kt`：`Mvi.Intent` KDoc 补充双标记冲突行为（回退分组 + 每个类型只告警一次）（Doc 3）。

测试（`core/src/test`）：

- `ReactiveContractImplTest` / `IntentTransformersTest` / `IntentHandlersTest`：`@Before` 改为 `KMvi.Configuration(...)` 完整重置，删除无效的 `KMvi.configure { this }`（Test 3）。
- `ReactiveContractImplTest`：新增 `HYBRID handler cancellation is recoverable, drops the intent and reopens the group`（Test 2）。
- `IntentHandlersTest`：新增两条 `unregister` 用例（移除后回退 default、移除未知类型为 no-op、reified 与 Class 重载等价）（Test 4）。
- 新增 `MviViewModelsTest`：覆盖公共 `ViewModel.contract(...)` 的懒创建、`setup` 只执行一次（Test 5）。
- `InternalExtensionsTest`：重写依赖 `beforeSend` 的用例；`@OptIn(FlowPreview::class)` 全部改为 `@OptIn(ExperimentalCoroutinesApi::class)`（Design 4 / Style 3）。
- `ScratchReviewTest` → `PipelineFailureSemanticsTest`，删除与 `ReactiveContractImplTest` 重复的 zombie contract 用例，保留 CONCURRENT 兄弟 intent 不被取消的独特覆盖（Name 1）。
- `DebounceLeadingTest` 拆分为独立文件（Name 2）；`MviTest` 删除未使用 import（Style 2）；`ContractConfigTest` 补 `TestLogger` 规则，删除 `ExampleUnitTest` / `ExampleInstrumentedTest` 模板桩（Test 8）。

文档：

- `README.md` / `README.zh-CN.md`：Logger 参数名统一为 `cause`（Doc 4）；测试示例改用 no-op logger 并说明原因（Doc 1）；Intent 章节补双标记冲突、`HybridStrategyConfig` 补 `groupCountWarningThreshold`（Doc 3）；补 `asContract()` 与 `unregister` / `IntentHandlerRegistry` 说明（Doc 5）；安装章节补「最新已发布版本见 Maven Central 徽章」（Doc 6）。
- `README.zh-CN.md`：补齐 HybridStrategyConfig 的监控阈值/未监控类型/处理顺序，以及 RetryPolicy 的 `flowOf(...)` / `asSingleFlow()` 立即求值反例（Doc 2）。
- `AGENTS.md`：`:core:test --tests` 改为 `:core:testDebugUnitTest --tests`（复审一轮附带发现）；instrumented 测试覆盖行改为 None。

### 暂缓（需额外条件）

- **Design 5**（`explicitApi()`）：需先确认 AGP 9 内置 Kotlin 是否暴露该 DSL，且一次性补齐显式可见性/返回类型的改动量较大，建议单独提交。
- **Test 1**（`MviCollects` 覆盖）：需要新增 `androidx.lifecycle:lifecycle-runtime-testing` 依赖，并先验证 `repeatOnLifecycle` 在纯 JVM 单测中的可行性。
- **Test 7**（View 扩展覆盖）：需要 Robolectric 或 instrumented test。
- **Style 1 的备选方案**（改用 `filterIsInstance(clazz)`）：与复审一轮存在分歧，需一次编译确认；当前采用确定安全的「仅删除 `as A`」。
- `core/build.gradle.kts` 的 `testInstrumentationRunner` 与 `androidTestImplementation` 依赖在删除模板桩后已无对应源码，可保留（无副作用）或后续清理。

### 验证状态

- 本轮修改**均未编译、未运行测试**（按只读审查约定未执行构建）。建议运行 `./gradlew :core:testDebugUnitTest` 验证；风险最高的是新增/改写的三条用例：`InternalExtensionsTest` 的 RENDEZVOUS 重新打开场景、`ReactiveContractImplTest` 的 HYBRID 取消用例、`MviViewModelsTest` 的 ViewModel 集成用例。

Status: COMPLETE

- 处理后状态：Design 1 仅补注释、Design 2 保持现状、Bug 1 暂缓（已加回归测试）、Design 4 移除 `beforeSend`；其余按两轮复审结论落地，Design 5 / Test 1 / Test 7 暂缓。
- 处理日期：2026-12-13
## Bug 1 处理：可恢复 + WARN 日志（2026-12-13）

### 决策

采用**方案 B**：行为保持不变（HYBRID 下 handler 取消 = 可恢复的分组结束——丢弃在途与该分组已缓冲的 Intent、不重试、不进入 fatal、同 tag 的下一个 Intent 重新打开分组），仅把可观测性提升到 **WARN**，并把语义写进公共文档，消除「实现与文档不一致」。未采用方案 A（改为 fatal）与方案 C（丢弃回调 / 策略开关）。

### 实现

- `core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt`
  - `groupHandle` 在 `flow {}` 开头捕获路由 Job：`val routingJob = currentCoroutineContext()[Job]`。
  - `openGroup` 的 `onCompletion`：可恢复取消且 `routingJob?.isActive == true` → `logger.w(TAG, closeCause)`，文案包含 tag、cause 名称、「在途与已缓冲 Intent 被丢弃且不重试」「同 tag 下一个 Intent 重新打开分组」与 `withTimeoutOrNull` 建议；路由已结束或已被取消（Contract 关闭）→ 仍为 DEBUG（新增 `Group flow aborted during shutdown and was removed`）；正常完成与非可恢复失败保持 DEBUG。
  - `groupHandle` KDoc 补充该语义与 WARN/DEBUG 的区分。
- `IntentHandlers.kt`（`IntentHandler.handle`）、`KMvi.kt`（`RetryPolicy`）、`HandleStrategies.kt`（`HYBRID`）：KDoc 明确「CONCURRENT / SEQUENTIAL 下逃逸取消 fatal；HYBRID 下按可恢复分组处理、丢弃并记 WARN、同 tag 下一个 Intent 重新打开分组」。
- `README.md` / `README.zh-CN.md`：HYBRID 章节新增一条要点，「Fatal Pipeline Errors」章节改为按策略区分。

### 测试

- `ReactiveContractImplTest`：`HYBRID handler cancellation is recoverable, drops the intent and reopens the group` 改为等待 WARN（新文案 `was cancelled and removed`），断言不变（不重试、`RetryPolicy` 未被调用、不 fatal、同 tag 下一个 Intent 重新打开分组）。
- `InternalExtensionsTest`：新增 `groupHandle warns when a group handler is cancelled while routing is active`（路由保持活跃时断言恰好一条 WARN、无 ERROR）；`groupHandle cancellation does not log failure` 追加「关闭期不得出现 WARN」断言，用于钉住路由 Job 判据。

### 备注与风险

- WARN 文案刻意避开既有告警过滤子串（`>=80%`、`is FULL`、`active groups reached`），避免影响 `InternalExtensionsTest` 的诊断断言。
- 判据基于 `routingJob.isActive`：若 handler 取消与 Contract 关闭几乎同时发生，可能记为 DEBUG（保守方向，不会误报）；正常关闭不会产生 WARN。
- 关闭期不再打印原 `Group flow aborted and was removed` 的 DEBUG，而是新的 shutdown 文案；外部若有日志匹配依赖需同步（仓库内无此类依赖）。
- 本轮修改同样**未编译、未运行测试**；建议运行 `./gradlew :core:testDebugUnitTest` 验证，重点关注新增的 WARN 用例与 shutdown 无 WARN 断言。

Status: COMPLETE

- Bug 1 处理：方案 B（行为不变 + WARN 日志 + 文档对齐）；未采用方案 A / C。
- 处理日期：2026-12-13
