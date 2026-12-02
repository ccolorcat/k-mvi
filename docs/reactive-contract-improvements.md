# CoreReactiveContract 改进建议

> 审查对象：`core/src/main/java/cc/colorcat/mvi/internal/ReactiveContractImpl.kt`
> 前置结论：现有四部分（`intentsChannel` / `snapshots` / `stateFlow` / `eventFlow`）核心逻辑闭环，无破坏正确性的 bug。本文档全部为**改进建议**，不包含必须修复的缺陷。

## 建议总览

| # | 改进 | 类型 | 收益 | 风险 | 工作量 |
|---|---|---|---|---|---|
| 1 | 事件通道与 snapshot 缓冲解耦 | 架构 | 消除"拥塞丢事件"；事件在收集者短暂缺席时可存活 | 事件可能先于配对 state 到达；语义变化需文档化 | 中 |
| 2 | 事件超时 / 缓冲容量可配置 | 配置 | 消除三处硬编码 | 无（新增带默认值的字段，源兼容） | 小 |
| 3 | Retry 重放非幂等风险的 handler 内重试模式 | 使用模式 | 消除非幂等 PartialChange 重复归约 | 无（不改框架） | 小 |
| 4 | 三处语义澄清 | 文档 | 防误用 | 无 | 小 |

---

## 改进 1：事件通道与 snapshot 缓冲解耦（核心建议）

### 现状问题

事件与 state 共享同一条 snapshot 管线，`DROP_OLDEST` 的 snapshot 缓存会连带丢弃其中携带的事件：

```
scan ──→ [snapshot buffer 64, DROP_OLDEST] ──→ shareIn ──┬→ stateFlow
                                                          └→ eventFlow (mapNotNull)
```

这导致两个已文档化的丢失窗口：

1. **无订阅者**：事件产生时无收集者，永不投递（replay = 0）
2. **管线拥塞**：下游慢于上游时，snapshot 连带事件被 DROP_OLDEST

state 与 event 的可靠性需求天然不同：**state 是可折叠的（旧值可被新值覆盖），事件是不可折叠的（一次性副作用）**。共用一条 `DROP_OLDEST` 缓冲是语义错配——为 state 设计的合并策略被强加给了事件。

### 改进方案

在 `scan` 之后用 `onEach` 将事件分流到专用 `Channel`，事件投递不再经过 snapshot 缓冲：

```
scan ──→ onEach { event → eventChannel } ──→ [snapshot buffer, DROP_OLDEST] ──→ shareIn ──→ stateFlow
                        │
                        └→ eventChannel(64, DROP_OLDEST) → receiveAsFlow → shareIn(WhileSubscribed) → eventFlow
```

### 完整代码

