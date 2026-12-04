package rikka.shizuku.server

import android.util.Log
import java.util.Locale

/**
 * Logcat under one tag, at the levels `log.tag.<tag>` lets through (INFO and up by default); a message with arguments
 * is a [String.format] pattern, one without is taken as it is.
 */
public class Logger(private val tag: String) {
    public fun v(format: String, vararg args: Any?): Unit = log(Log.VERBOSE, null, format, args)

    public fun d(format: String, vararg args: Any?): Unit = log(Log.DEBUG, null, format, args)

    public fun i(format: String, vararg args: Any?): Unit = log(Log.INFO, null, format, args)

    public fun w(format: String, vararg args: Any?): Unit = log(Log.WARN, null, format, args)

    public fun w(throwable: Throwable, format: String, vararg args: Any?): Unit = log(Log.WARN, throwable, format, args)

    public fun e(format: String, vararg args: Any?): Unit = log(Log.ERROR, null, format, args)

    public fun e(throwable: Throwable, format: String, vararg args: Any?): Unit =
        log(Log.ERROR, throwable, format, args)

    private fun log(priority: Int, throwable: Throwable?, format: String, args: Array<out Any?>) {
        if (Log.isLoggable(tag, priority)) {
            // The spread copies the caller's own vararg array once, on a path that already formats a string.
            @Suppress("SpreadOperator")
            val message = if (args.isEmpty()) format else String.format(Locale.ROOT, format, *args)
            val trace = throwable?.let { "\n" + Log.getStackTraceString(it) }.orEmpty()
            Log.println(priority, tag, message + trace)
        }
    }
}
