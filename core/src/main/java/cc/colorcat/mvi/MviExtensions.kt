@file:OptIn(FlowPreview::class)

package cc.colorcat.mvi

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.CompoundButton
import android.widget.TextView
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import java.util.concurrent.TimeUnit

/**
 * Wraps this change in a single-emission Flow.
 */
fun <S : Mvi.State, E : Mvi.Event, C : Mvi.PartialChange<S, E>> C.asSingleFlow(): Flow<C> = flowOf(this)

/**
 * Emits the first value immediately, then only after at least [timeMillis] without a newer value.
 *
 * Unlike trailing-edge [debounce], every event resets the sliding window. For example, continuous
 * events with gaps shorter than [timeMillis] produce only the first emission.
 *
 * @throws IllegalArgumentException if [timeMillis] is not positive. The check runs immediately,
 *   before the returned Flow is collected.
 */
fun <T> Flow<T>.debounceLeading(timeMillis: Long): Flow<T> = debounceLeading(timeMillis, System::nanoTime)

internal fun <T> Flow<T>.debounceLeading(timeMillis: Long, nanoTimeSource: () -> Long): Flow<T> {
    require(timeMillis > 0L) { "timeMillis must be positive" }
    return flow {
        val windowNanos = TimeUnit.MILLISECONDS.toNanos(timeMillis)
        var isFirst = true
        var previousTime = 0L
        collect { value ->
            val currentTime = nanoTimeSource()
            val shouldEmit = isFirst || currentTime - previousTime >= windowNanos
            isFirst = false
            previousTime = currentTime
            if (shouldEmit) {
                emit(value)
            }
        }
    }
}

/**
 * Emits intents from click callbacks and removes the listener on cancellation.
 *
 * Collect on the main thread. Use [ProducerScope.trySend] and inspect its result; ignoring a
 * failure drops the intent when the callback channel is full or closed.
 *
 * This replaces any listener already set on the view and clears it again when collection stops, so
 * keep a single active collector per view; a second collector would overwrite the first, and the
 * first one to finish would clear the listener of the other.
 */
fun <I : Mvi.Intent> View.doOnClick(block: ProducerScope<I>.() -> Unit): Flow<I> = callbackFlow {
    setOnClickListener {
        block()
    }
    awaitClose { setOnClickListener(null) }
}

/**
 * Emits intents from long-click callbacks and removes the listener on cancellation.
 *
 * The callback returns `true` to consume the event. Collect on the main thread and use
 * [ProducerScope.trySend], checking the result when drops are not acceptable.
 *
 * This replaces any listener already set on the view and clears it again when collection stops, so
 * keep a single active collector per view; a second collector would overwrite the first, and the
 * first one to finish would clear the listener of the other.
 */
fun <I : Mvi.Intent> View.doOnLongClick(
    block: ProducerScope<I>.() -> Boolean,
): Flow<I> = callbackFlow {
    setOnLongClickListener {
        block()
    }
    awaitClose { setOnLongClickListener(null) }
}

/**
 * Emits intents from checked-state changes and removes the listener on cancellation.
 *
 * Collect on the main thread. Use [ProducerScope.trySend] and inspect its result.
 *
 * This replaces any listener already set on the view and clears it again when collection stops, so
 * keep a single active collector per view; a second collector would overwrite the first, and the
 * first one to finish would clear the listener of the other.
 */
fun <I : Mvi.Intent> CompoundButton.doOnCheckedChange(
    block: ProducerScope<I>.(isChecked: Boolean) -> Unit,
): Flow<I> = callbackFlow {
    setOnCheckedChangeListener { _, isChecked ->
        block(isChecked)
    }
    awaitClose { setOnCheckedChangeListener(null) }
}

/**
 * Emits intents from `afterTextChanged` callbacks and removes the watcher on cancellation.
 *
 * Positive [debounceMillis] waits for a quiet period; zero or negative disables debouncing.
 * Collect on the main thread and use [ProducerScope.trySend], checking the result when drops are
 * not acceptable.
 */
fun <I : Mvi.Intent> TextView.doOnAfterTextChanged(
    debounceMillis: Long = 500L,
    block: ProducerScope<I>.(Editable?) -> Unit,
): Flow<I> {
    val flow = callbackFlow {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                this@callbackFlow.block(s)
            }
        }
        addTextChangedListener(watcher)
        awaitClose { removeTextChangedListener(watcher) }
    }
    return if (debounceMillis > 0L) {
        flow.debounce(debounceMillis)
    } else {
        flow
    }
}
