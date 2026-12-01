# CoreReactiveContract 改进建议

> 针对 `core/src/main/java/cc/colorcat/mvi/internal/ReactiveContractImpl.kt` 中
> `CoreReactiveContract` 的审查结论。代码无明确 bug，以下建议按 **优先级 P0 > P1 > P2** 排序。
> P0 建议直接实施；P1 为结构性增强，需评估 API 兼容性；P2 为可选长期演进方向。

---

## P0-1. 文档化 `FatalErrorHandler.handle` 的执行线程

### 问题

`errorHandler.handle(cause)` 在 `catch { }` 块中被调用，而 `catch` 位于 `flowOn(Dispatchers.Default)`
**上游**。这意味着 `handle` 运行在 **Default 线程**，而非 Main。

现有 KDoc(L260–262)只说明了时序("取消队列后调用")，未说明线程：

```kotlin
// 当前代码(ReactiveContractImpl.kt L255–263)
.catch { cause ->
    if (cause is CancellationException && !scopeJob.isActive) throw cause

    intentsChannel.cancel()
    logger.e(TAG, cause) { "MVI pipeline failed." }
    // The queue is already terminal. Returning suppresses propagation only; it does not
    // recover or restart this contract.
    errorHandler.handle(cause)   // ← 运行在 Dispatchers.Default
}
```

### 风险

用户在 `FatalErrorHandler` 中做 UI 操作(Toast / Snackbar / 崩溃上报弹窗)会在错误线程上
执行，产生难以排查的 `CalledFromWrongThreadException`。

### 建议

不改代码，仅补充 `FatalErrorHandler` 的 KDoc(此为文档层面的最小修复):

```kotlin
// FatalErrorHandler.kt — 建议补充的 KDoc
/**
 * ...
 * ## Execution Thread
 *
 * [handle] is invoked on [kotlinx.coroutines.Dispatchers.Default] (inside the contract
 * pipeline's `catch` operator, upstream of `flowOn`). Do NOT perform UI work directly;
 * switch to the main dispatcher first if needed:
 *
 * ```kotlin
 * errorHandler = FatalErrorHandler { error ->
 *     reportToCrashlytics(error)  // safe: background work
 *     // Toast.makeText(...)      // WRONG: would crash on Default dispatcher
 * }
 * ```
 */
```

---

## P0-2. 文档化 `dispatch()` 的 "Submitted 后丢失" 竞态窗口

### 问题

`dispatch()` 的 `trySend` 成功仅表示 intent 已入队。此后、消费之前，若发生：

- 致命失败(`catch` 中 `intentsChannel.cancel()`),或
- scope 取消(`invokeOnCompletion` 触发 `close()`)

缓冲中的 intent 会被**静默丢弃**,而调用方已拿到 `DispatchResult.Submitted`。

现有 KDoc(L325–338)覆盖了队列满 / 已关闭两种失败，但未点出这个 **提交后竞态窗口**。

### 建议

在 `dispatch` KDoc 中补充一段:

```kotlin
// ReactiveContractImpl.kt — dispatch KDoc 建议补充
/**
 * ...
 * ## Post-submission loss window
 *
 * [DispatchResult.Submitted] means the intent entered [intentsChannel]. It may still be
 * dropped without processing if, after submission but before consumption, the pipeline
 * fails fatally (the `catch` block cancels the queue) or the contract scope completes.
 * This is inherent to a buffered, non-blocking mailbox: treat `Submitted` as
 * "accepted for processing", never as a processing guarantee.
 */
```

---

## P0-3. 防御僵尸契约误报 —— 为 `close()` 路径增加显式标记

### 问题

`onCompletion` 的僵尸契约检测(L247–253)依赖一个**隐含前提**:

> `receiveAsFlow()` 正常完成 ⟺ channel 被 `close()` ⟺ scope 已结束(`invokeOnCompletion`)。