```kotlin
private const val SNAPSHOT_BUFFER_CAPACITY = 64
private const val EVENT_BUFFER_CAPACITY = 64

internal open class CoreReactiveContract<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    private val scope: CoroutineScope,
    initState: S,
    intentQueueConfig: IntentQueueConfig,
    errorHandler: FatalErrorHandler,
    transformer: IntentTransformer<I, S, E>,
) : ReactiveContract<I, S, E> {
    private val scopeJob = requireNotNull(scope.coroutineContext[Job]) {
        "CoreReactiveContract scope must contain a Job."
    }

    private val intentsChannel = Channel<I>(
        capacity = intentQueueConfig.capacity,
        onBufferOverflow = intentQueueConfig.onBufferOverflow,
    ).also { channel ->
        scopeJob.invokeOnCompletion { channel.close() }
    }

    /**
     * Dedicated delivery queue for events, decoupled from the snapshot buffer.
     *
     * - DROP_OLDEST: under sustained overload the *oldest* events (not whole snapshots)
     *   are dropped; delivery stays timely.
     * - Events produced while no collector is active are retained here (up to capacity)
     *   and delivered when the next collector arrives — unlike the current design where
     *   replay = 0 drops them permanently.
     */
    private val eventChannel = Channel<E>(
        capacity = EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    ).also { channel ->
        scopeJob.invokeOnCompletion { channel.close() }
    }

    private val snapshots: SharedFlow<Mvi.Snapshot<S, E>> = intentsChannel.receiveAsFlow()
        .toPartialChange(transformer)
        .scan(Mvi.Snapshot<S, E>(initState)) { oldSnapshot, partialChange ->
            partialChange.apply(oldSnapshot)
        }
        // Split events out BEFORE the snapshot buffer: state may be conflated
        // (DROP_OLDEST is correct for it), events get their own bounded queue.
        // trySend with DROP_OLDEST only fails on a closed channel (fatal path) —
        // the result is intentionally discarded.
        .onEach { snapshot -> snapshot.event?.let(eventChannel::trySend) }
        .onCompletion { cause ->
            if (cause == null && scopeJob.isActive) {
                throw IllegalStateException(
                    "IntentTransformer completed while the contract scope is still active. " +
                        "A transformer must keep its PartialChange flow open for the contract " +
                        "lifetime; cancel the scope to shut the contract down instead.",
                )
            }
        }
        .catch { cause ->
            if (cause is CancellationException && !scopeJob.isActive) throw cause

            intentsChannel.cancel()
            eventChannel.cancel()
            logger.e(TAG, cause) { "MVI pipeline failed." }
            errorHandler.handle(cause)
        }
        .flowOn(Dispatchers.Default)
        .buffer(capacity = SNAPSHOT_BUFFER_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        .shareIn(scope, SharingStarted.Lazily, 0)

    override val stateFlow: StateFlow<S> = snapshots.map { it.state }
        .stateIn(scope, SharingStarted.Eagerly, initState)

    // receiveAsFlow is consumed by shareIn's single internal collector; shareIn preserves
    // broadcast semantics for multiple event collectors (Activity + Fragment, etc.).
    override val eventFlow: Flow<E> = eventChannel.receiveAsFlow()
        .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000), 0)

    // dispatch() 保持不变
}
```

### 语义变化与权衡（必须写进 KDoc）

| 维度 | 现状 | 改进后 |
|---|---|---|
| 收集者短暂缺席（< 5s 宽限 + 队列容量内） | 事件**永久丢失** | 事件保留在 channel 中，收集者回归后**补投** |
| 收集者长期缺席（超出容量） | 同上 | 最旧的 64 个事件被丢弃，仍为 best-effort |
| 拥塞时的丢弃单位 | 整个 snapshot（含事件） | 仅事件队列中最旧者，state 管线不受事件拖累 |
| 事件与配对 state 的到达顺序 | 严格同帧（同一 snapshot） | 事件可能**先于**配对 state 到达（事件直通，state 仍需过 snapshot 缓冲） |
| 事件丢失的根因 | 快照合并策略的副作用 | 仅事件队列自身的容量限制 |

关键提示：

- **"先订阅后 dispatch" 的铁律放宽**：新用户最常见的失误（dispatch 在订阅之前）在队列容量内不再丢事件。这是行为变化，对依赖"事件绝不补投"的调用方是破坏性的——需在 CHANGELOG 标注。
- 若调用方需要"事件与 state 同帧"的严格顺序（罕见），应改用 `updateWith` 编码进 state 并由 UI 消费——这与现有 KDoc 的建议一致。
- 事件先于 state 到达对"toast / 导航"类副作用通常无害，但若事件处理器会读取 `stateFlow.value`，可能读到配对 state 之前的旧值。KDoc 中应明确警告。

### 备选最小方案

若不想改变事件语义，退而求其次：仅把容量参数化（见改进 2），`SNAPSHOT_BUFFER_CAPACITY` 调大可缩小（但不能消除）拥塞丢事件的窗口。这是零风险选项，但保留"收集者缺席即永久丢事件"的现状。

---

## 改进 2：消除硬编码常量，纳入 `KMvi.Configuration`

### 现状问题

