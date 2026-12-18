Status: PROPOSED（待确认；本文档已创建，尚未修改源码）

# 基于 dev-improve-depth-2 的 Core 重构与可靠性改善方案

- 日期：2026-12-18
- 基线分支：`dev-improve-depth-2`
- 基线提交：`f09b607d806a1cc31589d92730675c8c2c2fe906`
- 范围：`core` 的 handler 执行、HYBRID 分组路由、相关测试与文档
- 目标：**先修复可证明的取消与关闭竞态，再做行为等价的职责收敛；不以减少行数为目标，不重新引入单文件巨石实现。**

---

## 1. 基线与结论

`dev-improve-depth-2` 已完成三项重要改进：

1. 将 `RetryPolicy` 和活跃期 handler 取消归一化收敛到 `IntentHandlerDelegate`。
2. 使用非 `CancellationException` 的 `HandlerCancellationException` 穿过 `flatMapMerge` / `flattenMerge`。
3. 将通道、容量诊断和 HYBRID 路由拆分到 `GroupChannel.kt` 与 `HybridGroupRouter.kt`。

该方向应保留，但当前实现仍有三个值得优先处理的正确性缺口：

| 优先级 | 位置 | 问题 | 后果 |
|---|---|---|---|
| P0 | `IntentHandlers.kt:103-120` | 普通失败触发重试后，第二次收集若发生取消，外层 `catch` 会抛出普通异常 `HandlerCancellationException`；`retryWhen` 因而可能再次调用 `RetryPolicy` | 违反“取消永不重试”，可能重复执行 handler 或把内部包装类型暴露给策略 |
| P1 | `HybridGroupRouter.kt:47-60,141-143` | `isClosedForSend` 预检查不读取关闭原因；取消关闭原因判断又把所有 `CancellationException` 都视为可恢复 | 已失败但尚未注销的旧组可能被直接替换，真实失败被吞掉；与 KDoc 的异常传播承诺不一致 |
| P1 | `InternalExtensions.kt:30-34`、`HybridGroupRouter.kt:27-28` | `HybridGroupRouter` 在调用 `groupHandle` 时创建，而不是在返回冷 Flow 的每次收集时创建 | 同一个 `groupHandle` 返回值被多次或并发收集时，不同路由会话共享 `activeGroups` 和告警状态，可能相互关闭通道 |

另有两项可维护性问题：

- `attemptSend` 直接操作通道并安排诊断调用，发送顺序这一通道级不变量仍留在路由器中。
- `groupHandle` 的语义 KDoc 与入口位于 `InternalExtensions.kt`，实现却位于 `HybridGroupRouter.kt`，文件职责和测试归属不够直观。

### 1.1 已验证基线

在隔离 worktree 中对同一基线执行过：

- `:core:test`：通过，198 个用例，0 failure / 0 error。
- `:app:assembleDebug`：通过。
- 关键取消与路由测试使用 `--rerun-tasks` 重复执行：通过。
- `:core:lint`：未能完成；下载 `com.android.tools.lint:lint-gradle:32.5.3` 时 TLS 握手失败，不是代码 Lint 报告。

本文档只记录方案；后续源码实施必须等待明确批准。

---

## 2. 目标、原则与不变量

### 2.1 目标

1. 让取消语义在首次收集、重试后的再次收集、不同策略和组关闭路径中保持一致。
2. 保证每个 `groupHandle` 收集拥有独立的路由会话。
3. 让每个 intent 的发送路径只有一处重开决策，并严格遵守“最多重开一次”。
4. 将通道发送及监控顺序收敛到 `GroupChannel`，将注册、重开和组生命周期留在 `HybridGroupRouter`。
5. 用端到端测试固定策略语义，用小范围内部测试固定竞态，不依赖睡眠时间碰运气。
6. 保持 public API、默认容量、背压策略及事件丢弃语义不变。

### 2.2 必须保持的语义

- `IntentHandler.handle()` 在构造 Flow 前同步抛出的普通异常仍绕过 `RetryPolicy`。
- 普通收集异常由当前 intent 的 `RetryPolicy` 决定是否重新收集；重试不重启整个 contract。
- `PartialChange.apply` 的异常不进入 `RetryPolicy`，仍走 fatal 路径。
- 活跃期纯取消：
  - `CONCURRENT` / `SEQUENTIAL`：交给 `FatalErrorHandler`，传入原始取消异常。
  - `HYBRID`：关闭并移除当前组，已接受 intent 按现有约定丢弃，记录 WARN；后续同 tag intent 可打开新组。
