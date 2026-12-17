Status: PROPOSED（待确认，尚未修改任何源码）

# 分组路由内部实现优化方案（可读性 / 职责 / 冗余）

- 日期：2026-12-16
- 目标文件：
  - `core/src/main/java/cc/colorcat/mvi/internal/HybridGroupRouter.kt`（228 行）
  - `core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt`（145 行）
  - `core/src/main/java/cc/colorcat/mvi/internal/HandlerCancellationException.kt`（39 行）
- 结论：可以优化。本次重点是**把"发送 / 重开 / 组生命周期 / 诊断 / 取消归一化"五类职责各自收敛到一处**，并去掉重复的判定分支；行数预计基本持平或略减（不是本次目标），可读性与职责边界是主要收益。
- 说明：`docs/simplification_plan_hybrid_20261216.md`（已删除）曾提出 P1–P5，其中 P2/P3/P5 与本方案 A5/C1/A6 结论一致；本方案在此基础上补充了"发送职责下沉到 `GroupChannel`"（A2）与"文件组织"（O1）两项，并重新评估了 P1（现 A4）的行为影响。

---

## 1. 现状问题诊断

### 1.1 `HybridGroupRouter.kt`

| 位置 | 问题 |
|---|---|
| `handle` (30–63) | 一个 `flow {}` 里同时做了 4 件事：建 `emitGroup`、逐 intent 选组/重开、上游失败日志、结束清理。逐 intent 的路由逻辑内联在 `collect` 中，`handle` 的主干被淹没。 |
| `handle` (36–46) vs `sendWithReopen` (73–124) | **重开逻辑有两套**：预检查 `isClosedForSend` → `removeStaleGroup` + `openGroup`，`sendWithReopen` 内部失败后又有一次同样的 `removeStaleGroup` + `openGroup`。同一语义两条路径，且预检查会让"每个 intent 最多重开一次"的 KDoc 承诺在竞态下不成立。 |
| `sendWithReopen` (73–124) | ① 用 `var accepted` / `var closeCause` 两个可变标志表达"发送结果"，读者必须在脑中重建状态机；② 作为**成员扩展函数**挂在 `GroupChannel` 上，同时内部又用 `var group = this` 遮蔽接收者，"谁在发送"不清楚；③ `retried` 标志 + `while(true)` 表达"最多两次尝试"；④ 通道底层操作（`trySend` / `onFull` / `send` / `onBuffered`）与重开策略混在一个方法里，而 `GroupChannel` 本来就负责"通道 + 诊断"。 |
| `finishGroup` (159–202) | 关闭分支用 `if/else` + `as?` 强转，日志分支又用 `when`，同一个 `closeCause` 被判定两次；"终止通道 / 注销注册 / 记录日志"三步挤在一起。 |
| `buildGroupFlow` (138–157) | `catch` 里的 `when` 表达式承担"识别活跃期 handler 取消"这一独立语义，且与 `HandlerCancellationException.kt` 中 `unwrapHandlerCancellation()` 各自写了一遍 `is HandlerCancellationException -> cancellation`。 |
| 参数 `emit: suspend (Flow<R>) -> Unit` | 在 4 个方法签名中重复出现，无名字，读者需要逐处确认它是同一个"向外层发射组 Flow"的回调。 |

### 1.2 `InternalExtensions.kt`

| 位置 | 问题 |
|---|---|
| 文件名 | 已不含任何对外扩展函数（只有 `groupHandle` 和两个私有 `Int` 扩展），主体是 `GroupChannel` + `FillMonitor`；文件名与主类型不符（仓库约定"文件以主类/接口命名"），`groupHandle` 的大段路由语义 KDoc 也与路由实现分处两个文件。 |
| `GroupChannel` (83–112) | 只提供 `onBuffered/onFull/onConsumed` 三个"诊断回调"，**不提供发送能力**，导致 router 必须直接操作 `group.channel` 并自行编排"trySend → 满则告警 → 挂起 send → 成功后记账"的顺序；诊断与发送的耦合点散落在 router 里。 |
| `GroupChannel.isClosedForSend` (86–87) | 仅被 `handle` 的预检查使用（见 A4），是重复重开路径的产物。 |
| `FillMonitor` (32–77) | `onBuffered` / `onFull` 各自重复 `if (flag.compareAndSet(false, true)) logger.w(TAG) { ... }` 模板；`onBuffered`/`onFull`/`onConsumed` 委托给可空 monitor，返回类型被推断为 `Unit?`。 |

