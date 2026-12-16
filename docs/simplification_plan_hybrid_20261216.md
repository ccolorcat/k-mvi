Status: PROPOSED（待确认，尚未修改源码）

# Hybrid 路由内部实现简化方案

- 日期：2026-12-16
- 目标文件：
  - `core/src/main/java/cc/colorcat/mvi/internal/HybridGroupRouter.kt`（228 行）
  - `core/src/main/java/cc/colorcat/mvi/internal/InternalExtensions.kt`（145 行）
  - `core/src/main/java/cc/colorcat/mvi/internal/HandlerCancellationException.kt`（39 行）
- 结论：可以简化，但空间有限。这三个文件已经承担了明确的并发/取消语义，不适合重写架构；建议做 4 项局部收敛，总计约减少 15–20 行，其中 1 项会收紧一个边界竞态下的行为，其余为等价重构。

## 约束与不变量

实施时必须保持以下行为与既有测试断言不变：

1. `sendWithReopen` 对可恢复关闭（正常关闭、取消、`ClosedSendChannelException`）最多重开一次；第二次仍关闭则抛带原始 close cause 的 `IllegalStateException`。
2. 发送路径中 `onBuffered()` 必须在发送 `try` 块之外执行，日志异常不能被误判为通道关闭并触发重发。
3. 取消优先于 close cause：`currentCoroutineContext().ensureActive()` 保留在原位置。
4. 非取消异常关闭必须传播；`GroupChannel` 的 `close` / `cancel` 分工保持不变（`cancel` 终止已挂起的发送）。
5. `finishGroup` 的关闭/移除顺序、`activeGroups.remove(tag, group)` 精确移除语义，以及四条日志的级别、文案、cause 均保持不变。
6. `HandlerCancellationException` 仍为非取消异常，以便穿过 `flatMapMerge` / `flattenMerge`；纯取消仍由 `buildGroupFlow` 还原并记为 handler 取消。
7. 不改变任何 public API，不修改 KDoc 承诺；不触碰当前工作区中其他未提交改动。

## P1（推荐，含边界行为收敛）：删除 `handle` 中的过期组预检查

`HybridGroupRouter.handle` 目前先检查 `existingGroup.isClosedForSend` 并手动移除/重开，随后 `sendWithReopen` 内部又有同一套重开逻辑，存在重复路径。

### 修改前

```kotlin
val existingGroup = activeGroups[tag]
// Reopen if this is a new tag or the previous channel was torn down.
val group = if (existingGroup == null || existingGroup.isClosedForSend) {
    if (existingGroup != null) {
        removeStaleGroup(tag, existingGroup)
    }
    openGroup(tag, emitGroup)
} else {
    existingGroup
}

group.sendWithReopen(intent, tag, emitGroup)
```

### 修改后

```kotlin
val group = activeGroups[tag] ?: openGroup(tag, emitGroup)
group.sendWithReopen(intent, tag, emitGroup)
```

### 行为说明

- 正常路径不变：新 tag 直接建组；已打开且可发送的组直接发送。
- 已关闭的可恢复组：`sendWithReopen` 首次 `trySend` 观察到关闭后，仍会调用 `removeStaleGroup` 记录同一条 WARN，并重开一次，日志与发送结果不变。
- 已关闭且带非取消异常 cause 的组：旧实现可能因预检查而静默换新组；新实现统一由 `sendWithReopen` 抛出原 close cause，与“非可恢复关闭必须传播”的 KDoc 一致。
- 仅当旧组已经关闭、且路由又在 `handle` 中观察到它时，旧实现可能额外多换一次组；新实现严格保证每个 intent 最多重开一次，与 `sendWithReopen` 的现有 KDoc 及既有单测一致。
- `GroupChannel.isClosedForSend` 随之不再被使用，可在 `InternalExtensions.kt` 中删除（见 P4）。