- 取消 cause 链末端为非取消异常时，解包出真实失败，所有策略均进入 fatal 路径。
- 父 scope 正常取消不调用 `FatalErrorHandler`，不产生误导性的 handler 取消 WARN。
- 发送顺序保持：`trySend` → 满则 `onFull()` → 挂起 `send`；成功后 `onBuffered()`。
- `onFull()`、`onBuffered()` 必须位于捕获发送关闭异常的 `try` 之外。自定义 Logger 抛错不能被误判为通道关闭，也不能造成已接受 intent 的重发。
- 处理关闭原因前先执行 `currentCoroutineContext().ensureActive()`，路由协程自身取消优先。
- 通道终止仍发生在精确注销之前，注销使用 `activeGroups.remove(tag, group)`，不能误删替代组。
- 已接受 intent 不因通道重建而自动补投；只有尚未被接受的 intent 可按现有规则重试一次。
- 容量监控仍是 best-effort 诊断，不承诺精确队列深度，不用于路由决策。
- 自定义 Logger 抛错仍按现有异常路径传播；本次不新增“吞掉 Logger 异常”的策略。

### 2.3 明确不采用的方案

- **不让 `HandlerCancellationException` 继承 `CancellationException`**：这会再次被合并操作符当成子协程正常取消，重新引入静默吞取消的问题。
- 不用 `runCatching` 包住整个发送或路由过程，避免混淆取消、监控异常和通道关闭。
- 不把 `activeGroups`、组重建回调或路由 Job 下沉到 `GroupChannel`。
- 不把 `CapacityMonitor`、`GroupCountMonitor` 和路由器重新合并为一个类或一个超长函数。
- 不引入 actor、独立 supervisor scope、全局组注册表或自动无限重开。
- 不通过修改 `app` 示例来适应错误；本方案预期无需修改 sample 源码。
- 不增加生产环境专用测试钩子、反射测试或基于固定 `delay` 的竞态断言。

---

## 3. 目标结构与职责

```text
IntentHandlerDelegate
  ├─ 精确类型查找 registered/default handler
  ├─ 在 cold Flow 收集时调用 handler.handle(intent)
  ├─ retryWhen：仅处理可重试的普通异常
  └─ 活跃期取消归一化为 HandlerCancellationException

StrategyIntentTransformer
  ├─ CONCURRENT / SEQUENTIAL：只负责调度
  └─ HYBRID：负责标记分类与 group tag 选择

groupHandle（每次收集）
  └─ new HybridGroupRouter（每次收集独立实例）
       ├─ activeGroups / GroupCountMonitor
       ├─ 选择或打开组
       ├─ 最多一次的可恢复关闭重开
       ├─ 组 Flow 的取消恢复、关闭、注销与日志
       └─ GroupChannel
            ├─ Channel<I>
            ├─ deliver(intent) -> GroupSendResult
            └─ CapacityMonitor
```

核心边界：

- `GroupChannel` 只回答“已接受”或“已关闭及原因”，不决定是否新建组。
- `HybridGroupRouter` 只消费发送结果，不再直接编排 `trySend` / `send` 和监控回调。
- `CoreReactiveContract` 仍只在 pipeline 边界解包 `HandlerCancellationException` 并调用 `FatalErrorHandler`，不向策略层扩散 contract 生命周期知识。

---

## 4. 详细实施内容

### A. P0：阻止“重试后的取消”再次进入 RetryPolicy

涉及：

- `core/src/main/java/cc/colorcat/mvi/IntentHandlers.kt`
- `core/src/main/java/cc/colorcat/mvi/internal/HandlerCancellationException.kt`
- `core/src/test/java/cc/colorcat/mvi/internal/IntentHandlersTest.kt`
- `core/src/test/java/cc/colorcat/mvi/internal/ReactiveContractImplTest.kt`
- `core/src/test/java/cc/colorcat/mvi/internal/PipelineFailureSemanticsTest.kt`

#### A1. 最小且正确的修复

保留 `HandlerCancellationException : IllegalStateException`，在 `retryWhen` 谓词中同时排除两类取消：