### 1.3 `HandlerCancellationException.kt`

| 位置 | 问题 |
|---|---|
| `unwrapHandlerCancellation` (37–39) | 与 `HybridGroupRouter.buildGroupFlow` 各自实现一次"取出被包装的取消"；函数体用 `if/else` 而非表达式。 |
| 文件整体 | 已接近最小实现；`nonCancellationCauseOrNull` 的 `while` 循环是最直接的写法，不建议改。 |

---

## 2. 约束与不变量（实施时必须保持）

1. **日志级别、文案、cause 完全不变**（多处被测试断言）：
   - `"groupHandle failed, upstream will be cancelled"`（ERROR）
   - `"active groups reached N"` / `"threshold=N"` / `"openedTag=tag(type=..., hash=...)"`
   - `"HYBRID group ... channel at X/Y (>=80%)"`、`"... is FULL at trySend (capacity=N)"`、`"ALL groups will be blocked"`
   - `"HYBRID group ... was cancelled and removed"` / `"dropped without retry"` / `"may be retried once"`
   - `"Group flow completed normally / aborted during shutdown / failed and was removed"`
   - `"Stale channel detected for group ..., reopening."`
   - `"Group handler for tag ... completed before accepting intent"`（`IllegalStateException`，cause 为 close cause）
2. **发送路径顺序不变**：`trySend` → 失败且未关闭则 `onFull()` → 挂起 `send`；成功后 `onBuffered()` **必须在发送的 `try` 之外**（自定义 Logger 抛异常不能被当成通道关闭，更不能触发重发）；`onFull()` 同样在 `try` 之外。
3. **取消优先**：`currentCoroutineContext().ensureActive()` 仍在"判定 close cause 是否可恢复"之前。
4. **可恢复关闭最多重开一次**：正常关闭 / 取消 / `ClosedSendChannelException` 可重开；非可恢复 close cause 立即原样抛出；替换组在接收前再次可恢复关闭 → 抛 `IllegalStateException`。
5. **`finishGroup` 语义不变**：先终止通道（`null`/取消 → `cancel`，其他 → `close`），再 `activeGroups.remove(tag, group)` 精确移除；已被替换的注册不得被误删；`handlerCancellation != null` 时只打 WARN，其余打 DEBUG。
6. **取消归一化不变**：`HandlerCancellationException` 仍是非取消异常（可穿过 `flatMapMerge` / `flattenMerge`）；纯取消在收集协程仍活跃时由 `buildGroupFlow` 还原并记为 handler 取消；`nonCancellationCauseOrNull` 行为不变。
7. **不改动任何 public API**、不修改 KDoc 对外承诺、不批量压缩 KDoc（竞态/近似诊断/丢弃语义是维护约束）。
8. 编码规范：4 空格缩进、≤120 列、trailing comma、LF。

---

## 3. 方案总览

| 编号 | 内容 | 类型 | 行为影响 | 需改测试 |
|---|---|---|---|---|
| A1 | `handle` 拆出 `route(intent, emit)` 与 `closeAllGroups(cause)` | 等价重构 | 无 | 否 |
| A2 | 发送职责下沉：`GroupChannel.deliver(intent): Delivery` | 职责收敛 | 无 | 否 |
| A3 | `sendWithReopen` 改为普通成员函数 + 显式"最多两次尝试" | 等价重构 | 无 | 是（7 处调用） |
| A4 | 删除 `handle` 中的过期组预检查（**可选**） | 行为收紧 | 有（见 A4） | 否（建议补 1 条回归） |
| A5 | `finishGroup` 拆为 `terminate` / 注销 / `logGroupRemoval`，`when` 化 | 等价重构 | 无 | 否 |
| A6 | `catch` 中的"活跃期 handler 取消"提取为命名函数 | 等价重构 | 无 | 否 |
| A7 | `private typealias GroupEmitter<R>` | 可读性 | 无 | 否 |
| B1 | `FillMonitor` 提取 `warnOnce(flag) { ... }` | 去重 | 无 | 否 |
| B2 | `GroupChannel` 诊断方法显式 `: Unit`；monitor 容量判定命名化 | 可读性 | 无 | 否 |
| B3 | 删除 `GroupChannel.isClosedForSend`（依赖 A4） | 去重 | 无 | 否 |
| C1 | 新增 `Throwable.handlerCancellation`，`unwrapHandlerCancellation` 与 `buildGroupFlow` 共用 | 去重 | 无 | 否 |
| O1 | **可选**：`InternalExtensions.kt` → `GroupChannel.kt`，`groupHandle` 移入 `HybridGroupRouter.kt` | 文件组织 | 无 | 否（测试文件名可选择同步） |
| O2 | **可选**：`defaultBufferedChannelCapacity` 与 `resolveBufferedChannelCapacity` 归并 | 文件组织 | 无 | 否 |