当前成立 —— `close()` 唯一调用点是 `scopeJob.invokeOnCompletion`。但 `intentsChannel` 是
类内私有变量，未来若新增一条 `close()` 路径(例如手动 shutdown API),`scopeJob.isActive`
仍为 true,正常关闭会被**误报为僵尸契约** `IllegalStateException`。

```kotlin
// 当前代码(L176–180)— close() 的唯一路径,隐含依赖 scope 结束
private val intentsChannel = Channel<I>(...).also { channel ->
    scopeJob.invokeOnCompletion {
        channel.close()
    }
}

// 当前代码(L243–254)— 僵尸契约检测
.onCompletion { cause ->
    if (cause == null && scopeJob.isActive) {   // ← 用 isActive 推断"非法完成"
        throw IllegalStateException("IntentTransformer completed while ...")
    }
}
```

### 建议

引入一个显式的关闭标记，把"正常关闭"与"僵尸完成"的判定从**间接推断**(`isActive`)
变为**直接信号**,消除对调用点唯一性的依赖:

```kotlin
// 建议修改 —— intentsChannel 声明处
@Volatile
private var closedNormally = false

private val intentsChannel = Channel<I>(
    capacity = intentQueueConfig.capacity,
    onBufferOverflow = intentQueueConfig.onBufferOverflow,
).also { channel ->
    scopeJob.invokeOnCompletion {
        closedNormally = true        // 标记:这是 scope 结束触发的正常关闭
        channel.close()
    }
}

// 建议修改 —— onCompletion 判定
.onCompletion { cause ->
    // 仅在「非关闭触发的正常完成」时判定为僵尸契约。
    if (cause == null && !closedNormally && scopeJob.isActive) {
        throw IllegalStateException(
            "IntentTransformer completed while the contract scope is still active. " +
                "A transformer must keep its PartialChange flow open for the contract " +
                "lifetime; cancel the scope to shut the contract down instead.",
        )
    }
}
```

**成本**:一个 `@Volatile` 布尔字段。**收益**:把脆弱的间接推断变成健壮的显式信号，
未来新增关闭路径不会引入误报。

---

## P1-1. Event 防重投递 —— 将"每帧一事件"从约定升级为机制

### 问题

事件防重投递目前**完全依赖 `PartialChange.apply` 的纯度约定**:每帧要么清除旧事件、
要么替换为新事件。`eventFlow` 的 `mapNotNull { it.event }` 没有任何去重机制:

```kotlin
// 当前代码(L322–323)— 无 distinctUntilChanged / 帧序号保护
override val eventFlow: Flow<E> = snapshots.mapNotNull { it.event }
    .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000), 0)
```

若用户自定义 `apply` 返回了携带**同一事件实例**的旧快照(未清事件),或连续 `withEvent`
设置相等事件,该事件会被**重复发射**。库内置的 `updateState`/`updateWith` 保证事件只
存活一帧,但 `apply` 是用户代码,编译器无法强制。

### 风险

Toast 弹两次、导航执行两次、对话框重复弹出 —— 都是典型的"一次性副作用被重复触发"。

### 建议方案 A(最小侵入,推荐):为事件附加帧序号

在 `Snapshot` 上增加一个内部单调递增的帧序号,`eventFlow` 按序号去重。同一帧的同一事件
即使被重复发射,也只投递一次:

```kotlin
// Mvi.kt — Snapshot 增加内部帧序号(不破坏公开 API,可用 internal 字段)
class Snapshot<S : Mvi.State, E : Mvi.Event>(
    val state: S,
    val event: E?,
    @PublishedApi internal val frameId: Long = nextFrameId(),  // 单调递增
) {
    // ... updateState / withEvent / updateWith 均生成新 frameId ...
}

// ReactiveContractImpl.kt — eventFlow 按帧序号去重
override val eventFlow: Flow<E> = snapshots
    .mapNotNull { snap -> snap.event?.let { snap.frameId to it } }
    .distinctUntilChanged { old, new -> old.first == new.first }  // 同帧事件去重
    .map { it.second }
    .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000), 0)
```