```kotlin
changes.retryWhen { cause, attempt ->
    cause !is CancellationException &&
        cause !is HandlerCancellationException &&
        retryPolicy.shouldRetry(intent, attempt, cause)
}
```

短路顺序必须保证策略完全看不到这两类异常。不要只把 `HandlerCancellationException` 当作普通失败传给策略再要求用户自行判断，因为该类型是 internal，公共策略无法可靠处理它。

保留当前外层 `flow { ... }.catch { ... }` 结构，它同时覆盖：

- `handler.handle(intent)` 同步抛出的活跃期取消；
- 返回 Flow 在首次或后续收集时抛出的活跃期取消。

普通同步构造异常仍位于 `retryWhen` 之外，因此不会被意外纳入重试。

#### A2. 取消识别与解包复用同一入口

在 `HandlerCancellationException.kt` 提供内部、可空的安全解包入口，例如：

```kotlin
internal val Throwable.handlerCancellationOrNull: CancellationException?
    get() = (this as? HandlerCancellationException)?.cancellation
```

由以下两处共用：

- `unwrapHandlerCancellation()`：contract 边界恢复原始取消。
- `HybridGroupRouter.normalizeEscapedCancellation()`：HYBRID 恢复组取消。

`nonCancellationCauseOrNull()` 的现有遍历语义不变，不为“简化”改成 eager sequence 或吞掉真实 cause。

#### A3. 必须先失败、后通过的回归用例

新增 delegate 用例：第一次收集抛出可重试 `IOException`，第二次抛出纯 `CancellationException`，策略始终返回 `true`。

断言：

- handler 恰好收集两次，不发生第三次；
- `RetryPolicy` 恰好因第一次普通失败调用一次；
- 第二次取消不调用策略；
- 最终抛出 `HandlerCancellationException`，其中保存第二次的原始取消。

contract 层至少覆盖 `CONCURRENT`、`SEQUENTIAL`、HYBRID fallback、HYBRID Concurrent 四种路径：

- 前两者进入 fatal，`FatalErrorHandler` 收到原始取消而非包装异常。
- 后两者按组取消处理，不进入 fatal，后续 intent 可处理。
- 所有路径都断言取消没有触发第二次重试决策。
- 保留“普通失败后成功重试”和“重试会重放已发射 change”的现有测试，防止修复误伤普通重试。

### B. P1：统一组关闭判定，删除吞异常的预检查

涉及：

- `core/src/main/java/cc/colorcat/mvi/internal/HybridGroupRouter.kt`
- `core/src/main/java/cc/colorcat/mvi/internal/GroupChannel.kt`
- `core/src/test/java/cc/colorcat/mvi/internal/HybridGroupRouterTest.kt`
- 后续 `GroupHandleTest.kt`

#### B1. 只有一个关闭处理入口

将 `route` 收敛为：

```kotlin
val group = activeGroups[tag] ?: openGroup(tag, emit)
sendWithReopen(group, intent, tag, emit)
```

删除基于 `isClosedForSend` 的预先替换分支。无论关闭在发送前还是发送中被观察到，都由 `sendWithReopen` 统一：

1. 检查路由协程是否仍活跃。
2. 判断关闭原因是否可恢复。
3. 非可恢复原因原样抛出。
4. 可恢复原因最多创建一个替代组。
5. 替代组仍未接受时抛出带原关闭原因的 `IllegalStateException`。

`GroupChannel.isClosedForSend` 没有其他用途时一并删除，避免今后重新出现两条重开路径。

#### B2. 可恢复取消必须检查 cause 链

复用 `nonCancellationCauseOrNull()`：

```kotlin
private fun Throwable?.isRecoverableCloseCause(): Boolean {
    if (this == null || this is ClosedSendChannelException) return true
    return this is CancellationException && nonCancellationCauseOrNull() == null
}
```

只取消、嵌套纯取消以及正常关闭仍可恢复；`CancellationException(cause = IOException(...))` 等包装真实失败不得被重开逻辑吞掉。

不在这里统一解包所有 Throwable：发送路径负责保留并传播实际 close cause；handler 失败解包仍由 `IntentHandlerDelegate` 负责。

#### B3. 竞态测试

保留现有 `sendWithReopen` 的直接测试，并新增“已失败、已关闭但尚未注销的旧组”用例：

