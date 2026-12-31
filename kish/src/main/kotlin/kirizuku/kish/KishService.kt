package kirizuku.kish

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import rikka.shizuku.protocol.Protocol

/**
 * The server's half of kish: one remote shell per client process, the one it created last, kept until its exit code is
 * read or a while after it exits. Each transaction is checked with [enforceCallingPermission] first.
 */
public class KishService
internal constructor(
    private val keepExitedMillis: Long,
    private val enforceCallingPermission: (String) -> Unit,
) {
    public constructor(enforceCallingPermission: (String) -> Unit) : this(KEEP_EXITED_MILLIS, enforceCallingPermission)

    private data class Owner(val uid: Int, val pid: Int)

    private val shells = ConcurrentHashMap<Owner, KishHost>()
    private val server =
        ServerSide(path = System.getenv("PATH")) {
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
                shells[caller()]?.setWindowSize(data.readLong())
                reply?.writeNoException()
                true
            }
            KishTransactions.GET_EXIT_CODE -> {
                enforceCallingPermission("getExitCode")
                data.enforceInterface(Protocol.DESCRIPTOR)
                val exitCode = takeExitCode(caller())
                reply?.writeNoException()
                reply?.writeInt(exitCode ?: NO_EXIT_CODE)
                true
            }
            else -> false
        }

    private fun caller() = Owner(Binder.getCallingUid(), Binder.getCallingPid())

    private fun createHost(data: Parcel) {
        val ttys = Ttys.of(data.readByte())
        val stdin = requireNotNull(data.readFileDescriptor()) { "no stdin" }
        val stdout = requireNotNull(data.readFileDescriptor()) { "no stdout" }
        val stderr =
            if (ttys.stderr) ErrorStream.Terminal
            else ErrorStream.Pipe(requireNotNull(data.readFileDescriptor()) { "no stderr" })
        val streams = Streams(stdin, stdout, stderr)
        try {
            val bounded =
                BoundedShellArgs.parse(
                    args = data.createStringArray().orEmpty().asList(),
                    env = data.createStringArray().orEmpty().asList(),
                    dir = data.readString(),
                )
            val setup = shellSetup(bounded.env, bounded.dir, server)
            val owner = caller()
            val prior =
                synchronized(shells) {
                    val existing = shells[owner]
                    if (existing == null) {
                        check(shells.size < MAX_SHELLS) { "$MAX_SHELLS shells are running already" }
                    }
                    val started =
                        KishHost.start(bounded.args, setup, ttys, streams) {
                            Thread.sleep(keepExitedMillis)
                            forget(owner, it)
                        }
                    shells.put(owner, started)
                }
            prior?.terminate()
        } catch (
            // Whatever failed, the client's ends are not the server's to keep: its stdout closing tells it so.
            @Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            streams.close()
            throw e
        }
    }

    /** The exit code of the caller's shell once it exits, then forgotten; null when it has none, or not yet. */
    private fun takeExitCode(owner: Owner): Int? {
        val shell = shells[owner] ?: return null
        return shell.awaitExit(EXIT_WAIT_MILLIS)?.also { shells.remove(owner, shell) }
    }

    /** Terminates and drops any shell owned by a dead client process. */
    public fun onClientDied(uid: Int, pid: Int) {
        shells.remove(Owner(uid, pid))?.terminate()
    }

    /** Terminates the shells of every app [mustGo] says may no longer have one. */
    public fun terminateOwnedBy(mustGo: (uid: Int) -> Boolean) {
        shells
            .filterKeys { mustGo(it.uid) }
            .forEach { (owner, shell) ->
                shells.remove(owner, shell)
                shell.terminate()
            }
    }

    private fun forget(owner: Owner, shell: KishHost) {
        shells.remove(owner, shell)
    }

    private companion object {
        /** How long an exit code waits to be read; the client asks once the shell's output ends. */
        const val KEEP_EXITED_MILLIS = 60_000L

        /** What upstream rish's server answers getExitCode with when it has no exit code. */
        const val NO_EXIT_CODE = -1

        /** The client asks once its stdout closes, when the shell is exiting; this covers the moment until it has. */
        const val EXIT_WAIT_MILLIS = 5_000L

        /** Shells running or awaiting their exit code read, across every client. */
        const val MAX_SHELLS = 64
    }
}

private data class BoundedShellArgs(
    val args: List<String>,
    val env: List<String>,
    val dir: String?,
) {
    companion object {
        fun parse(args: List<String>, env: List<String>, dir: String?): BoundedShellArgs {
            require(args.size <= MAX_ARGS) { "too many args: ${args.size}" }
            require(env.size <= MAX_ENV) { "too many env entries: ${env.size}" }
            require((dir?.length ?: 0) <= MAX_DIR_CHARS) { "working directory too long" }
            val totalChars = args.sumOf { it.length } + env.sumOf { it.length } + (dir?.length ?: 0)
            require(totalChars <= MAX_TOTAL_CHARS) { "shell arguments exceed limit: $totalChars" }
            return BoundedShellArgs(args, env, dir)
        }

        // As many as the native side takes; their size together is what binder bounds.
        private const val MAX_ARGS = 4_096
        private const val MAX_ENV = 4_096
        private const val MAX_DIR_CHARS = 4_096
        private const val MAX_TOTAL_CHARS = 128 * 1024
    }
}

/** Where the shell's stderr goes: the terminal, with its stdout, or a pipe of its own. */
internal sealed interface ErrorStream {
    data object Terminal : ErrorStream

    data class Pipe(val end: ParcelFileDescriptor) : ErrorStream
}

/** The client's ends of the shell's standard streams. */
internal data class Streams(
    val stdin: ParcelFileDescriptor,
    val stdout: ParcelFileDescriptor,
    val stderr: ErrorStream,
) {
    fun close() {
        stdin.close()
        stdout.close()
        (stderr as? Pipe)?.end?.close()
    }
}
