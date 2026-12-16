Status: IN_PROGRESS

# 审查报告

- 生成日期：2026-12-15

## 摘要

- 审查范围：`core/` 模块（`core/src/main` 与 `core/src/test`），只读审查。
- 输出形式：Markdown 文件 [review_core_20261215.md](/Users/cxx/Workspace/My/k-mvi/docs/review_core_20261215.md)。
- 审查方法：通读主源码与测试，交叉核对 KDoc 与行为；重点追踪取消/异常从 ReactiveContract、IntentTransformers 到 groupHandle 的传播。
- 已运行检查：只读检索（文件/行数、关键字、超过 120 字符行扫描、git 状态与历史）；未修改项目文件。
- 未运行检查及原因：未运行 `./gradlew :core:test`、`:core:lint` 与构建；按只读审查约定不执行有状态操作，Bug 1 建议以新增测试确认。
- 范围限制：未审查 `app/` 示例与仓库 README；未展开 kotlinx-coroutines / AndroidX 内部实现；未联网核对发布版本。
- 总体结论：整体实现、测试与 KDoc 质量较高；主要问题是合并型策略下 handler 取消语义与文档不一致，且缺少对应测试；另有参数校验、文档与格式方面的低优先级问题。
- 审查建议：先统一取消语义并补测试，再处理低优先级项。
- 严重性计数：🔴 0 / 🟠 0 / 🟡 2 / 🔵 3 / ⚪ 0

## Findings

### Bug

- 🟡 Bug 1. [Medium] [IntentTransformers.kt:59–77][transformers]
  - 问题：CONCURRENT 的 `flatMapMerge` 与 HYBRID 的 `flattenMerge` 都在子协程中收集内层 Flow。handler 逃逸的 `CancellationException` 只取消该子流，不会进入 [ReactiveContractImpl.kt:90–96][contract] 的 `catch`。因此 [IntentHandlers.kt:23–29][handlers]、[KMvi.kt:10–14][kmvi]、[HandleStrategies.kt:32–36][strategies] 所述“CONCURRENT/SEQUENTIAL 下逃逸取消 fatal”在 CONCURRENT 不成立；HYBRID 下带 `Concurrent` 标记的 Intent 取消也不会触发 group 关闭、WARN 或重建。另外，HYBRID 中包裹真实异常的 `CancellationException`（`isRecoverableCloseCause()` 为 false，[InternalExtensions.kt:39–47][internal] KDoc 称必须传播）在 `flattenMerge` 处同样被吞，仅剩同文件 `:321–323` 的 DEBUG 日志。
  - 影响：handler 内的超时/取消会静默丢弃 Intent、不调用 FatalErrorHandler，contract 仍可继续 dispatch；与 SEQUENTIAL 行为及上述文档不一致，排障困难。
  - 建议：统一语义。若保持 fatal，应在策略层识别“父协程仍活跃时逃逸的 CancellationException”并转换为可传播失败（HYBRID 需保留纯取消的 group 可恢复语义）；若接受当前行为，需修改上述 KDoc。并补充回归测试。
  - 依据：[ReactiveContractImplTest.kt:257–290][test-seq] 仅锁定 SEQUENTIAL 取消 fatal；同文件 `:1278–1335` 的 HYBRID fallback 取消用例断言 FatalErrorHandler 不触发且 contract 仍可用，说明 `flattenMerge` 不会把子流取消传回路由/contract；`retryWhen` 对 `CancellationException` 不重试（`IntentTransformers.kt:59-62`）。
  - 复审M：**成立**（核心判断正确，且实际行为比报告描述更"静默"）。核对方式：静态阅读仓库源码 + 本地 Gradle 缓存中的依赖源码（kotlinx-coroutines 1.11.0、androidx.lifecycle 2.11.1）；未运行构建、测试或 lint。
    - 依据核实：coroutines `commonMain/flow/internal/Merge.kt` 的 `ChannelFlowMerge.collectTo` 对每个内层 Flow 使用 `scope.launch { inner.collect(collector) }`；`flatMapMerge = map(transform).flattenMerge(concurrency)`（`commonMain/flow/operators/Merge.kt`）。子协程以 `CancellationException` 结束不会取消父协程，也不上报 `CoroutineExceptionHandler`，因此 CONCURRENT（`IntentTransformers.kt:74`）与 HYBRID 外层 `flattenMerge`（`:76`）的内层取消都到不了 [ReactiveContractImpl.kt:90–96][contract] 的 `catch`。`retryWhen` 在谓词返回 false 时原样重抛（`operators/Errors.kt:127-143`；`catchImpl` 仅在异常是当前 Job 的取消原因时强制重抛），所以 `handleWithRetry` 既不重试也不吞掉取消。
    - 结论 1（CONCURRENT）：逃逸取消 = 该 intent 静默丢弃、contract 仍可 dispatch、不触发 `FatalErrorHandler`，且**没有任何级别的取消相关日志**（`IntentHandlerDelegate` 只有 INFO 级 "Handling intent"）。[IntentHandlers.kt:24–29][handlers] 与 [KMvi.kt:11–14][kmvi] 声明的"CONCURRENT 下 fatal"与实现不符。
    - 结论 2（HYBRID + `Mvi.Intent.Concurrent`）：组内 `handleByTag` 走 `flatMapMerge`（`IntentTransformers.kt:86-91`），取消在组内子协程被吞，`groupHandle` 的 `onCompletion`（`InternalExtensions.kt:278`）不触发 → 无 group 关闭/移除、无 WARN、无重建，与 [HandleStrategies.kt:32–36][strategies] 描述的 HYBRID 语义不符（该 KDoc 未区分 Concurrent 标记组）。
    - 结论 3（包裹真实异常的 `CancellationException`）：组 `onCompletion` 命中 `closeCause is CancellationException -> group.cancel(closeCause)`（`InternalExtensions.kt:289`），移除后仅 DEBUG（`:321-323`），异常随后被 `flattenMerge` 子协程吞掉 → 不会 fail contract；[InternalExtensions.kt:39–47][internal] KDoc 的 "must be propagated" 在 contract 层不成立。
    - 补充（报告未提及）：该包裹型取消只有在路由协程此刻正阻塞于该组的 `trySend`/`send` 时，才会被 `sendWithReopen.reopenAfterClose` 抛出（`InternalExtensions.kt:175-179`）进而使 `groupHandle` 失败、contract 终止 —— 是否 fatal 取决于时序，行为更难预测，也说明"必须传播"仅在路由侧成立。
    - 建议取舍：报告给的两条路都可行；倾向"以实现为准修文档 + 为 CONCURRENT / HYBRID-Concurrent 组补一条 WARN（至少 DEBUG）日志"。理由：CONCURRENT 下按 intent 隔离取消更符合并发直觉，改为 fatal 会让一个 handler 内的 `withTimeout` 拖垮整个 contract 并丢弃队列中全部 intent；若坚持统一为 fatal，需在 `handleWithRetry` 外把"父协程仍活跃时逃逸的取消"转成非取消异常，并注意这会触发 `RetryPolicy` 且会取消 merge 内的兄弟协程，语义变化较大。
    - 严重性：维持 🟡 Medium 合理；若考虑"使用者可能依赖文档中 fatal 的假设"，可上调至 High 边缘，但不建议在未补测试前改行为。