- 通过同模块 `internal` 路由入口预置该状态，不使用反射，不增加生产运行时 hook。
- 下一个同 tag intent 必须观察到原失败，不得发射替代组 Flow。
- 纯取消或正常关闭的相同状态仍只重开一次。
- 替代组在接收前再次关闭时仍抛出 `IllegalStateException`，且打开次数有明确上限。
- 增加挂起发送与组失败同时发生的测试，验证路由取消优先、真实失败不会被降级为 DEBUG 后遗忘。

若为了该测试调整 `route` / `openGroup` 的可见性，只允许从 `private` 调整为 `internal`；它们所在类本身仍为 internal，不形成 public API，也不能为了测试增加可配置生产行为。

### C. P1：让路由状态真正属于一次 Flow 收集

涉及：

- `core/src/main/java/cc/colorcat/mvi/internal/HybridGroupRouter.kt`
- `core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt`（迁移前）
- `core/src/test/java/cc/colorcat/mvi/internal/HybridGroupRouterTest.kt`
- 后续 `GroupHandleTest.kt`

将入口改为在 `flow { ... }` 内创建路由器，并让其执行一个挂起的会话函数，而不是提前创建持有状态的对象再返回 Flow：

```kotlin
internal fun <I : Mvi.Intent, R> Flow<I>.groupHandle(
    config: HybridStrategyConfig,
    tagSelector: (I) -> Any,
    handler: Flow<I>.(tag: Any) -> Flow<R>,
): Flow<Flow<R>> = flow {
    val router = HybridGroupRouter(config, tagSelector, handler)
    router.collect(this@groupHandle) { emit(it) }
}
```

`HybridGroupRouter.collect` 接管现有 `handle` 中的 `try / catch / finally`，并接收一个组 Flow emitter。这样：

- 每次收集独立创建 `activeGroups`。
- `GroupCountMonitor` 的翻倍阈值按会话重新计算。
- 一个收集结束或失败时，不会关闭另一个收集的通道。
- 正常 contract 的单次长期收集行为不变。

新增回归测试：复用同一个 `groupHandle` 返回值启动两个独立收集，让两组同时处于活跃状态；结束其中一个后，另一个仍能接收并处理后续 intent。测试使用 `CompletableDeferred` 控制时序，不用固定睡眠推断活跃状态。

### D. P2：将一次发送及监控顺序收敛到 GroupChannel

涉及：

- `core/src/main/java/cc/colorcat/mvi/internal/GroupChannel.kt`
- `core/src/main/java/cc/colorcat/mvi/internal/HybridGroupRouter.kt`
- 新增 `core/src/test/java/cc/colorcat/mvi/internal/GroupChannelTest.kt`
- 调整 `HybridGroupRouterTest.kt`

#### D1. Channel 只负责一次投递

增加 internal `GroupSendResult`：

```kotlin
internal sealed interface GroupSendResult {
    data object Accepted : GroupSendResult
    data class Closed(val cause: Throwable?) : GroupSendResult
}
```

将当前 `attemptSend` 移为 `GroupChannel.deliver(intent)`，并保留以下顺序：

1. `trySend` 成功：执行 `onBuffered()`，返回 `Accepted`。
2. `trySend` 已关闭：返回 `Closed(result.exceptionOrNull())`。
3. 通道已满：先在发送 `try` 外执行 `onFull()`，再尝试挂起 `send`。
4. 挂起发送成功：在发送 `try` 外执行 `onBuffered()`，返回 `Accepted`。
5. 挂起发送抛错：只把异常包装为 `Closed(t)`，后续由路由器先检查协程取消。

`deliver` 不读取或修改 `activeGroups`，不知道 group tag 的注册表，也不决定重开。

#### D2. Router 显式表达最多两次尝试

将成员扩展：

```kotlin
group.sendWithReopen(intent, tag, emit)
```

改为普通成员函数：

```kotlin
sendWithReopen(group, intent, tag, emit)
```

内部使用 `for (attempt in 1..MAX_GROUP_SEND_ATTEMPTS)` 和局部 `currentGroup`，以 `MAX_GROUP_SEND_ATTEMPTS = 2` 直接表达“原组 + 最多一个替代组”。删除 `retried` 与 `while (true)` 组合。

可以给 emitter 增加私有 `GroupEmitter<R>` typealias，减少裸函数类型重复；不得因此扩大任何 public 签名。

#### D3. 诊断与警告保持现状