**效果**:同一帧的事件无论如何只投递一次;不同帧的相等事件(新的 `withEvent`)仍正常
投递 —— 语义正确。

> 注意:`frameId` 需线程安全地单调递增(可用 `AtomicLong`)。由于 `scan` 串行执行,
> 也可由管道注入序号而非 Snapshot 自增,见方案 B。

### 建议方案 B(无 Snapshot 改动):管道侧注入序号

```kotlin
// ReactiveContractImpl.kt — snapshots 管道内为每帧编号
private val snapshots: SharedFlow<IndexedValue<Mvi.Snapshot<S, E>>> =
    intentsChannel.receiveAsFlow()
        .toPartialChange(transformer)
        .scan(Mvi.Snapshot<S, E>(initState)) { old, change -> change.apply(old) }
        // ... onCompletion / catch / flowOn / buffer 不变 ...
        .shareIn(scope, SharingStarted.Lazily, 0)
        .let { /* 编号逻辑 */ }

// 简化:eventFlow 侧用 zipWithNext 或自带计数器,按"连续相同事件引用"去重
override val eventFlow: Flow<E> = snapshots
    .mapNotNull { it.event }
    .distinctUntilChanged()   // 仅过滤【连续】相同事件;不同帧的相等事件仍可被连续相同挡住
    .shareIn(scope, SharingStarted.WhileSubscribed(5_000), 0)
```

**方案 B 的局限**:`distinctUntilChanged()` 只过滤**连续**相等事件。若两帧夹着其他
无事件帧,相同事件会再次投递(语义上可能正确,也可能是重投递)。**方案 A 的帧序号更精确**。

### 取舍

| 维度 | 方案 A(帧序号) | 方案 B(distinctUntilChanged) |
|---|---|---|
| 精确性 | ✅ 同帧去重,跨帧放行 | ⚠️ 仅连续去重 |
| API 兼容性 | 需给 Snapshot 加 internal 字段 | ✅ 无 API 改动 |
| 实现复杂度 | 中 | 低 |

**推荐方案 A**,把防重投递从"用户自觉"升级为"框架保证"。

---

## P1-2. 消除"幻满" —— 区分"队列真满"与"已关闭"的日志

### 问题

`dispatch()` 中,`trySend` 失败且 `result.isClosed` 为 false 时,直接归入 `else` 分支报
"Intent queue full"(L356–359)。但在 `SUSPEND` 溢出的有界队列上,`trySend` 失败还有
第三种可能:channel 处于 `close()` 后但 `isClosed` 尚未完全传播的过渡态 —— 此时日志
会误报"queue full",实际是"contract 正在关闭"。

```kotlin
// 当前代码(L346–360)
val result = intentsChannel.trySend(intent)
return when {
    result.isSuccess -> DispatchResult.Submitted
    !scopeJob.isActive || result.isClosed -> {
        logger.w(TAG, result.exceptionOrNull()) { "Contract unavailable, ..." }
        DispatchResult.Unavailable
    }
    else -> {
        logger.w(TAG) { "Intent queue full, ..." }   // ← 可能误报
        DispatchResult.Full
    }
}
```

### 建议

用 `result.exceptionOrNull()` 判别关闭类失败,而非仅依赖 `isClosed`:

```kotlin
// 建议修改
val result = intentsChannel.trySend(intent)
return when {
    result.isSuccess -> DispatchResult.Submitted

    // 关闭类失败:isClosed,或 trySend 的 failure cause 是 ClosedSendChannelException
    result.isClosed || result.exceptionOrNull() is ClosedSendChannelException -> {
        logger.w(TAG, result.exceptionOrNull()) {
            "Contract unavailable, intent discarded: ${intent.diagnosticName}"
        }
        DispatchResult.Unavailable
    }

    !scopeJob.isActive -> {
        logger.w(TAG) { "Contract unavailable, intent discarded: ${intent.diagnosticName}" }
        DispatchResult.Unavailable
    }

    else -> {
        logger.w(TAG) { "Intent queue full, intent discarded: ${intent.diagnosticName}" }
        DispatchResult.Full
    }
}
```