- 🔵 Bug 2. [Low] [MviCollects.kt:184–193][collects]
  - 问题：带 `state: Lifecycle.State` 的公共入口最终把它传给 `repeatOnLifecycle`；后者不接受 `Lifecycle.State.INITIALIZED` 并抛 `IllegalArgumentException`，异常发生在 `lifecycleScope.launch` 的子协程内；入口无校验，KDoc 也未说明。
  - 影响：传入 INITIALIZED 时调用看似成功，随后异步异常（Android 上可能崩溃），而非在调用点立即失败。
  - 建议：在公共入口 `require(state != Lifecycle.State.INITIALIZED)` 并写入 KDoc；补一条测试。
  - 依据：`MviCollects.kt:190`；公共入口 `:26-30`、`:98-102`、`:171-179` 均无校验。
  - 复审M：**成立**。核对：androidx.lifecycle 2.11.1 `commonMain/androidx/lifecycle/RepeatOnLifecycle.kt:69-75` 中 `Lifecycle.repeatOnLifecycle` 首行即 `require(state !== Lifecycle.State.INITIALIZED)`（抛 `IllegalArgumentException`，其 KDoc 亦明示 "Passing it as a parameter will throw an IllegalArgumentException"），`LifecycleOwner.repeatOnLifecycle`（`:156-159`）只是委托。而 `MviCollects.kt:175-178`（`dispatchWithLifecycle`）与 `:189-192`（`launchWithLifecycle`）都在 `lifecycleScope.launch { ... }` 内调用，异常因此发生在子协程，经 `CoroutineExceptionHandler` 上报（Android 默认崩溃），调用点无法同步感知。
    - 入口无校验确认：`collectState`（`:26-30`）、`collectEvent`（`:98-102`）、`dispatchWithLifecycle`（`:171-179`）、`launchWithLifecycle`（`:184-193`）均直接透传 `state`，KDoc 也未说明 INITIALIZED 限制。
    - 修正一处引用：报告"依据"中的 `:171-179` 实际是 `dispatchWithLifecycle`，被点名的 `launchWithLifecycle` 位于 `:184-193`；结论不受影响。
    - 补充：`StateCollector`/`EventCollector` 在构造期就创建 `SupervisorJob(owner.lifecycleScope.coroutineContext[Job])`（`:40`、`:113`），即便所有 `collectXxx` 因 INITIALIZED 失败，job 仍挂在 lifecycleScope 下随父作用域取消，不构成额外泄漏。
    - 建议：同意在入口 `require`；更省事的做法是只在 `launchWithLifecycle` 与 `dispatchWithLifecycle` 两个汇聚点各校验一次即可覆盖全部公共入口，并同步补 KDoc。严重性 🔵 Low 合理（需显式传入 INITIALIZED 才会触发）。