- 保留独立 `CapacityMonitor`，仅明确 `GroupChannel` 三个诊断转发函数的 `Unit` 返回类型。
- 保留 `GroupCountMonitor`，不为包装 `activeGroups` 再引入 `GroupRegistry`。
- 保留现有 WARN / DEBUG 级别与关键文案，不借本次重构批量删除日志。
- `Channel.DEFAULT_BUFFER_PROPERTY_NAME` 的 delicate API opt-in 尽量放在对应属性或最小声明范围；删除无用的 `isClosedForSend` 后，不应再留下相关编译警告。
- 大容量百分比计算继续使用 `Long` 中间值，避免溢出回归。

### E. P2：文件与测试归属收敛

在 A-D 稳定后单独执行等价文件整理，不与行为修复混为一个提交：

1. 将 `groupHandle` 及其完整语义 KDoc 移到 `HybridGroupRouter.kt`。
2. 删除仅含旧入口的 `InternalExtensions.kt`。
3. 将 `InternalExtensionsTest.kt` 按职责迁移：
   - `GroupHandleTest.kt`：冷 Flow 会话、组重开、顺序/并发、背压、诊断和取消集成。
   - `InternalUtilsTest.kt`：`diagnosticName`、容量属性解析等纯工具测试。
4. `HybridGroupRouterTest.kt` 只保留路由会话、关闭原因、注销和重开决策测试。
5. `GroupChannelTest.kt` 覆盖一次投递的三分支及 Logger 抛错不重发。
6. 测试 fixture 仍按测试类分别定义，不新增共享可变 fixture；继续使用 JUnit、`runBlocking` / `runTest` 和现有 `TestLogger`，不引入 Turbine。

文件整理只允许移动与机械更新引用；若发现需要改变条件顺序或日志行为，应停止并回到对应修复阶段单独处理。

### F. P3：文档与生命周期校验收尾

涉及：

- `AGENTS.md`
- `README.md`
- `README.zh-CN.md`
- `core/src/main/java/cc/colorcat/mvi/IntentHandlers.kt`
- `core/src/main/java/cc/colorcat/mvi/HandleStrategies.kt`
- `core/src/main/java/cc/colorcat/mvi/KMvi.kt`
- `core/src/main/java/cc/colorcat/mvi/MviCollects.kt`
- `core/src/test/java/cc/colorcat/mvi/MviCollectsTest.kt`
- `docs/optimization_plan_group_routing_20261216.md`

要求：

1. 修正 `AGENTS.md:102` 的绝对化描述：活跃期 handler 取消不是任何策略下都 fatal，HYBRID 是可恢复组结束。
2. 在 pipeline 与 Key Files 中准确描述 `IntentHandlerDelegate`、每次收集独立的路由器、`GroupChannel.kt` 和 `HybridGroupRouter.kt`。
3. README 的中英文取消、重试和组重建段落保持相同语义，并明确“重试后的再次收集发生取消也不会再进入 RetryPolicy”。
4. KDoc 继续说明：同步普通构造异常不重试、活跃期取消的策略差异、真实 cause 解包、最多一次重开和已接受 intent 的丢弃语义。
5. 为带 `Lifecycle.State` 的公共入口补充“不接受 `INITIALIZED`，调用点立即抛出 `IllegalArgumentException`”的简明 KDoc。
6. 扩展现有生命周期测试，覆盖 `collectEvent`、typed/all DSL 重载、顶层 `collectTyped` 和 `launchWithLifecycle`，不只验证当前的三个入口；这是测试与文档补齐，不改变已实现的校验策略。
7. 将旧优化方案标为 `SUPERSEDED` 并指向本文档，避免两个 `PROPOSED` 方案同时指导实施；不恢复包含旧行号和旧职责描述的清单。

---

## 5. 文件影响清单

