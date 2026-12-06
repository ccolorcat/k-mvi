package cc.colorcat.mvi.internal

import cc.colorcat.mvi.Mvi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

private const val FALLBACK_BUFFERED_CHANNEL_CAPACITY = 64

/**
 * Validates channel capacity and overflow settings.
 *
 * BUFFERED/RENDEZVOUS with a non-SUSPEND overflow materialize as capacity 1; CONFLATED requires
 * SUSPEND.
 */
internal fun requireSupportedChannelConfig(
    name: String,
    capacity: Int,
    onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
) {
    val isNamedConst = capacity == Channel.BUFFERED || capacity == Channel.CONFLATED || capacity == Channel.RENDEZVOUS
    require(isNamedConst || capacity > 0) {
        "$name must use Channel.BUFFERED, Channel.CONFLATED, Channel.RENDEZVOUS, or any positive Int, but capacity was $capacity"
    }

    require(capacity != Channel.CONFLATED || onBufferOverflow == BufferOverflow.SUSPEND) {
        "$name with Channel.CONFLATED requires BufferOverflow.SUSPEND, but onBufferOverflow was $onBufferOverflow"
    }
}

/**
 * Redacted label for logging a group tag without invoking its raw [Any.toString].
 */
internal val Any.tagLabel: String
    get() = "tag(type=${javaClass.name}, hash=${Integer.toHexString(hashCode())})"

/**
 * Class-only diagnostic type name. Never includes instance field data.
 */
internal val Any.diagnosticTypeName: String
    get() = this::class.qualifiedName ?: javaClass.name

/**
 * Class-only diagnostic name for logs. Never includes intent field data.
 */
internal val Mvi.Intent.diagnosticName: String
    get() = diagnosticTypeName

/**
 * Resolves the capacity used by [Channel.BUFFERED] for diagnostics.
 *
 * kotlinx.coroutines reads [Channel.DEFAULT_BUFFER_PROPERTY_NAME] once when its channel factory
 * initializes and fails if the value is invalid or outside `1 until Channel.UNLIMITED`. This
 * resolver instead falls back to 64 so diagnostics can never introduce an additional failure.
 * The property must be set before the JVM creates channels for both values to match.
 */
internal fun resolveBufferedChannelCapacity(propertyValue: String?): Int {
    return propertyValue
        ?.toIntOrNull()
        ?.takeIf { it in 1 until Channel.UNLIMITED }
        ?: FALLBACK_BUFFERED_CHANNEL_CAPACITY
}
