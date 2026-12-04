package kirizuku.kish

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import rikka.shizuku.protocol.Protocol

/**
 * The server's half of kish: one remote shell per client process, the one it created last. Each transaction is checked
 * with [enforceCallingPermission] first.
 */
public class KishService(private val enforceCallingPermission: (String) -> Unit) {
    private val hosts = ConcurrentHashMap<Int, KishHost>()
    private val server =
        ServerSide(isRoot = Os.getuid() == 0, path = System.getenv("PATH")) {
            File(it).run { isDirectory && canExecute() }
        }

    /** True when [code] is kish's; [reply] is then written. */
    public fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        when (code) {
            KishTransactions.CREATE_HOST -> {
                enforceCallingPermission("createHost")
                if (reply != null && flags and IBinder.FLAG_ONEWAY == 0) {
                    data.enforceInterface(Protocol.DESCRIPTOR)
                    createHost(data)
                    reply.writeNoException()
                }
                true
            }
            KishTransactions.SET_WINDOW_SIZE -> {
                enforceCallingPermission("setWindowSize")
                data.enforceInterface(Protocol.DESCRIPTOR)
                hosts[Binder.getCallingPid()]?.setWindowSize(data.readLong())
                reply?.writeNoException()
                true
            }
            KishTransactions.GET_EXIT_CODE -> {
                enforceCallingPermission("getExitCode")
                data.enforceInterface(Protocol.DESCRIPTOR)
                val exitCode = exitCode(Binder.getCallingPid())
                reply?.writeNoException()
                reply?.writeInt(exitCode)
                true
            }
            else -> false
        }

    private fun createHost(data: Parcel) {
        val ttys = Ttys.of(data.readByte())
        val stdin = requireNotNull(data.readFileDescriptor()) { "no stdin" }
        val stdout = requireNotNull(data.readFileDescriptor()) { "no stdout" }
        val stderr = if (ttys.stderr) null else requireNotNull(data.readFileDescriptor()) { "no stderr" }
        val args = data.createStringArray().orEmpty().asList()
        val setup = shellSetup(data.createStringArray().orEmpty().asList(), data.readString(), server)
        val host = KishHost.start(args, setup, ttys, Streams(stdin, stdout, stderr))
        // A client that creates another shell leaves its first to run out on its own.
        hosts[Binder.getCallingPid()] = host
    }

    /**
     * The exit code of the caller's shell once it exits, then forgotten; -1 when there is none or it has not exited.
     */
    private fun exitCode(callingPid: Int): Int {
        val host = hosts[callingPid] ?: return NO_EXIT_CODE
        val exitCode = host.awaitExit(EXIT_WAIT_MILLIS) ?: return NO_EXIT_CODE
        hosts.remove(callingPid, host)
        return exitCode
    }

    private companion object {
        const val TAG = "KishService"
        const val NO_EXIT_CODE = -1

        /** The client asks once its stdout closes, when the shell is exiting; this covers the moment until it has. */
        const val EXIT_WAIT_MILLIS = 5_000L
    }
}

/** What [HostNative.spawn] returns, in its order. */
private enum class End {
    Pid,
    Stdin,
    Stdout,
    Stderr,
    Terminal,
}

/** The client's ends of the shell's standard streams; stderr is null when it goes to the terminal. */
internal data class Streams(
    val stdin: ParcelFileDescriptor,
    val stdout: ParcelFileDescriptor,
    val stderr: ParcelFileDescriptor?,
)

/** One running remote shell: its process, and the copying between its streams and the client's. */
internal class KishHost private constructor(val pid: Int, private val terminal: ParcelFileDescriptor?) {
    private val exited = CountDownLatch(1)
    @Volatile private var exitCode = 0

    fun setWindowSize(size: Long) {
        terminal?.let { HostNative.setWindowSize(it.fd, size) }
    }

    fun awaitExit(timeoutMillis: Long): Int? = exitCode.takeIf { exited.await(timeoutMillis, TimeUnit.MILLISECONDS) }

    private fun waitForExit() {
        exitCode = HostNative.waitFor(pid)
        exited.countDown()
        terminal?.close()
    }