| 文件 | 变更类型 | 主要内容 |
|---|---|---|
| `core/src/main/java/cc/colorcat/mvi/IntentHandlers.kt` | 修改 | 重试谓词排除包装取消，保持同步普通异常边界 |
| `core/src/main/java/cc/colorcat/mvi/internal/HandlerCancellationException.kt` | 修改 | 统一包装取消读取与解包入口 |
| `core/src/main/java/cc/colorcat/mvi/internal/HybridGroupRouter.kt` | 修改 | 单一路由关闭入口、每次收集独立会话、最多两次投递、组 Flow 生命周期 |
| `core/src/main/java/cc/colorcat/mvi/internal/GroupChannel.kt` | 修改 | `deliver`、发送结果、诊断顺序、最小 opt-in |
| `core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt` | 删除 | 入口迁移后移除空壳文件 |
| `core/src/main/java/cc/colorcat/mvi/internal/ReactiveContractImpl.kt` | 原则上不改 | 保留 pipeline 边界解包；仅在测试证明需要时做最小调整 |
| `core/src/main/java/cc/colorcat/mvi/IntentTransformers.kt` | 原则上不改 | 保持策略只负责调度 |
| `core/src/test/.../IntentHandlersTest.kt` | 修改 | 重试后取消、原始异常身份、策略调用次数 |
| `core/src/test/.../ReactiveContractImplTest.kt` | 修改 | 各策略端到端取消矩阵 |
| `core/src/test/.../PipelineFailureSemanticsTest.kt` | 修改 | 重试期间取消与并发 sibling 存活语义 |
| `core/src/test/.../HybridGroupRouterTest.kt` | 修改 | 关闭竞态、重开次数、精确注销、会话隔离 |
| `core/src/test/.../GroupChannelTest.kt` | 新增 | 单次投递与监控异常边界 |
| `core/src/test/.../InternalExtensionsTest.kt` | 拆分/重命名 | 迁移到 `GroupHandleTest` 与 `InternalUtilsTest` |
| `core/src/test/.../MviCollectsTest.kt` | 修改 | 所有生命周期入口的参数校验 |
| `AGENTS.md`、两份 README、相关 KDoc | 修改 | 同步真实行为与文件职责 |
| `app/**` | 预计不改 | 通过现有 sample 编译和测试验证兼容性 |

---

## 6. 测试矩阵与验收断言

### 6.1 取消与重试矩阵

| 场景 | CONCURRENT / SEQUENTIAL | HYBRID fallback / Concurrent | RetryPolicy |
|---|---|---|---|
| 首次收集纯取消 | fatal，收到原始取消 | 组关闭、WARN、后续可重建 | 不调用 |
| 普通失败一次后纯取消 | fatal，收到原始取消 | 组关闭、WARN、后续可重建 | 只因普通失败调用一次 |
| 取消 cause 链末端为 `IOException` | fatal，收到 `IOException` | 同样 fatal，不按可恢复取消处理 | 不处理取消本身 |
| 父 scope 取消 | 非 fatal，正常关闭 | 非 handler 取消 WARN | 不调用 |
| 普通失败后成功 | contract 保持可用 | 当前 intent 正常恢复 | 按 attempt 调用 |

所有重试场景同时断言执行次数，防止“结果看似正确但 handler 多执行了一次”。

### 6.2 路由与通道矩阵

| 场景 | 必须断言 |
|---|---|
| 活跃组正常接收 | 只投递一次，组内顺序不变 |
| 正常关闭/纯取消后可恢复关闭 | 只打开一个替代组；未接受 intent 只重投一次 |
| 非取消失败关闭 | 原失败传播，不打开替代组 |
| 包装真实失败的取消关闭 | 不视为可恢复，不静默重建 |
| 替代组也在接收前关闭 | 抛出指定 `IllegalStateException`，总尝试次数为 2 |
| 挂起发送与关闭竞态 | 路由取消优先；不丢真实失败；不产生死循环 |
| `onFull` / `onBuffered` Logger 抛错 | 异常不被识别成关闭；已接受 intent 不重发 |
| 旧组完成并替换 | `remove(tag, group)` 不删除新组 |
| 同一 `groupHandle` 被收集两次 | 组表和告警阈值隔离，一个结束不影响另一个 |
| 有界组填满 | 共享路由阻塞的既有语义和 WARN 保留 |
| `BUFFERED` / `UNLIMITED` / `RENDEZVOUS` / `CONFLATED` | 容量诊断范围和 CONFLATED latest-wins 语义不变 |

### 6.3 测试实现约束

- 新竞态用 `CompletableDeferred`、显式 Job 状态和带超时的等待协调。
- 不用 `Thread.sleep` 或任意 `delay(100)` 证明某个竞态“应该已经发生”。
- 每个异步测试在 `finally` 中取消并 join 自建 scope/collector。
- `FatalErrorHandler.Rethrow` 的测试继续安装适当的异常处理器，避免未处理异常掩盖断言。
- 修改全局 `KMvi` 的测试按项目约定完整 reset，避免跨类污染。
- 新测试在对应修复前先运行并确认能失败；随后实现修复并确认同一测试通过，保存该前后结果。

