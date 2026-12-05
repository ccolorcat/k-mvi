package cc.colorcat.mvi.internal

import cc.colorcat.mvi.KMvi
import cc.colorcat.mvi.Logger

internal const val TAG = "k-mvi"

internal val logger: Logger
    get() = KMvi.logger

internal fun Logger.v(tag: String, message: () -> String) =
    log(Logger.VERBOSE, tag, null, message)

internal fun Logger.d(tag: String, message: () -> String) =
    log(Logger.DEBUG, tag, null, message)

internal fun Logger.i(tag: String, message: () -> String) =
    log(Logger.INFO, tag, null, message)

internal fun Logger.w(tag: String, cause: Throwable? = null, message: () -> String) =
    log(Logger.WARN, tag, cause, message)

internal fun Logger.e(tag: String, cause: Throwable? = null, message: () -> String) =
    log(Logger.ERROR, tag, cause, message)

internal fun Logger.assert(tag: String, message: () -> String) =
    log(Logger.ASSERT, tag, null, message)
