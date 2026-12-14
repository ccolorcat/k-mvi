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

- 🔵 Bug 2. [Low] [MviCollects.kt:184–193][collects]
  - 问题：带 `state: Lifecycle.State` 的公共入口最终把它传给 `repeatOnLifecycle`；后者不接受 `Lifecycle.State.INITIALIZED` 并抛 `IllegalArgumentException`，异常发生在 `lifecycleScope.launch` 的子协程内；入口无校验，KDoc 也未说明。
  - 影响：传入 INITIALIZED 时调用看似成功，随后异步异常（Android 上可能崩溃），而非在调用点立即失败。
  - 建议：在公共入口 `require(state != Lifecycle.State.INITIALIZED)` 并写入 KDoc；补一条测试。
  - 依据：`MviCollects.kt:190`；公共入口 `:26-30`、`:98-102`、`:171-179` 均无校验。

### Test

- 🟡 Test 1. [Medium] [ReactiveContractImplTest.kt:1271–1335][test-finding]
  - 问题：在 contract 层，取消语义只覆盖 SEQUENTIAL fatal 与 HYBRID fallback 可恢复；缺少 CONCURRENT、HYBRID 下 Concurrent 标记 Intent、以及 `CancellationException` 包裹真实异常（不可恢复）的用例。`:1275` 注释“CONCURRENT / SEQUENTIAL treat the same exception as fatal”没有 CONCURRENT 测试支撑。
  - 影响：Bug 1 的偏差无法被回归测试捕获。
  - 建议：补三类用例，分别断言 FatalErrorHandler 是否触发、WARN/DEBUG 日志、group 是否重建、后续 dispatch 结果。
  - 依据：同文件 `:257–290`（SEQUENTIAL）与 `:1278–1335`（HYBRID fallback）。

### Doc

- 🔵 Doc 1. [Low] [IntentQueueConfig.kt:10][queue]
  - 问题：KDoc 写成 `SUBMITTED`，公开类型名为 `DispatchResult.Submitted`（[DispatchResult.kt:12][dispatch]）。
  - 影响：文档名称与 API 不一致。
  - 建议：改为 `[DispatchResult.Submitted]`。
  - 依据：上述两处定义。

### Style

- 🔵 Style 1. [Low] [InternalUtils.kt:21][utils]、[KMviTest.kt:53, 315–316][kmvitest]
  - 问题：这些行超过仓库约定的 120 字符（最长 136）。
  - 影响：违反 AGENTS.md 的编码约定。
  - 建议：折行。
  - 依据：只读行宽扫描。

## Positive Findings

- 🟢 Positive. [Positive]
  - 观察：失败语义、队列策略与 group 生命周期都有针对性测试与清晰 KDoc（如 sendWithReopen 只重试一次、FillMonitor 近似深度、取消丢弃语义、PartialChange 抛错与 per-intent retry）。
  - 价值：核心并发与失败语义有回归保护，诊断近似性有记录，后续重构风险低。
  - 位置：[ReactiveContractImplTest.kt][test-file]、[ReactiveContractImpl.kt][contract-file]、[InternalExtensions.kt][internal-file]。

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