### Test

- 🟡 Test 1. [Medium] [ReactiveContractImplTest.kt:1271–1335][test-finding]
  - 问题：在 contract 层，取消语义只覆盖 SEQUENTIAL fatal 与 HYBRID fallback 可恢复；缺少 CONCURRENT、HYBRID 下 Concurrent 标记 Intent、以及 `CancellationException` 包裹真实异常（不可恢复）的用例。`:1275` 注释“CONCURRENT / SEQUENTIAL treat the same exception as fatal”没有 CONCURRENT 测试支撑。
  - 影响：Bug 1 的偏差无法被回归测试捕获。
  - 建议：补三类用例，分别断言 FatalErrorHandler 是否触发、WARN/DEBUG 日志、group 是否重建、后续 dispatch 结果。
  - 依据：同文件 `:257–290`（SEQUENTIAL）与 `:1278–1335`（HYBRID fallback）。
  - 复审M：**成立**。核对：`ReactiveContractImplTest.kt` 中与逃逸取消相关的用例只有 SEQUENTIAL（`:257-290`，`withTimeout(1) { awaitCancellation() }` → fatal + `Unavailable`）与 HYBRID fallback（`:1278-1335`）；全测试目录检索无 CONCURRENT 逃逸取消用例、无 HYBRID `Mvi.Intent.Concurrent` 组取消用例、无"取消包裹真实异常"用例（`PipelineFailureSemanticsTest` 只覆盖 merge 拆除时兄弟协程的取消）。
    - 补充（比报告更严重）：`:1275` 的注释 "CONCURRENT / SEQUENTIAL treat the same exception as fatal" 对 CONCURRENT 本身是**错误**的（按 Bug 1 复审结论实际为静默丢弃），不只是"缺少测试支撑"，会误导后续维护者，应随 Bug 1 一并修正。
    - 建议补的用例断言：(1) CONCURRENT：fatal 未触发、后续 `dispatch` 仍 `Submitted`、被取消 intent 不产生状态变更；(2) HYBRID + `Concurrent` 标记：group 未关闭/无 WARN、同 tag 后续 intent 正常处理；(3) 包裹型取消（`CancellationException(cause = IllegalStateException(...))`）：HYBRID 下仅 DEBUG、contract 存活。严重性 🟡 Medium 合理，且应与 Bug 1 同批处理（先定语义再锁测试）。

### Doc

- 🔵 Doc 1. [Low] [IntentQueueConfig.kt:10][queue]
  - 问题：KDoc 写成 `SUBMITTED`，公开类型名为 `DispatchResult.Submitted`（[DispatchResult.kt:12][dispatch]）。
  - 影响：文档名称与 API 不一致。
  - 建议：改为 `[DispatchResult.Submitted]`。
  - 依据：上述两处定义。
  - 复审M：**成立**。核对：[IntentQueueConfig.kt:10][queue] 写作 `` `SUBMITTED` from [ReactiveContract.dispatch] ``，而公开类型为 `DispatchResult.Submitted`（[DispatchResult.kt:12][dispatch] 的 `data object Submitted`），且未写成可解析链接。属纯文档笔误，🔵 Low 合理；建议按报告改为 `[DispatchResult.Submitted]`。同文件其余 KDoc 未发现同类不一致。

### Style

- 🔵 Style 1. [Low] [InternalUtils.kt:21][utils]、[KMviTest.kt:53, 315–316][kmvitest]
  - 问题：这些行超过仓库约定的 120 字符（最长 136）。
  - 影响：违反 AGENTS.md 的编码约定。
  - 建议：折行。
  - 依据：只读行宽扫描。
  - 复审M：**成立**。实测行宽（`core/src` 全量扫描）：[InternalUtils.kt:21][utils] = 129、[KMviTest.kt:53][kmvitest] = 136、`:315` = 128、`:316` = 123，与报告一致且仅此 4 行超限。`.editorconfig` 的 `max_line_length = 120` 与 AGENTS.md 约定一致。补充：仓库未接入 ktlint/detekt/spotless（`build.gradle.kts`、`core/build.gradle.kts`、`gradle/libs.versions.toml` 均无相关插件），因此不会导致构建失败，可随手折行修复；严重性 🔵 Low 合理。

