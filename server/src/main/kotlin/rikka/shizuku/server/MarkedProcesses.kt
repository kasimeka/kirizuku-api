package rikka.shizuku.server

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

/**
 * The processes of one user service, known by a variable in the environment they were started with: also those the
 * service started itself, and one that renamed itself or never handed over its binder.
 */
internal object MarkedProcesses {
    private const val VARIABLE = "KIRIZUKU_USER_SERVICE"

    /** [command], run so that every process it starts is [token]'s. */
    fun marked(token: String, command: String): String =
        "export $VARIABLE=${UserServiceLaunch.shellQuote(token)}; $command"

    fun pidsOf(token: String): List<Int> {
        val mark = "$VARIABLE=$token"
        return File("/proc").list().orEmpty().mapNotNull(String::toIntOrNull).filter { mark in environmentOf(it) }
    }

    fun kill(token: String) {
        pidsOf(token).forEach {
            try {
                Os.kill(it, OsConstants.SIGKILL)
            } catch (_: ErrnoException) {
                // It ended by itself meanwhile.
            }
        }
    }

    /** None for a process of another user, or one that is gone. */
    private fun environmentOf(pid: Int): List<String> =
        try {
            File("/proc/$pid/environ").readBytes().decodeToString().split('\u0000')
        } catch (_: IOException) {
            emptyList()
        }
}