    /** The client went away: its shell goes too, unless it already exited (and its pid could be anyone's). */
    private fun onClientGone() {
        if (exited.count == 0L) return
        Log.w(TAG, "the client is gone; killing pid $pid")
        try {
            Os.kill(pid, OsConstants.SIGKILL)
        } catch (e: ErrnoException) {
            Log.w(TAG, "kill $pid: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "KishHost"
        private const val NONE = -1

        fun start(args: List<String>, setup: ShellSetup, ttys: Ttys, client: Streams): KishHost {
            val ends =
                HostNative.spawn(
                    nulTerminated(args),
                    setup.environment?.let(::nulTerminated),
                    nulTerminated(listOf(setup.dir)),
                    ttys.toByte(),
                )
            check(ends.size == End.entries.size) { "spawn returned ${ends.size} values" }
            val stdin = ends[End.Stdin.ordinal]
            val stdout = ends[End.Stdout.ordinal]
            val stderr = ends[End.Stderr.ordinal]
            val host = KishHost(ends[End.Pid.ordinal], ends[End.Terminal.ordinal].adoptOrNull())
            val clientStdout = ParcelFileDescriptor.AutoCloseOutputStream(client.stdout)
            val clientStderr = client.stderr?.let(ParcelFileDescriptor::AutoCloseOutputStream)
            setup.notice?.let { notice ->
                // Written past the terminal, whose line discipline would have added the carriage return.
                val line = notice + if (ttys.stdout) "\r\n" else "\n"
                try {
                    (clientStderr ?: clientStdout).write(line.toByteArray())
                } catch (e: IOException) {
                    Log.w(TAG, "notice: ${e.message}")
                }
            }
            copy(
                "stdin",
                ParcelFileDescriptor.AutoCloseInputStream(client.stdin),
                stdin.adoptOutput(),
                onSinkFailed = {},
            )
            copy("stdout", stdout.adoptInput(), clientStdout, host::onClientGone)
            clientStderr?.let { copy("stderr", stderr.adoptInput(), it, onSinkFailed = {}) }
            Thread(host::waitForExit, "kish waitpid ${host.pid}").apply { isDaemon = true }.start()
            return host
        }

        private fun Int.adoptOrNull(): ParcelFileDescriptor? = takeIf { it != NONE }?.let(ParcelFileDescriptor::adoptFd)

        private fun Int.adoptInput(): InputStream =
            ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(adoptOrNull()))

        private fun Int.adoptOutput(): OutputStream =
            ParcelFileDescriptor.AutoCloseOutputStream(checkNotNull(adoptOrNull()))
    }
}

private const val TRANSFER_BUFFER_BYTES = 8192

/** Copies [source] to [sink] until either ends, then closes both; [onSinkFailed] when it was the sink. */
internal fun transfer(source: InputStream, sink: OutputStream, onSinkFailed: () -> Unit) {
    source.use { input -> sink.use { output -> if (!pump(input, output)) onSinkFailed() } }
}

/** Copies [input] to [output] until either ends; false when [output] did. */
private fun pump(input: InputStream, output: OutputStream): Boolean {
    val buffer = ByteArray(TRANSFER_BUFFER_BYTES)
    var read = input.readOrEnd(buffer)
    while (read >= 0) {
        if (!output.writeAll(buffer, read)) return false
        read = input.readOrEnd(buffer)
    }
    return true
}

/** What read returns, or -1, the end, when reading fails. */
private fun InputStream.readOrEnd(buffer: ByteArray): Int =
    try {
        read(buffer)
    } catch (_: IOException) {
        -1
    }

private fun OutputStream.writeAll(buffer: ByteArray, count: Int): Boolean =
    try {
        write(buffer, 0, count)
        flush()
        true
    } catch (_: IOException) {
        false
    }

/** [transfer] on a daemon thread of its own, which is returned. */
internal fun copy(name: String, source: InputStream, sink: OutputStream, onSinkFailed: () -> Unit): Thread =
    Thread({ transfer(source, sink, onSinkFailed) }, "kish $name").apply {
        isDaemon = true
        start()
    }
