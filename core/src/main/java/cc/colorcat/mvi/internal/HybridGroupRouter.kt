package cc.colorcat.mvi.internal

import cc.colorcat.mvi.HybridStrategyConfig
import cc.colorcat.mvi.Mvi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns one routing session for [groupHandle]: active group channels, per-tag handler flows,
 * diagnostics, and cleanup when routing ends.
 */
internal class HybridGroupRouter<I : Mvi.Intent, R>(
    private val config: HybridStrategyConfig,
    private val tagSelector: (I) -> Any,
    private val handler: Flow<I>.(tag: Any) -> Flow<R>,
) {
    private val activeGroups = ConcurrentHashMap<Any, GroupChannel<I>>()
    private val groupCountMonitor = GroupCountMonitor(config.groupCountWarningThreshold)

    fun handle(intentFlow: Flow<I>): Flow<Flow<R>> = flow {
        val emitGroup: suspend (Flow<R>) -> Unit = { emit(it) }
        var cause: Throwable? = null
        try {
            intentFlow.collect { intent -> route(intent, emitGroup) }
        } catch (t: Throwable) {
            cause = t
            if (t !is CancellationException) {
                logger.e(TAG, t) { "groupHandle failed, upstream will be cancelled" }
            }
            throw t
        } finally {
            // Propagate the upstream cause so inner flows terminate instead of completing silently.
            closeAllGroups(cause)
        }
    }

    private suspend fun route(intent: I, emit: suspend (Flow<R>) -> Unit) {
        val tag = tagSelector(intent)
        val existingGroup = activeGroups[tag]
        // Reopen if this is a new tag or the previous channel was torn down.
        val group = if (existingGroup == null || existingGroup.isClosedForSend) {
            if (existingGroup != null) {
                removeStaleGroup(tag, existingGroup)
            }
            openGroup(tag, emit)
        } else {
            existingGroup
        }

        group.sendWithReopen(intent, tag, emit)
    }

    private fun closeAllGroups(cause: Throwable?) {
        val groups = activeGroups.values.toList()
        activeGroups.clear()
        groups.forEach { it.close(cause) }
    }

    /**
     * Sends [intent] to a group, reopening it once when the original channel closed recoverably
     * (normal completion or cancellation). A send already suspended on the old channel is aborted
     * by cancellation, so this path also covers a group that completes while routing is blocked on
     * send.
     *
     * Non-recoverable close causes are propagated. When the replacement channel also closes
     * recoverably before accepting the intent, the send fails with an [IllegalStateException]
     * carrying the close cause, preventing an unbounded retry loop.
     */
    internal suspend fun GroupChannel<I>.sendWithReopen(
        intent: I,
        tag: Any,
        emit: suspend (Flow<R>) -> Unit,
    ) {
        var group = this
        var retried = false

        while (true) {
            when (val outcome = group.attemptSend(intent)) {
                SendOutcome.Accepted -> {
                    // Keep this outside attemptSend: a monitoring/logging failure must not be
                    // mistaken for a channel close and must never resend an already delivered intent.
                    group.onBuffered()
                    return
                }

                is SendOutcome.Closed -> {
                    // Cancellation must win over a close cause when both race.
                    currentCoroutineContext().ensureActive()
                    val closeCause = outcome.cause
                    if (closeCause != null && !closeCause.isRecoverableCloseCause()) throw closeCause
                    if (retried) {
                        throw IllegalStateException(
                            "Group handler for tag ${tag.tagLabel} completed before accepting intent",
                            closeCause,
                        )
                    }
                    retried = true
                    removeStaleGroup(tag, group)
                    group = openGroup(tag, emit)
                }
            }
        }
    }

    /**
     * Tries a non-blocking send first so a full channel can be diagnosed before suspending.
     */
    private suspend fun GroupChannel<I>.attemptSend(intent: I): SendOutcome {
        val result = channel.trySend(intent)
        if (result.isSuccess) return SendOutcome.Accepted
        if (result.isClosed) return SendOutcome.Closed(result.exceptionOrNull())

        onFull()
        return try {
            channel.send(intent)
            SendOutcome.Accepted
        } catch (t: Throwable) {
            SendOutcome.Closed(t)
        }
    }

    private sealed interface SendOutcome {
        data object Accepted : SendOutcome
        data class Closed(val cause: Throwable?) : SendOutcome
    }

    /**
     * Whether closing the group channel represents recoverable group completion rather than
     * failure.
     */
    private fun Throwable?.isRecoverableCloseCause(): Boolean {
        return this == null || this is CancellationException || this is ClosedSendChannelException
    }

    private suspend fun openGroup(tag: Any, emit: suspend (Flow<R>) -> Unit): GroupChannel<I> {
        val group = GroupChannel<I>(tag, config.groupChannelCapacity)
        activeGroups[tag] = group
        emit(buildGroupFlow(tag, group))
        groupCountMonitor.onGroupOpened(tag, activeGroups.size)
        return group
    }

    private fun buildGroupFlow(tag: Any, group: GroupChannel<I>): Flow<R> {
        var handlerCancellation: CancellationException? = null
        return group.channel.consumeAsFlow()
            .onEach { group.onConsumed() }
            .handler(tag)
            .catch { cause ->
                // A handler cancellation that escaped while the collecting coroutine was active
                // must survive merge operators; restore it for the group cleanup below.
                val cancellation = normalizeEscapedCancellation(cause)
                handlerCancellation = cancellation
                throw cancellation
            }
            .onCompletion { closeCause ->
                finishGroup(tag, group, closeCause, handlerCancellation)
            }
    }

    private suspend fun normalizeEscapedCancellation(cause: Throwable): CancellationException {
        return when {
            cause is HandlerCancellationException -> cause.cancellation
            cause is CancellationException && currentCoroutineContext().isActive -> cause
            else -> throw cause
        }
    }

    private fun finishGroup(
        tag: Any,
        group: GroupChannel<I>,
        closeCause: Throwable?,
        handlerCancellation: CancellationException?,
    ) {
        // The group can no longer accept intents once its handler Flow completes.
        // Close or cancel before removal so a later lookup cannot observe an open,
        // consumerless channel. An already in-flight send may still race with completion.
        closeFinishedGroup(group, closeCause)

        // Remove only this exact registration so a concurrently opened replacement
        // for the same tag is never removed.
        if (!activeGroups.remove(tag, group)) return

        logGroupRemoved(tag, resolveGroupRemoval(closeCause, handlerCancellation))
    }

    private fun closeFinishedGroup(group: GroupChannel<I>, closeCause: Throwable?) {
        if (closeCause == null || closeCause is CancellationException) {
            // close() does not abort a send that already suspended; cancel() does.
            group.cancel(closeCause as? CancellationException)
        } else {
            // Non-cancellation failures cancel the routing coroutine, which aborts the send.
            group.close(closeCause)
        }
    }

    private fun resolveGroupRemoval(
        closeCause: Throwable?,
        handlerCancellation: CancellationException?,
    ): GroupRemoval = when {
        handlerCancellation != null -> GroupRemoval.HandlerCancelled(handlerCancellation)
        closeCause == null -> GroupRemoval.Normal
        closeCause is CancellationException -> GroupRemoval.ShutdownCancelled(closeCause)
        else -> GroupRemoval.Failed(closeCause)
    }

    private fun logGroupRemoved(tag: Any, removal: GroupRemoval) {
        when (removal) {
            is GroupRemoval.HandlerCancelled -> logger.w(TAG, removal.cause) {
                "HYBRID group ${tag.tagLabel} was cancelled and removed: " +
                    "cause=${removal.cause.diagnosticName}. Intents already accepted by " +
                    "this group (in flight or buffered) are dropped without retry; an intent " +
                    "still waiting to be accepted may be retried once on the replacement group. " +
                    "Convert expected timeouts inside the handler, for example with withTimeoutOrNull."
            }

            GroupRemoval.Normal -> logger.d(TAG) {
                "Group flow completed normally and was removed: ${tag.tagLabel}"
            }

            is GroupRemoval.ShutdownCancelled -> logger.d(TAG) {
                "Group flow aborted during shutdown and was removed: " +
                    "${tag.tagLabel}, cause=${removal.cause.diagnosticName}"
            }

            is GroupRemoval.Failed -> logger.d(TAG) {
                "Group flow failed and was removed: ${tag.tagLabel}, cause=${removal.cause.diagnosticName}"
            }
        }
    }

    private sealed interface GroupRemoval {
        data class HandlerCancelled(val cause: CancellationException) : GroupRemoval
        data object Normal : GroupRemoval
        data class ShutdownCancelled(val cause: CancellationException) : GroupRemoval
        data class Failed(val cause: Throwable) : GroupRemoval
    }

    private fun removeStaleGroup(tag: Any, group: GroupChannel<I>) {
        // Completion cleanup may already have removed it. Only log when this routing path
        // actually removed the stale registration.
        if (activeGroups.remove(tag, group)) {
            logger.w(TAG) { "Stale channel detected for group ${tag.tagLabel}, reopening." }
        }
    }
}

/**
 * Emits doubling warnings as the active group count grows, until the threshold saturates.
 */
private class GroupCountMonitor(private var nextWarningThreshold: Int) {
    fun onGroupOpened(tag: Any, activeCount: Int) {
        if (nextWarningThreshold == Int.MAX_VALUE) return
        if (activeCount < nextWarningThreshold) return

        logger.w(TAG) {
            "groupHandle active groups reached $activeCount " +
                "(threshold=$nextWarningThreshold, openedTag=${tag.tagLabel}). " +
                "High-cardinality group tags keep channels active; use bucketed tags unless " +
                "per-value ordering is required."
        }
        nextWarningThreshold = if (nextWarningThreshold <= Int.MAX_VALUE / 2) {
            nextWarningThreshold * 2
        } else {
            Int.MAX_VALUE
        }
    }
}