推荐执行：**A1 + A2 + A3 + A5 + A6 + A7 + B1 + B2 + C1**（全部等价，零行为变化）。
需单独确认：**A4（+B3）**、**O1**、**O2**。

---

## 4. 详细方案

### A1 `handle`：主干只保留"路由 + 失败日志 + 结束清理"

```kotlin
fun handle(intentFlow: Flow<I>): Flow<Flow<R>> = flow {
    val emitGroup: GroupEmitter<R> = { emit(it) }
    var failure: Throwable? = null
    try {
        intentFlow.collect { route(it, emitGroup) }
    } catch (t: Throwable) {
        // Propagate the upstream cause so inner flows terminate instead of completing silently.
        failure = t
        if (t !is CancellationException) {
            logger.e(TAG, t) { "groupHandle failed, upstream will be cancelled" }
        }
        throw t
    } finally {
        closeAllGroups(failure)
    }
}

private suspend fun route(intent: I, emit: GroupEmitter<R>) {
    val tag = tagSelector(intent)
    val group = activeGroups[tag] ?: openGroup(tag, emit)
    sendWithReopen(group, intent, tag, emit)
}

private fun closeAllGroups(cause: Throwable?) {
    val groups = activeGroups.values.toList()
    activeGroups.clear()
    groups.forEach { it.close(cause) }
}
```

- 行为等价：清理顺序（快照 → clear → 逐个 close）不变。
- 若**不**执行 A4，`route` 保留现有预检查分支（见 A4 说明）。

### A2 发送职责下沉到 `GroupChannel`（核心改动）

`GroupChannel` 增加一个"投递"方法，把"trySend → 满则告警 → 挂起 send → 成功后记账"的顺序与诊断点收进通道自身；router 不再直接触碰 `channel` 做发送。

`InternalExtensions.kt`（或 O1 后的 `GroupChannel.kt`）新增：

```kotlin
/** Outcome of [GroupChannel.deliver]. */
internal sealed interface Delivery {
    /** The intent was accepted by the channel. */
    object Accepted : Delivery

    /** The channel refused the intent; [cause] is the close cause, or null for a normal close. */
    class Refused(val cause: Throwable?) : Delivery
}

internal class GroupChannel<I>(tag: Any, capacity: Int) {
    val channel = Channel<I>(capacity)
    // ... fillMonitor / onFull / onBuffered / onConsumed / close / cancel 不变

    /**
     * Offers [intent] to this group.
     *
     * Tries a non-blocking send first so a full channel can be diagnosed before suspending, then
     * falls back to a suspending send. Diagnostics run outside the send `try` on purpose: a custom
     * logger that throws must never be mistaken for a channel close and must never cause an
     * already delivered intent to be resent.
     */
    suspend fun deliver(intent: I): Delivery {
        val result = channel.trySend(intent)
        when {
            result.isSuccess -> Unit
            result.isClosed -> return Delivery.Refused(result.exceptionOrNull())
            else -> {
                onFull()
                val failure = try {
                    channel.send(intent)
                    null
                } catch (t: Throwable) {
                    t
                }
                if (failure != null) return Delivery.Refused(failure)
            }
        }
        onBuffered()
        return Delivery.Accepted
    }
}
```

- `onFull()` / `onBuffered()` 均在 `try` 之外 → 满足不变量 2。
- `trySend` 的 `isSuccess` / `isClosed` / 其他（满）三分支与现状完全一致；`exceptionOrNull()` 为 null（正常关闭）时仍按"可恢复"处理。
- `channel` 保持可见（`buildGroupFlow` 的 `consumeAsFlow()` 与现有测试直接使用），**不**改为私有。

### A3 `sendWithReopen`：普通成员函数 + 显式两次尝试