---

## 7. 分阶段提交与验证门槛

每个阶段独立提交，行为修复与纯重构不混合。

### Commit 1 — `fix: keep retried handler cancellation out of retry policy`

- 实施 A。
- 先增加可复现测试，再做最小修复。
- 验证 `IntentHandlersTest`、`ReactiveContractImplTest`、`PipelineFailureSemanticsTest`。
- 门槛：普通重试不变，四种策略路径的取消都不再次进入策略。

### Commit 2 — `fix: propagate failed stale group closures`

- 实施 B。
- 删除关闭预检查与不再需要的 `isClosedForSend`，恢复 cause-chain 判断。
- 验证 `HybridGroupRouterTest` 和组集成测试。
- 门槛：可恢复关闭仍可重开一次，非可恢复关闭绝不静默换组。

### Commit 3 — `fix: isolate hybrid routing state per collection`

- 实施 C。
- 验证同一路由 Flow 的两个收集互不干扰，以及现有单收集用例。
- 门槛：没有跨收集通道共享，正常 contract 行为不变。

### Commit 4 — `refactor: encapsulate group channel delivery outcomes`

- 实施 D。
- 只允许行为等价变化；若测试暴露行为差异，先区分是测试缺口还是重构回归。
- 验证 `GroupChannelTest`、`HybridGroupRouterTest`、`GroupHandleTest` 或迁移前对应测试。

### Commit 5 — `refactor: colocate group routing entry and tests`

- 实施 E。
- 只做文件移动、重命名和 import/测试调用更新。
- 使用 `git diff --find-renames` 检查没有意外逻辑修改。

### Commit 6 — `docs: align cancellation and routing contracts`

- 实施 F，并补齐生命周期入口测试。
- 文档必须反映最终代码，不提前承诺未实现行为。

任一阶段失败时只回退该阶段；P0/P1 修复不得因 P2 文件整理有争议而被一并撤回。

---

## 8. 完整验证命令

从仓库根目录执行：

```bash
# 差异卫生
git diff --check

# 主要单元测试
./gradlew :core:test

# 重点回归
./gradlew :core:testDebugUnitTest \
    --tests "cc.colorcat.mvi.internal.IntentHandlersTest" \
    --tests "cc.colorcat.mvi.internal.ReactiveContractImplTest" \
    --tests "cc.colorcat.mvi.internal.PipelineFailureSemanticsTest" \
    --tests "cc.colorcat.mvi.internal.HybridGroupRouterTest" \
    --tests "cc.colorcat.mvi.internal.GroupChannelTest" \
    --tests "cc.colorcat.mvi.internal.GroupHandleTest" \
    --rerun-tasks

# sample 与产物
./gradlew :app:testDebugUnitTest
./gradlew :core:assemble
./gradlew :app:assembleDebug

# Lint；若依赖下载失败，必须区分基础设施失败与代码问题
./gradlew lint
```

额外要求：

- 关键并发测试重复执行，不能只以一次绿色结果证明竞态消失。
- 检查触碰文件的 Kotlin compiler 输出，不新增 delicate API、冗余分支或类型检查警告。
- 若 `lint-gradle` 仍因 TLS 无法解析，明确报告该项未验证，不宣称 Lint 通过。
- 本仓库没有 `core/src/androidTest` 源码；本方案不虚构 instrumented test 覆盖。

---

## 9. 行为变化与消费方影响

### 9.1 Public API

本方案**不计划修改 public API 签名、公开默认值或配置项**：

- `IntentHandler`、`RetryPolicy`、`FatalErrorHandler` 签名不变。
- `HandleStrategy`、`HybridStrategyConfig` 默认值不变。
- `ContractConfig`、队列容量、overflow、snapshot/event buffer 策略不变。
- `DispatchResult` 不变。
- `MviCollects` 的 `INITIALIZED` 同步拒绝已存在，仅补测试与 KDoc。

### 9.2 异常与取消语义

会有意收紧以下现有行为：