`SNAPSHOT_BUFFER_CAPACITY = 64`、`5_000`（事件宽限超时）、`EVENT_BUFFER_CAPACITY`（若采纳改进 1）均为硬编码，无法按应用调优。`KMvi.configure` 已有完整的配置管道，这些参数理应同处。

### 完整代码

`KMvi.kt`：

```kotlin
data class Configuration(
    val intentQueueConfig: IntentQueueConfig = IntentQueueConfig(),
    val handleStrategy: HandleStrategy = HandleStrategy.HYBRID,
    val hybridStrategyConfig: HybridStrategyConfig = HybridStrategyConfig(),
    val retryPolicy: RetryPolicy<Mvi.Intent> = RetryPolicy { _, _, _ -> false },
    val errorHandler: FatalErrorHandler = FatalErrorHandler.Rethrow,
    val logger: Logger = Logger(),
    // 新增：管线缓冲与事件宽限配置
    val snapshotBufferCapacity: Int = DEFAULT_SNAPSHOT_BUFFER_CAPACITY,
    val eventBufferCapacity: Int = DEFAULT_EVENT_BUFFER_CAPACITY,
    val eventStopTimeoutMillis: Long = DEFAULT_EVENT_STOP_TIMEOUT_MILLIS,
) {
    init {
        require(snapshotBufferCapacity > 0) {
            "snapshotBufferCapacity must be positive, was $snapshotBufferCapacity"
        }
        require(eventBufferCapacity > 0) {
            "eventBufferCapacity must be positive, was $eventBufferCapacity"
        }
        require(eventStopTimeoutMillis >= 0) {
            "eventStopTimeoutMillis must be non-negative, was $eventStopTimeoutMillis"
        }
    }

    companion object {
        const val DEFAULT_SNAPSHOT_BUFFER_CAPACITY = 64
        const val DEFAULT_EVENT_BUFFER_CAPACITY = 64
        const val DEFAULT_EVENT_STOP_TIMEOUT_MILLIS = 5_000L
    }
}
```

`CoreReactiveContract` 构造函数相应扩展（`MviViewModels.kt` 两个 `contract(...)` 工厂在创建时从 `KMvi.config` 读取传入）：

```kotlin
internal open class CoreReactiveContract<I : Mvi.Intent, S : Mvi.State, E : Mvi.Event>(
    private val scope: CoroutineScope,
    initState: S,
    intentQueueConfig: IntentQueueConfig,
    snapshotBufferCapacity: Int,
    eventBufferCapacity: Int,
    eventStopTimeoutMillis: Long,
    errorHandler: FatalErrorHandler,
    transformer: IntentTransformer<I, S, E>,
) : ReactiveContract<I, S, E> {
    // ...
    private val eventChannel = Channel<E>(
        capacity = eventBufferCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    ).also { channel ->
        scopeJob.invokeOnCompletion { channel.close() }
    }

    override val eventFlow: Flow<E> = eventChannel.receiveAsFlow()
        .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = eventStopTimeoutMillis), 0)
    // ...
}
```

兼容性：`Configuration` 新增字段均带默认值，源码兼容；二进制兼容性会变（data class 构造函数签名变化），需随 minor 版本发布。

---

## 改进 3：Retry 重放的非幂等风险——handler 内重试模式

### 现状问题

框架的 `RetryPolicy` 挂在整个 handler Flow 上，重试从 Flow 头部重新收集：失败前已发射并**已经 `scan` 归约**的 PartialChange 会再次归约，无回滚。对 `count++` 型增量 change，重试导致重复归约。

框架侧无法安全修复（流式归约天然无事务性），正确方向是把重试点**上移进 handler Flow 内部**——在易错操作周围重试，成功后才发射 change，使每个 change 恰好发射一次。

### 推荐模式（建议作为文档范例 + sample 演示）

