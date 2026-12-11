package kirizuku.kish

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** What [HostNative.spawn] returns, in its order. */
private enum class End {
    Pid,
    Stdin,
    Stdout,
    Stderr,
    Terminal,
}

/** One remote shell: its process, and the copying between its streams and the client's. */
internal class KishHost private constructor(private val pid: Int, terminal: ParcelFileDescriptor?) {
    private sealed interface State {
        /** The terminal is null when no stream is on one. */
        class Running(val terminal: ParcelFileDescriptor?) : State

        /** Exited, but not reaped yet: its pid is still its own, until [HostNative.reap]. */
        data object Exited : State
    }

    // Guarded by this: a signal or an ioctl goes to the shell only while it is running.
    private var state: State = State.Running(terminal)
    private val exitCode = CompletableFuture<Int>()

    @Synchronized
    fun setWindowSize(size: Long) {
        (state as? Running)?.terminal?.let { HostNative.setWindowSize(it.fd, size) }
    }

    /** Kills the shell process when its owning client dies or replaces it; interactive sh ignores SIGTERM. */
    @Synchronized
    fun terminate() {
        if (state !is Running) return
        try {
            Os.kill(pid, OsConstants.SIGKILL)
        } catch (_: ErrnoException) {
            // Already exited.
        }
    }

    /** The exit code, once the shell exits within [timeoutMillis]. */
    fun awaitExit(timeoutMillis: Long): Int? =
        try {
            exitCode.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        } catch (_: ExecutionException) {
            null
        }

    /** Waits for the shell to exit, then for its exit code to be read, until [forget] forgets it. */
    private fun watch(forget: (KishHost) -> Unit) {
        val code =
            try {
                HostNative.awaitExit(pid)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "waiting for pid $pid", e)
                exitCode.completeExceptionally(e)
                forget(this)
                return
            }
        synchronized(this) {
            (state as? Running)?.terminal?.close()
            state = Exited
        }
        HostNative.reap(pid)
        exitCode.complete(code)
        // The client asks for the code once the shell's output ends; one that never asks is forgotten after this.
        Thread.sleep(KEEP_EXITED_MILLIS)
        forget(this)
    }

    /** The client went away: its shell goes too, unless it exited already. */
    @Synchronized
    private fun onClientGone() {
        if (state !is Running) return
        Log.w(TAG, "the client is gone; killing pid $pid")
        try {
            Os.kill(pid, OsConstants.SIGKILL)
        } catch (e: ErrnoException) {
            Log.w(TAG, "kill $pid", e)
        }
    }

    companion object {
        private const val TAG = "KishHost"
        private const val NONE = -1
        private const val KEEP_EXITED_MILLIS = 60_000L

        /** Starts the shell; [forget] is called once it has exited and its exit code was kept long enough. */
        fun start(
            args: List<String>,
            setup: ShellSetup,
            ttys: Ttys,
            client: Streams,
            forget: (KishHost) -> Unit,
        ): KishHost {
            val ends =
                HostNative.spawn(
                    nulTerminated(args),
                    setup.environment?.let(::nulTerminated),
                    nulTerminated(listOf(setup.dir.path)),
                    ttys.toByte(),
                )
            check(ends.size == End.entries.size) { "spawn returned ${ends.size} values" }
            val host = KishHost(ends[End.Pid.ordinal], ends[End.Terminal.ordinal].adoptOrNull())

            val clientStdout = ParcelFileDescriptor.AutoCloseOutputStream(client.stdout)
            val clientStderr = (client.stderr as? Pipe)?.end?.let(ParcelFileDescriptor::AutoCloseOutputStream)
            (setup.dir as? Fallback)?.notice?.let { notice ->
                // Written past the terminal, whose line discipline would have added the carriage return.
                val line = notice + if (ttys.stdout) "\r\n" else "\n"
                try {
                    (clientStderr ?: clientStdout).write(line.toByteArray())
                } catch (e: IOException) {
                    Log.w(TAG, "notice", e)
                }
            }
            val stdin = ParcelFileDescriptor.AutoCloseInputStream(client.stdin)
            copy("kish stdin", stdin, ends[End.Stdin.ordinal].adoptOutput(), onSinkFailed = {})
            copy("kish stdout", ends[End.Stdout.ordinal].adoptInput(), clientStdout, host::onClientGone)
            clientStderr?.let { copy("kish stderr", ends[End.Stderr.ordinal].adoptInput(), it, onSinkFailed = {}) }
            Thread({ host.watch(forget) }, "kish wait ${host.pid}").apply { isDaemon = true }.start()
            return host
        }

        private fun Int.adoptOrNull(): ParcelFileDescriptor? = takeIf { it != NONE }?.let(ParcelFileDescriptor::adoptFd)

        private fun Int.adoptInput(): InputStream =
            ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(adoptOrNull()))

        private fun Int.adoptOutput(): OutputStream =
            ParcelFileDescriptor.AutoCloseOutputStream(checkNotNull(adoptOrNull()))
    }
}