```kotlin
private companion object {
    /** The original group plus at most one replacement. */
    const val MAX_DELIVERY_ATTEMPTS = 2
}

/**
 * Sends [intent] to [group], reopening it once when the original channel closed recoverably
 * (normal completion or cancellation). ... (保留原 KDoc)
 */
internal suspend fun sendWithReopen(
    group: GroupChannel<I>,
    intent: I,
    tag: Any,
    emit: GroupEmitter<R>,
) {
    var current = group
    for (attempt in 1..MAX_DELIVERY_ATTEMPTS) {
        val delivery = current.deliver(intent)
        if (delivery is Delivery.Accepted) return
        val cause = (delivery as Delivery.Refused).cause

        // Cancellation must win over a close cause when both race.
        currentCoroutineContext().ensureActive()
        if (cause != null && !cause.isRecoverableCloseCause()) throw cause
        if (attempt == MAX_DELIVERY_ATTEMPTS) {
            throw IllegalStateException(
                "Group handler for tag ${tag.tagLabel} completed before accepting intent",
                cause,
            )
        }
        removeStaleGroup(tag, current)
        current = openGroup(tag, emit)
    }
}
```

- 去掉 `var accepted` / `var closeCause` / `retried` / `while(true)` 与"接收者 + 遮蔽变量"组合；`for (attempt in 1..2)` 直接表达"最多重开一次"。
- 判定顺序不变：`ensureActive` → 非可恢复 cause 抛出 → 末次尝试抛 `IllegalStateException` → 否则 `removeStaleGroup` + `openGroup`。
- **签名变化**：`GroupChannel<I>.sendWithReopen(intent, tag, emit)` → `sendWithReopen(group, intent, tag, emit)`。`HybridGroupRouterTest` 中 7 处 `with(router) { group.sendWithReopen(...) }` 需机械改为 `router.sendWithReopen(group, ...)`（仅测试文件，不影响生产行为）。
- 若希望**零测试改动**，可保留成员扩展形式（仅内部实现改为 A2 的 `deliver` + 两次尝试循环），收益略低于本项。

### A4 删除 `handle` 中的过期组预检查（**可选，行为收紧**）

```kotlin
// 修改前（route/handle 内）
val existingGroup = activeGroups[tag]
val group = if (existingGroup == null || existingGroup.isClosedForSend) {
    if (existingGroup != null) removeStaleGroup(tag, existingGroup)
    openGroup(tag, emitGroup)
} else {
    existingGroup
}
group.sendWithReopen(intent, tag, emitGroup)

// 修改后
val group = activeGroups[tag] ?: openGroup(tag, emit)
sendWithReopen(group, intent, tag, emit)
```

行为差异（仅发生在"组已完成但尚未从 `activeGroups` 注销"的竞态窗口）：

| 场景 | 现状 | 改动后 |
|---|---|---|
| 旧组正常关闭 / 被取消 | 预检查重开一次；若 `sendWithReopen` 又观察到关闭，可能**再**重开一次 | 严格最多重开一次（与 KDoc 一致） |
| 旧组以非取消异常关闭 | 预检查**静默换新组**，失败被吞掉 | `sendWithReopen` 原样抛出 close cause（与"非可恢复关闭必须传播"的 KDoc 一致） |
| 新 tag / 活跃组 | 不变 | 不变 |

- 现有测试不会失败（`HybridGroupRouterTest` 直接调用 `sendWithReopen`，不经过预检查）。
- 建议补 1 条回归：`groupHandle` 中旧组已关闭且替换组在接收前也关闭 → 断言抛 `IllegalStateException`（消息含 `completed before accepting intent`）且只重开一次。
- **若要求 100% 保持现有边界行为，请跳过 A4（并保留 B3）**，其余项不受影响。

### A5 `finishGroup`：三步各归其位

