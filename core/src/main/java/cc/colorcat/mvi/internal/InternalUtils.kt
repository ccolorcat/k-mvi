package cc.colorcat.mvi.internal

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/**
 * Validates channel-like buffer configuration for K-MVI queue configs.
 *
 * Supported capacity values:
 * - [Channel.BUFFERED] (`-2`): with [BufferOverflow.SUSPEND], uses the coroutines default
 *   buffered capacity at runtime. With any other overflow policy, Kotlinx materializes this as a
 *   channel with effective capacity `1`.
 * - [Channel.CONFLATED] (`-1`): conflated channel; requires [BufferOverflow.SUSPEND].
 * - [Channel.RENDEZVOUS] (`0`): with [BufferOverflow.SUSPEND], has no buffer and the sender and
 *   receiver rendezvous. With any other overflow policy, Kotlinx materializes this as a channel
 *   with effective capacity `1`.
 * - Any positive `Int` (`> 0`), including [Channel.UNLIMITED] ([Int.MAX_VALUE]).
 *
 * [Channel.CONFLATED] already defines conflation semantics internally and only supports
 * [BufferOverflow.SUSPEND]. Other supported capacities accept any [BufferOverflow], but the
 * effective capacity caveat for [Channel.BUFFERED] and [Channel.RENDEZVOUS] above still applies.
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