## Positive Findings

- 🟢 Positive. [Positive]
  - 观察：失败语义、队列策略与 group 生命周期都有针对性测试与清晰 KDoc（如 sendWithReopen 只重试一次、FillMonitor 近似深度、取消丢弃语义、PartialChange 抛错与 per-intent retry）。
  - 价值：核心并发与失败语义有回归保护，诊断近似性有记录，后续重构风险低。
  - 位置：[ReactiveContractImplTest.kt][test-file]、[ReactiveContractImpl.kt][contract-file]、[InternalExtensions.kt][internal-file]。
  - 复审M：**同意**。抽查确认：`InternalExtensionsTest` 覆盖 `isRecoverableCloseCause` 的链式判定（含嵌套取消与包裹真实异常）、`sendWithReopen` 只重试一次 / 取消优先 / 不重发已投递 intent、`groupHandle` 的 WARN 与 DEBUG 分支及关闭期不告警；`ReactiveContractImplTest` 覆盖 `PartialChange.apply` 抛错、per-intent retry、transformer 提前完成、作用域取消等。本次复审亦未发现报告遗漏的高危问题。

## 复审M 汇总

- 复审方式：静态核对仓库源码，并查阅本地 Gradle 缓存中的依赖源码（kotlinx-coroutines 1.11.0 `flow/internal/Merge.kt`、`flow/operators/Merge.kt`、`flow/operators/Errors.kt`；androidx.lifecycle 2.11.1 `RepeatOnLifecycle.kt`）；未运行构建、测试或 lint，未修改除本文件外的任何项目文件。
- 结论：5 条 Findings 全部成立（Bug 1 / Bug 2 / Test 1 / Doc 1 / Style 1），无需要推翻的条目；Positive Findings 同意。
- 需要修正或加强的细节：
  - Bug 1：实际行为比报告描述更静默（CONCURRENT 与 HYBRID-Concurrent 组下**零日志**）；补充"包裹型取消是否 fatal 取决于路由是否正阻塞在该组 send 上"的时序依赖；建议优先"修文档 + 补日志"而非改为 fatal。
  - Bug 2：`launchWithLifecycle` 实际位于 `MviCollects.kt:184-193`（报告"依据"中的 `:171-179` 是 `dispatchWithLifecycle`）。
  - Test 1：`:1275` 注释对 CONCURRENT 的描述本身是错误的，不只是缺测试支撑。
  - Style 1：仓库无 ktlint/detekt/spotless，不会阻断构建。
- 优先级建议：先定 Bug 1 的取消语义（文档 vs 行为）并补 Test 1 的三类用例，再顺手处理 Bug 2 / Doc 1 / Style 1。

[transformers]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/IntentTransformers.kt#L59-L77
[contract]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/internal/ReactiveContractImpl.kt#L90-L96
[handlers]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/IntentHandlers.kt#L23-L29
[kmvi]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/KMvi.kt#L10-L14
[strategies]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/HandleStrategies.kt#L32-L36
[internal]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt#L39-L47
[test-seq]: /Users/cxx/Workspace/My/k-mvi/core/src/test/java/cc/colorcat/mvi/internal/ReactiveContractImplTest.kt#L257-L290
[test-finding]: /Users/cxx/Workspace/My/k-mvi/core/src/test/java/cc/colorcat/mvi/internal/ReactiveContractImplTest.kt#L1271-L1335
[collects]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/MviCollects.kt#L184-L193
[queue]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/IntentQueueConfig.kt#L10
[dispatch]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/DispatchResult.kt#L12
[utils]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/internal/InternalUtils.kt#L21
[kmvitest]: /Users/cxx/Workspace/My/k-mvi/core/src/test/java/cc/colorcat/mvi/internal/KMviTest.kt#L53-L316
[test-file]: /Users/cxx/Workspace/My/k-mvi/core/src/test/java/cc/colorcat/mvi/internal/ReactiveContractImplTest.kt
[contract-file]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/internal/ReactiveContractImpl.kt
[internal-file]: /Users/cxx/Workspace/My/k-mvi/core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt

Status: COMPLETE

- 严重性计数：🔴 0 / 🟠 0 / 🟡 2 / 🔵 3 / ⚪ 0
- 完成日期：2026-12-15