```kotlin
private fun finishGroup(
    tag: Any,
    group: GroupChannel<I>,
    closeCause: Throwable?,
    handlerCancellation: CancellationException?,
) {
    terminate(group, closeCause)
    // Remove only this exact registration so a concurrently opened replacement
    // for the same tag is never removed.
    if (!activeGroups.remove(tag, group)) return
    logGroupRemoval(tag, closeCause, handlerCancellation)
}

/** The group can no longer accept intents once its handler Flow completes. */
private fun terminate(group: GroupChannel<I>, closeCause: Throwable?) {
    when (closeCause) {
        // close() does not abort a send that already suspended; cancel() does.
        null -> group.cancel(null)
        is CancellationException -> group.cancel(closeCause)
        // Non-cancellation failures cancel the routing coroutine, which aborts the send.
        else -> group.close(closeCause)
    }
}

private fun logGroupRemoval(
    tag: Any,
    closeCause: Throwable?,
    handlerCancellation: CancellationException?,
) {
    if (handlerCancellation != null) {
        logger.w(TAG, handlerCancellation) { /* 文案不变 */ }
        return
    }
    logger.d(TAG) {
        when (closeCause) {
            null -> "Group flow completed normally and was removed: ${tag.tagLabel}"
            is CancellationException -> "Group flow aborted during shutdown and was removed: " +
                "${tag.tagLabel}, cause=${closeCause.diagnosticName}"
            else -> "Group flow failed and was removed: ${tag.tagLabel}, cause=${closeCause.diagnosticName}"
        }
    }
}
```

- 去掉 `as? CancellationException` 强转；DEBUG 由 3 次 `logger.d` 调用收敛为 1 次（文案、级别、懒求值不变）。
- 关闭/移除顺序与"精确移除"语义不变。

### A6 `buildGroupFlow`：命名"活跃期 handler 取消"

```kotlin
private fun buildGroupFlow(tag: Any, group: GroupChannel<I>): Flow<R> {
    var handlerCancellation: CancellationException? = null
    return group.channel.consumeAsFlow()
        .onEach { group.onConsumed() }
        .handler(tag)
        .catch { cause ->
            // A handler cancellation that escaped while the collecting coroutine was active
            // must survive merge operators; restore it for the group cleanup below.
            val cancellation = cause.activeHandlerCancellation() ?: throw cause
            handlerCancellation = cancellation
            throw cancellation
        }
        .onCompletion { closeCause -> finishGroup(tag, group, closeCause, handlerCancellation) }
}

/** The handler cancellation this failure represents, or null when it is not one. */
private suspend fun Throwable.activeHandlerCancellation(): CancellationException? = when {
    // C1: HandlerCancellationException 包装的取消
    this.handlerCancellation != null -> this.handlerCancellation
    this is CancellationException && currentCoroutineContext().isActive -> this
    else -> null
}
```

### A7 `GroupEmitter` 类型别名

```kotlin
private typealias GroupEmitter<R> = suspend (Flow<R>) -> Unit
```

用于 `route` / `openGroup` / `sendWithReopen` / `buildGroupFlow` 的参数，替换 4 处裸函数类型。

### B1 `FillMonitor`：提取 `warnOnce`

```kotlin
private fun warnOnce(warned: AtomicBoolean, message: () -> String) {
    if (warned.compareAndSet(false, true)) logger.w(TAG, message)
}

fun onBuffered() {
    val current = depth.incrementAndGet()
    if (current >= warnAt) warnOnce(nearFullWarned) { /* 文案不变 */ }
}

fun onFull() = warnOnce(fullWarned) { /* 文案不变 */ }
```

- 懒求值不变：message lambda 只在真正告警时构造，且仍交给 `logger.w` 延迟求值。
- `onConsumed` 的 rearm 逻辑（两个 flag 同时复位）不变。

### B2 `GroupChannel`：诊断方法显式返回类型 + 容量判定命名化

```kotlin
private val monitoredCapacity: Int? = when (capacity) {
    Channel.BUFFERED -> defaultBufferedChannelCapacity
    in 1 until Channel.UNLIMITED -> capacity
    // UNLIMITED / RENDEZVOUS / CONFLATED / non-positive: no monitor
    else -> null
}
private val fillMonitor = monitoredCapacity?.let { FillMonitor(tag, it) }

fun onBuffered(): Unit = fillMonitor?.onBuffered() ?: Unit
fun onFull(): Unit = fillMonitor?.onFull() ?: Unit
fun onConsumed(): Unit = fillMonitor?.onConsumed() ?: Unit
```

（若不采用 `?: Unit`，也可写成块体 `fun onBuffered() { fillMonitor?.onBuffered() }`，效果相同。）

### B3 删除 `GroupChannel.isClosedForSend`

仅在执行 A4 后删除；A4 不执行则保留。

### C1 `HandlerCancellationException.kt`：统一"取出被包装的取消"