> 该改动只在“组关闭与下一次投递并发”的边界路径上收紧行为；若要求 100% 保持旧边界行为，可不执行 P1，同时保留 `isClosedForSend`，其余 P2/P3 仍可执行。

## P2（等价重构）：简化 `finishGroup` 的关闭分支与日志分支

### 修改前

```kotlin
if (closeCause == null || closeCause is CancellationException) {
    // close() does not abort a send that already suspended; cancel() does.
    group.cancel(closeCause as? CancellationException)
} else {
    // Non-cancellation failures cancel the routing coroutine, which aborts the send.
    group.close(closeCause)
}

// Remove only this exact registration so a concurrently opened replacement
// for the same tag is never removed.
if (!activeGroups.remove(tag, group)) return

when {
    handlerCancellation != null -> logger.w(TAG, handlerCancellation) {
        "HYBRID group ${tag.tagLabel} was cancelled and removed: " +
            "cause=${handlerCancellation.diagnosticName}. Intents already accepted by " +
            "this group (in flight or buffered) are dropped without retry; an intent " +
            "still waiting to be accepted may be retried once on the replacement group. " +
            "Convert expected timeouts inside the handler, for example with withTimeoutOrNull."
    }

    closeCause == null -> logger.d(TAG) {
        "Group flow completed normally and was removed: ${tag.tagLabel}"
    }

    closeCause is CancellationException -> logger.d(TAG) {
        "Group flow aborted during shutdown and was removed: " +
            "${tag.tagLabel}, cause=${closeCause.diagnosticName}"
    }

    else -> logger.d(TAG) {
        "Group flow failed and was removed: ${tag.tagLabel}, cause=${closeCause.diagnosticName}"
    }
}
```

### 修改后

```kotlin
when (closeCause) {
    // close() does not abort a send that already suspended; cancel() does.
    null -> group.cancel(null)
    is CancellationException -> group.cancel(closeCause)
    // Non-cancellation failures cancel the routing coroutine, which aborts the send.
    else -> group.close(closeCause)
}

// Remove only this exact registration so a concurrently opened replacement
// for the same tag is never removed.
if (!activeGroups.remove(tag, group)) return

if (handlerCancellation != null) {
    logger.w(TAG, handlerCancellation) {
        "HYBRID group ${tag.tagLabel} was cancelled and removed: " +
            "cause=${handlerCancellation.diagnosticName}. Intents already accepted by " +
            "this group (in flight or buffered) are dropped without retry; an intent " +
            "still waiting to be accepted may be retried once on the replacement group. " +
            "Convert expected timeouts inside the handler, for example with withTimeoutOrNull."
    }
    return
}

logger.d(TAG) {
    when (closeCause) {
        null -> "Group flow completed normally and was removed: ${tag.tagLabel}"
        is CancellationException -> "Group flow aborted during shutdown and was removed: " +
            "${tag.tagLabel}, cause=${closeCause.diagnosticName}"
        else -> "Group flow failed and was removed: " +
            "${tag.tagLabel}, cause=${closeCause.diagnosticName}"
    }
}
```

### 行为说明

- 去掉 `as? CancellationException` 强制转换，`when` 同时完成空值/取消/异常三分支判定。
- WARN 路径提前返回，DEBUG 只保留一次 `logger.d` 调用；四条日志的级别、文案、cause 与懒求值方式不变。

## P3（等价重构）：收敛 `unwrapHandlerCancellation` 实现

`HandlerCancellationException.kt` 整体已接近最小实现，只把单行分支改成表达式：

### 修改前

```kotlin
internal fun Throwable.unwrapHandlerCancellation(): Throwable {
    return if (this is HandlerCancellationException) cancellation else this
}
```

### 修改后

```kotlin
internal fun Throwable.unwrapHandlerCancellation(): Throwable =
    (this as? HandlerCancellationException)?.cancellation ?: this
```