1. 普通失败后的重试收集若被取消，不再把取消包装类型交给 `RetryPolicy`，也不再进行额外重试。
2. 已失败但尚未注销的旧 HYBRID 组不再被 `isClosedForSend` 预检查静默替换；真实失败会进入既有 fatal 路径。
3. 取消 cause 链含真实失败时，不再按可恢复关闭处理。
4. 内部 `groupHandle` 返回值的每次收集拥有独立路由状态，不再共享通道和告警阈值。

原因：使实现符合当前 public KDoc 已声明的“取消不重试、真实失败传播、最多一次重开”语义，并消除冷 Flow 的跨收集状态污染。

对消费方的影响：

- 若用户策略曾依赖“所有异常都回调，包括 internal 包装取消”，该偶然行为会消失；正常公开契约本来就不应暴露该 internal 类型。
- 若现有业务依赖失败组被静默替换，修复后会看到原有失败并通过 `FatalErrorHandler` 处理，这是有意的正确性收紧。
- 常规单收集 contract（包括 `app` sample）预计无需迁移；sample 源码不改，通过构建与测试确认。

### 9.3 日志与丢弃语义

- 不改变已接受 intent 的丢弃规则，不承诺 exactly-once。
- 不将 HYBRID 可恢复取消改成 fatal。
- 不批量调整日志级别或删除正常/关闭 DEBUG 日志。
- 非可恢复失败可能因不再被预检查吞掉而更可见，这是预期效果。

---

## 10. 风险与缓解

| 风险 | 缓解措施 |
|---|---|
| 取消再次被 merge 操作符吞掉 | 保留非取消异常包装；contract/HYBRID 边界分别恢复原始取消；保留四种策略路径测试 |
| 修复重试缺口时改变普通异常重试次数 | 保留并重跑成功重试、重放 change、同步构造异常不重试测试 |
| 删除预检查后暴露过去被吞掉的失败 | 作为独立行为修复提交；文档和最终响应明确说明影响 |
| 每次收集新建路由器增加对象分配 | 仅每次路由会话一个实例；正常 contract 生命周期只创建一次，无逐 intent 新对象 |
| `deliver` 抽取导致重复发送或取消误判 | 固定发送顺序；监控在发送 `try` 外；关闭后先 `ensureActive`；Logger 抛错专项测试 |
| 文件移动掩盖行为修改 | 文件整理单独提交，使用 rename-aware diff 和全量测试 |
| 竞态测试偶发绿色或挂死 | 使用确定性 gate 和超时；重复执行；所有自建协程必须清理 |
| 文档再次分叉 | 最后以代码和测试为准同步中英文 README、AGENTS 和 KDoc，旧计划标记 superseded |

---

## 11. 非目标

本次不处理：

- `KMvi.configure` 的全局线程安全模型。
- HYBRID 单路由协程导致的全局阻塞模型，不引入新的并发架构。
- 自动重放已接受但被组取消丢弃的 intent。
- exactly-once、事件持久化、snapshot/event buffer 的新策略。
- `Logger` 异常隔离策略或日志系统重设计。
- `IntentHandlerRegistry` 的父类型匹配。
- Compose、DI、instrumented/UI 测试体系。
- sample 的交互重设计。

这些事项需要独立问题定义、行为讨论和方案，不能混入本次可靠性重构。

---

## 12. 完成定义（Definition of Done）

- [ ] “普通失败后重试，再次收集取消”的新测试在修复前失败、修复后通过。
- [ ] 四种策略路径均证明取消不会再次进入 `RetryPolicy`。
- [ ] 失败旧组不被静默替换，纯取消仍可恢复，且重开次数严格受限。
- [ ] 同一 `groupHandle` 返回值的独立收集不共享路由状态。
- [ ] `GroupChannel.deliver` 保留全部发送、取消和 Logger 异常不变量。
- [ ] `:core:test` 全量通过，无失败或跳过的新增关键用例。
- [ ] `:core:assemble`、`:app:assembleDebug`、`:app:testDebugUnitTest` 通过。
- [ ] `lint` 已执行；若受外部依赖下载阻断，结果中明确注明未验证原因。
- [ ] 触碰文件无新增编译警告，`git diff --check` 通过。
- [ ] public API 与默认配置未变化；行为收紧及消费方影响在最终交付说明中逐项列出。
- [ ] 中英文 README、AGENTS、KDoc 与最终行为一致，旧方案不再处于冲突的 PROPOSED 状态。
- [ ] `app` 示例没有被留成编译失败或测试失败状态。
