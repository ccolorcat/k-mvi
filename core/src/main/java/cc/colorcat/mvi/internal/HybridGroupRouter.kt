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
 * Owns active group channels, routing, diagnostics, and cleanup for one [groupHandle] session.
 */
internal class HybridGroupRouter<I : Mvi.Intent, R>(
    private val config: HybridStrategyConfig,
    private val tagSelector: (I) -> Any,
    private val handler: Flow<I>.(tag: Any) -> Flow<R>,
) {
    private val activeGroups = ConcurrentHashMap<Any, GroupChannel<I>>()
    private var nextGroupWarningThreshold = config.groupCountWarningThreshold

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
            // Propagate the cause so inner flows terminate instead of completing silently.
            closeAllGroups(cause)
        }
    }

    private suspend fun route(intent: I, emitGroup: suspend (Flow<R>) -> Unit) {
        val tag = tagSelector(intent)
        val existingGroup = activeGroups[tag]
        // Reopen if this is a new tag or the previous channel was torn down.
        val group = if (existingGroup == null || existingGroup.isClosedForSend) {
            if (existingGroup != null) {
                removeStaleGroup(existingGroup)
            }
            openGroup(tag, emitGroup)
        } else {
            existingGroup
        }

        sendWithReopen(group, intent, emitGroup)
    }

    private fun closeAllGroups(cause: Throwable?) {
        val groups = activeGroups.values.toList()
        activeGroups.clear()
        groups.forEach { it.close(cause) }
    }

    /**
     * Sends [intent] to a group, reopening once if its channel closed recoverably (normal completion
     * or cancellation). A suspended send is aborted by cancel, so completion while routing is blocked
     * is covered too. Non-recoverable causes propagate; if the replacement also closes before
     * accepting, fails with [IllegalStateException] instead of retrying forever.
     */
    internal suspend fun sendWithReopen(
        group: GroupChannel<I>,
        intent: I,
        emitGroup: suspend (Flow<R>) -> Unit,
    ) {
        val tag = group.tag
        var currentGroup = group
        var reopened = false

        while (true) {
            when (val outcome = currentGroup.attemptSend(intent)) {
                SendOutcome.Accepted -> {
                    // Keep outside attemptSend: a logging failure must not resend a delivered intent.
                    currentGroup.onBuffered()
                    return
                }

                is SendOutcome.Closed -> {
                    // Cancellation wins over a close cause when both race.
                    currentCoroutineContext().ensureActive()
                    val closeCause = outcome.cause
                    if (closeCause != null && !closeCause.isRecoverableCloseCause()) throw closeCause
                    if (reopened) {
                        throw IllegalStateException(
                            "Group handler for tag ${tag.tagLabel} closed before accepting intent",
                            closeCause,
                        )
                    }
                    reopened = true
                    removeStaleGroup(currentGroup)
                    currentGroup = openGroup(tag, emitGroup)
                }
            }
        }
    }

    /**
     * Tries a non-blocking send first so a full channel is diagnosed before suspending.
     *
     * Any failure from the suspending send, including cancellation, is converted into
     * [SendOutcome.Closed]; callers must re-check coroutine cancellation (for example with
     * `ensureActive()`) before treating a close as recoverable.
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

        /** [cause] is null when the channel closed without a cause. */
        class Closed(val cause: Throwable?) : SendOutcome
    }

    /**
     * Whether this close cause means recoverable group completion rather than failure.
     */
    private fun Throwable?.isRecoverableCloseCause(): Boolean {
        return this == null || this is CancellationException || this is ClosedSendChannelException
    }

    private suspend fun openGroup(tag: Any, emitGroup: suspend (Flow<R>) -> Unit): GroupChannel<I> {
        val group = GroupChannel<I>(tag, config.groupChannelCapacity)
        activeGroups[tag] = group
        emitGroup(buildGroupFlow(group))
        warnIfGroupCountHigh(tag)
        return group
    }

    private fun warnIfGroupCountHigh(tag: Any) {
        val threshold = nextGroupWarningThreshold
        val activeCount = activeGroups.size
        if (threshold == Int.MAX_VALUE || activeCount < threshold) return

        logger.w(TAG) {
            "groupHandle active groups reached $activeCount (threshold=$threshold, openedTag=${tag.tagLabel}). " +
                "High-cardinality tags keep groups active; bucket them unless per-value ordering is required."
        }
        nextGroupWarningThreshold = if (threshold <= Int.MAX_VALUE / 2) {
            threshold * 2
        } else {
            Int.MAX_VALUE
        }
    }

    private fun buildGroupFlow(group: GroupChannel<I>): Flow<R> {
        var handlerCancellation: CancellationException? = null
        return group.channel.consumeAsFlow()
            .onEach { group.onConsumed() }
            .handler(group.tag)
            .catch { cause ->
                // Escaped handler cancellation must survive merge operators; restore it for cleanup.
                val cancellation = when {
                    cause is HandlerCancellationException -> cause.cancellation
                    cause is CancellationException && currentCoroutineContext().isActive -> cause
                    else -> throw cause
                }
                handlerCancellation = cancellation
                throw cancellation
            }
            .onCompletion { closeCause ->
                finishGroup(group, closeCause, handlerCancellation)
            }
    }

    private fun finishGroup(
        group: GroupChannel<I>,
        closeCause: Throwable?,
        handlerCancellation: CancellationException?,
    ) {
        // Close or cancel before removal so no lookup observes an open, consumerless channel;
        // an in-flight send may still race with completion.
        if (closeCause == null || closeCause is CancellationException) {
            // cancel() aborts a suspended send; close() does not.
            group.cancel(closeCause as? CancellationException)
        } else {
            // Non-cancellation failures cancel routing, aborting a suspended send.
            group.close(closeCause)
        }

        // Remove only this registration, never a concurrent replacement for the same tag.
        if (!activeGroups.remove(group.tag, group)) return

        when {
            handlerCancellation != null -> logger.w(TAG, handlerCancellation) {
                "HYBRID group ${group.tag.tagLabel} was cancelled and removed: " +
                    "cause=${handlerCancellation.diagnosticName}. " +
                    "Accepted intents (in flight or buffered) are dropped without retry; " +
                    "an unaccepted intent may be retried once on the replacement group. " +
                    "Use withTimeoutOrNull for expected handler timeouts."
            }

            closeCause == null -> logger.d(TAG) {
                "Group flow completed normally and removed: ${group.tag.tagLabel}"
            }

            closeCause is CancellationException -> logger.d(TAG) {
                "Group flow cancelled on shutdown: ${group.tag.tagLabel}, cause=${closeCause.diagnosticName}"
            }

            else -> logger.d(TAG) {
                "Group flow failed and removed: ${group.tag.tagLabel}, cause=${closeCause.diagnosticName}"
            }
        }
    }

    private fun removeStaleGroup(group: GroupChannel<I>) {
        // Completion cleanup may have removed it already; log only if this path removed it.
        if (activeGroups.remove(group.tag, group)) {
            logger.w(TAG) { "Stale group channel ${group.tag.tagLabel}; reopening." }
        }
    }
}