**收益**:日志更准确,便于线上排查"为什么大量 intent 被丢弃"—— 是背压真满,还是
契约已死。`DispatchResult` 语义不变(都是 `Unavailable`),仅日志与分支顺序调整。

---

## P2-1. (长期演进)将 Event 从 Snapshot 拆分为独立通道

### 背景

这是前一轮 MVI 符合性分析中识别的最大结构性争议:Event 嵌入 Snapshot,导致
"`updateState` 清除 event"成为隐性规则,并产生 `withEvent(...).updateState{}` 丢事件的
footgun。

### 取舍(为何列为 P2 而非 P1)

拆分为独立 `postSideEffect` 通道(Orbit 风格)能换来更干净的 State/Effect 边界,但
**代价是放弃帧内原子性**:`updateWith(event) { copy(...) }` 目前保证"状态变更与事件
同帧发射、不错位",拆通道后二者走两条时间线,可能错位。

对轻量库定位而言,现有帧模型是自洽的,**不建议轻易改动**。仅在未来出现以下信号时
重新评估:

- 用户频繁踩 `withEvent().updateState{}` 的坑;
- 需要事件的可靠投递保证(当前是 best-effort);
- 需要跨帧持久的事件队列。

### 若实施,参考形态

```kotlin
// 仅供演进参考,非当前建议
interface ReactiveContract<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event> {
    val stateFlow: StateFlow<S>
    val eventFlow: Flow<E>          // 独立 MutableSharedFlow(extraBufferCapacity=64)
    fun dispatch(intent: I): DispatchResult
}

// handler 内
private val _events = MutableSharedFlow<E>(extraBufferCapacity = 64)
// PartialChange 只负责 state;事件通过 handler 侧的 effectEmitter 发送
```

**当前结论:保留现有帧模型,用 P1-1 的帧序号机制兜底事件正确性即可。**

---

## 实施优先级汇总

| 编号 | 建议 | 类型 | 改动范围 | 风险 |
|---|---|---|---|---|
| P0-1 | 文档化 errorHandler 线程 | 仅 KDoc | `FatalErrorHandler.kt` | 无 |
| P0-2 | 文档化 Submitted 竞态 | 仅 KDoc | `ReactiveContractImpl.kt` | 无 |
| P0-3 | `closedNormally` 显式标记 | 代码 + KDoc | `ReactiveContractImpl.kt` | 极低 |
| P1-1 | 事件帧序号防重投递 | 代码(方案 A) | `Mvi.kt` + `ReactiveContractImpl.kt` | 低,需测 API 兼容 |
| P1-2 | 区分真满与已关闭日志 | 代码 | `ReactiveContractImpl.kt` 的 `dispatch` | 低 |
| P2-1 | Event 独立通道 | 架构演进 | 多文件 | 高,暂缓 |

**建议落地顺序**:先做 P0-1 / P0-2(纯文档,零风险),再做 P0-3 / P1-2(小代码改动,
各配一个单测),P1-1 单独一个 commit 并补充 `eventFlow` 防重投递的回归测试,P2-1 仅
作为设计备忘记录。

---

## 建议补充的回归测试(对应 P1-1 / P1-2)

```kotlin
// ReactiveContractImplTest.kt — 建议新增

@Test
fun `same-frame event is delivered exactly once`() = runTest(UnconfinedTestDispatcher()) {
    // 构造一个自定义 apply 重复返回携带同一事件的快照,断言 eventFlow 只收到一次
}

@Test
fun `dispatch to closing contract logs unavailable not queue-full`() = runTest(UnconfinedTestDispatcher()) {
    // scope 取消后、isClosed 传播前的窗口内 dispatch,断言返回 Unavailable 而非 Full
}
```
