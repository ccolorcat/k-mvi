package cc.colorcat.mvi

import android.util.Log

/**
 * Logging abstraction with priority filtering and lazy message evaluation.
 *
 * The default implementation writes to Android Log; provide a custom instance for other backends.
 */
fun interface Logger {
    /**
     * Writes [message] at [priority], with an optional [cause].
     */
    fun log(priority: Int, tag: String, cause: Throwable?, message: () -> String)

    companion object {
        const val VERBOSE = Log.VERBOSE
        const val DEBUG = Log.DEBUG
        const val INFO = Log.INFO
        const val WARN = Log.WARN
        const val ERROR = Log.ERROR
        const val ASSERT = Log.ASSERT

        /**
         * Creates a Logger that drops messages below [threshold].
         *
         * Uses Android Log directly and does not split long messages. Logcat may truncate long entries.
         */
        operator fun invoke(threshold: Int = WARN): Logger {
            return Logger { priority, tag, cause, message ->
                if (priority >= threshold) {
                    when (priority) {
                        VERBOSE -> Log.v(tag, message(), cause)
                        DEBUG -> Log.d(tag, message(), cause)
                        INFO -> Log.i(tag, message(), cause)
                        WARN -> Log.w(tag, message(), cause)
                        ERROR -> Log.e(tag, message(), cause)
                        // Avoid Log.wtf: it may report or terminate the process.
                        else -> {
                            val text = if (cause == null) {
                                message()
                            } else {
                                buildString {
                                    appendLine(message())
                                    append(cause.stackTraceToString())
                                }
                            }
                            Log.println(priority, tag, text)
                        }
                    }
                }
            }
        }
    }
}