`nonCancellationCauseOrNull` 的循环保持不动：它需要处理任意长度的取消 cause 链，现有写法最直接，也不引入额外分配。`HandlerCancellationException` 继续作为非取消异常包装 `CancellationException`，并保留 `cancellation` 属性供 `buildGroupFlow`、`IntentHandlers` 和测试使用。

## P4（依赖 P1）：删除 `GroupChannel.isClosedForSend`

在 `InternalExtensions.kt` 中删除：

```kotlin
val isClosedForSend: Boolean
    get() = channel.isClosedForSend
```

P1 之后该属性没有任何生产代码或测试引用。`GroupChannel` 的 `close` / `cancel` / 诊断方法保留，避免调用方直接操作底层 channel 时丢失语义边界。

## 可选的 P5（按需）：简化 `buildGroupFlow` 中的 catch 分支

如果希望再减少两行，可将：

```kotlin
val cancellation = when {
    cause is HandlerCancellationException -> cause.cancellation
    cause is CancellationException && currentCoroutineContext().isActive -> cause
    else -> throw cause
}
handlerCancellation = cancellation
throw cancellation
```

改为：

```kotlin
val cancellation = when (cause) {
    is HandlerCancellationException -> cause.cancellation
    is CancellationException -> cause.takeIf { currentCoroutineContext().isActive }
    else -> null
} ?: throw cause
handlerCancellation = cancellation
throw cancellation
```

语义等价（仅对 `CancellationException` 判断 `isActive`，与原逻辑一致）。该项收益较小，可作为可选项；建议默认包含以保持 catch 分支紧凑。

## 不建议的改动

- 不把 `sendWithReopen` 改写成 `runCatching` 或单一表达式：会破坏 `onBuffered()` 在发送 `try` 块外的约束，或误吞日志异常、取消与 close cause 的优先级。
- 不合并 `FillMonitor` 与 `GroupChannel`：会混合“通道生命周期”和“诊断状态”，行数收益有限且可读性下降。
- 不删除 `GroupChannel.close` / `cancel` 包装方法：它们明确表达了“不中断已挂起发送”和“中断已挂起发送”的关键差异。
- 不删除 `sendWithReopen` 的 `internal` 可见性：`HybridGroupRouterTest` 直接针对重试、取消优先、日志异常等边界做单元测试，保留可测性。
- 不把 `HandlerCancellationException.kt` 并入其他文件：文件按主类型命名符合仓库约定，且当前仅 39 行。
- 不批量压缩 KDoc：这些注释记录了竞态、近似诊断和取消丢弃语义，属于维护约束，不建议为减少行数删减。

## 影响面与验证

- 预计改动：`HybridGroupRouter.kt` 约减少 15–18 行，`InternalExtensions.kt` 减少 4 行，`HandlerCancellationException.kt` 减少 1 行；无 public API 变化。
- 现有测试应全部通过：

```bash
./gradlew :core:test
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.HybridGroupRouterTest"
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.InternalExtensionsTest"
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.IntentHandlersTest"
./gradlew :core:testDebugUnitTest --tests "cc.colorcat.mvi.internal.ReactiveContractImplTest"
```

- 建议为 P1 的边界收敛补一条回归测试（需额外修改 `HybridGroupRouterTest.kt`，如不希望改动测试文件也可省略）：
  - 场景：`groupHandle` 中旧组已关闭且替换组在接收前也关闭。
  - 断言：抛出 `IllegalStateException`（消息包含 `completed before accepting intent`），且只重开一次。
- 实现后检查目标文件行宽不超过 120，保持 4 空格缩进、trailing comma 与现有风格一致。

## 待确认

1. 是否按推荐执行 P1–P4 + P5？
2. 是否接受 P1 的边界语义收紧（每个 intent 最多重开一次、非可恢复 close cause 立即传播）？若不接受，则保留 P2 + P3，其余不改。
3. 是否允许在 `HybridGroupRouterTest.kt` 增加上述回归测试？