```kotlin
// ✅ 在 handler Flow 内部完成重试：loading 变更只发射一次，成功后才发射结果
register<Intent.Refresh> { intent ->
    flow {
        emit(Mvi.PartialChange { it.updateState { copy(loading = true) } })
        val data = retryWithBackoff(maxAttempts = 3) { repository.refresh(intent.id) }
        emit(Mvi.PartialChange { it.updateState { copy(loading = false, data = data) } })
    }
}
```

可随框架提供的通用 helper（可放 `MviExtensions.kt` 或文档示例）：

```kotlin
/**
 * Retries [block] with exponential backoff. Expected per-intent timeouts should be
 * converted before this boundary (e.g. withTimeoutOrNull) — a CancellationException
 * escaping a handler Flow while the contract scope is active is fatal by design.
 */
suspend fun <T> retryWithBackoff(
    maxAttempts: Int = 3,
    initialDelayMillis: Long = 100,
    factor: Double = 2.0,
    shouldRetry: (Throwable) -> Boolean = { it !is CancellationException },
    block: suspend () -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts must be >= 1, was $maxAttempts" }
    var delayMillis = initialDelayMillis
    repeat(maxAttempts - 1) {
        try {
            return block()
        } catch (t: Throwable) {
            if (!shouldRetry(t)) throw t
        }
        delay(delayMillis)
        delayMillis = (delayMillis * factor).toLong()
    }
    return block()
}
```

配套文档要点：

- `RetryPolicy` 的定位改写为"整个 Flow 失败后的**整体重放**，仅适用于幂等 change"；非幂等场景使用 handler 内重试。
- 若无法保证幂等，替代方案是失败重试路径发射**目标全量 state**（`copy(count = expectedValue)`）而非增量。

---

## 改进 4：三处语义澄清（纯文档）

### 4.1 `FatalErrorHandler` 的执行线程

在 `FatalErrorHandler` KDoc 补充：

```kotlin
/**
 * Invoked from the contract's processing pipeline on [kotlinx.coroutines.Dispatchers.Default].
 * Implementations that must touch the UI (dialogs, navigation) are responsible for
 * switching context themselves, e.g. `withContext(Dispatchers.Main)`.
 */
```

现状 `catch` 位于 `flowOn(Default)` 上游，handler 固定在 Default 线程执行——用户无从而知，除非读源码。

### 4.2 `eventFlow` 宽限窗口内的事件丢失

现有 KDoc 列出两个丢失 scenario，遗漏了第三个（若未采纳改进 1，则此窗口始终存在）：

```kotlin
 * 3. **Grace window consumption**: after the last event collector leaves, the
 *    WhileSubscribed(5_000) subscription stays active for 5 s. Events produced in
 *    that window are consumed by the still-active subscription with no receiver and
 *    are lost (replay = 0). The grace window preserves upstream warmth, not event
 *    delivery.
```

### 4.3 RENDEZVOUS 队列的启动窗口

`IntentQueueConfig` KDoc 补充：`Lazily` 共享的消费者由 `stateIn(Eagerly)` 协程调度后才生效；在非 immediate dispatcher 的 scope 上，构造完成到订阅生效之间 `dispatch` 可能返回 `DispatchResult.Full`（消费者未就绪）。`Main.immediate` 的 viewModelScope 不受影响。

---

## 采纳顺序建议

1. **改进 4**（纯文档）与 **改进 2**（配置化）先行——零风险，且改进 2 是改进 1 的参数管道基础。
2. **改进 1** 单独走一个 PR，配套测试：
   - 收集者缺席 ≤ 容量时事件补投（`runTest` + `advanceTimeBy` 验证宽限窗口内事件存活）
   - 事件队列超容量时 DROP_OLDEST 且不阻塞 state 管线
   - fatal 路径上 `eventChannel.cancel()` 后 `eventFlow` 终态行为
3. **改进 3** 以文档 + `login` sample 演示形式落地，不改运行时。

若采纳改进 1，CHANGELOG 需显著标注行为变化：**事件从"收集者缺席即永久丢失"变为"队列容量内补投"**。