```kotlin
/** The handler cancellation wrapped by this throwable, or null when it is not one. */
internal val Throwable.handlerCancellation: CancellationException?
    get() = (this as? HandlerCancellationException)?.cancellation

internal fun Throwable.unwrapHandlerCancellation(): Throwable = handlerCancellation ?: this
```

- `HybridGroupRouter.activeHandlerCancellation()`（A6）与 `ReactiveContractImpl` 的 `cause.unwrapHandlerCancellation()` 共用同一处解包知识。
- `nonCancellationCauseOrNull` 保持现有 `while` 循环不动（任意长度取消链、无额外分配）。

### O1（可选）文件组织

- `InternalExtensions.kt` → `GroupChannel.kt`：内容为 `GroupChannel` + `Delivery` + 私有 `FillMonitor` + 容量/百分比工具，符合"文件以主类型命名"的约定。
- `groupHandle`（含其大段路由语义 KDoc）移入 `HybridGroupRouter.kt`：路由入口与路由实现同文件；`IntentTransformers` 的调用点不变（同一 package）。
- 测试 `InternalExtensionsTest.kt` 覆盖 `groupHandle` + `diagnosticName` + `resolveBufferedChannelCapacity`，可选择一并改名为 `GroupRoutingTest.kt`；**也可保持原名以限制改动面**。

### O2（可选）容量解析归并

`defaultBufferedChannelCapacity`（`InternalExtensions.kt` 顶层 `val`）与 `resolveBufferedChannelCapacity`（`InternalUtils.kt`）合并到同一文件，二者注释互相引用即可；收益很小，可不做。

---

## 5. 明确不做的事

- 不把 `sendWithReopen` 改写为 `runCatching` / 单一表达式（会破坏"诊断在发送 `try` 之外"的约束，或误吞取消与 close cause 的优先级）。
- 不合并 `FillMonitor` 与 `GroupChannel`（会混合"通道生命周期"与"诊断状态"）。
- 不删除 `GroupChannel.close` / `cancel` 包装（它们明确表达"是否中断已挂起发送"的关键差异）。
- 不把 `GroupChannel.channel` 改为私有（`buildGroupFlow` 与现有测试依赖它）。
- 不把 `nonCancellationCauseOrNull` 改写为 `generateSequence`（可读性与分配都不占优）。
- 不合并 `HandlerCancellationException.kt` 到其他文件；不批量压缩 KDoc。
- 不引入新的抽象层（如 `GroupRegistry` 类）包装 `activeGroups` + 阈值状态：收益不足以抵消间接层。

---

## 6. 影响面与验证

- 生产代码改动：`HybridGroupRouter.kt`（A1/A3/A5/A6/A7）、`InternalExtensions.kt`（A2/B1/B2/B3）、`HandlerCancellationException.kt`（C1）；**无 public API 变化，无日志文案变化**。
- 测试改动：仅当执行 A3 时，`HybridGroupRouterTest.kt` 7 处 `sendWithReopen` 调用改为普通成员调用；A4 建议新增 1 条回归测试。
- 验证步骤：

```bash
# 0. 改动前先跑基线
./gradlew :core:test

# 1. 改动后全量
./gradlew :core:test

# 2. 重点回归
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.HybridGroupRouterTest"
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.InternalExtensionsTest"
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.IntentHandlersTest"
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.ReactiveContractImplTest"
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.PipelineFailureSemanticsTest"

# 3. 编译期检查
./gradlew :core:assemble
```

- 实施后自查：目标文件 ≤120 列、4 空格缩进、trailing comma、无未使用 import/成员（A4 后 `isClosedForSend` 必须已删除，否则 lint 会提示）。

---

## 7. 待确认

1. 是否按推荐执行等价项 **A1 + A2 + A3 + A5 + A6 + A7 + B1 + B2 + C1**？
2. **A3** 是否接受把 `sendWithReopen` 从成员扩展改为普通成员函数（需同步修改 `HybridGroupRouterTest` 7 处调用）？若不接受，则保留成员扩展形式，仅做 A2 的内部重构。
3. **A4（+B3）** 是否执行？执行即接受"每个 intent 最多重开一次 + 非可恢复 close cause 立即传播"的边界收紧，并新增 1 条回归测试；若不接受则跳过 A4/B3，其余项不受影响。
4. **O1 / O2**（文件重命名与 `groupHandle` 迁移）是否执行？是否同步重命名 `InternalExtensionsTest.kt`？
