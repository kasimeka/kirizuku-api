package kirizuku.kish

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.Os
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import rikka.shizuku.protocol.Protocol

/**
 * The client's half of kish: runs `/system/bin/sh` with the caller's arguments in the server, wired to this process's
 * terminal or pipes as if it ran here. The server must have granted this app its permission already.
 */
public object Kish {
    private const val TAG = "Kish"
    private const val STDIN = 0
    private const val STDOUT = 1
    private const val STDERR = 2
    private const val EXIT_CODE_UNKNOWN = -1

    /** How long stderr may trail stdout once the shell's output has ended. */
    private const val STDERR_DRAIN_MILLIS = 1_000L

    /** Runs the remote shell until it exits, and returns its exit code. Needs [KishLibrary.load] first. */
    @JvmStatic
    public fun run(args: Array<String>, server: IBinder): Int {
        val ttys = Ttys(Os.isatty(FileDescriptor.`in`), Os.isatty(FileDescriptor.out), Os.isatty(FileDescriptor.err))
        val stdin = ParcelFileDescriptor.createPipe()
        val stdout = ParcelFileDescriptor.createPipe()
        val stderr = if (ttys.stderr) null else ParcelFileDescriptor.createPipe()
        try {
            val remoteStderr = stderr?.let { ErrorStream.Pipe(it[1]) } ?: ErrorStream.Terminal
            createHost(server, ttys, args, Streams(stdin[0], stdout[1], remoteStderr))
        } finally {
            stdin[0].close()
            stdout[1].close()
            stderr?.get(1)?.close()
        }

        val raw = ttys.all && TerminalNative.makeRaw(STDIN)
        try {
            copy(
                "kish stdin",
                FileInputStream(FileDescriptor.`in`),
                ParcelFileDescriptor.AutoCloseOutputStream(stdin[1]),
            ) {}
            val errors = stderr?.let {
                copy(
                    "kish stderr",
                    ParcelFileDescriptor.AutoCloseInputStream(it[0]),
                    FileOutputStream(FileDescriptor.err),
                ) {}
            }
            if (ttys.any) followWindowSize(server, terminalFd(ttys))
            // The shell's output ends when it exits.
            transfer(ParcelFileDescriptor.AutoCloseInputStream(stdout[0]), FileOutputStream(FileDescriptor.out)) {}
            errors?.join(STDERR_DRAIN_MILLIS)
        } finally {
            if (raw) TerminalNative.restore(STDIN)
        }
        return try {
            call(server, KishTransactions.GET_EXIT_CODE, write = {}) { it.readInt() }
        } catch (e: RemoteException) {
            Log.w(TAG, "getExitCode", e)
            EXIT_CODE_UNKNOWN
        }
    }

    private fun terminalFd(ttys: Ttys): Int =
        when {
            ttys.stdin -> STDIN
            ttys.stdout -> STDOUT
            else -> STDERR
        }

    private fun createHost(server: IBinder, ttys: Ttys, args: Array<String>, remote: Streams) {
        val environment = System.getenv().map { (name, value) -> "$name=$value" }.toTypedArray()
        call(
            server,
            KishTransactions.CREATE_HOST,
            write = { data ->
                data.writeByte(ttys.toByte())
                data.writeFileDescriptor(remote.stdin.fileDescriptor)
                data.writeFileDescriptor(remote.stdout.fileDescriptor)
                (remote.stderr as? ErrorStream.Pipe)?.let { data.writeFileDescriptor(it.end.fileDescriptor) }
                data.writeStringArray(shellArguments(args.asList(), ttys).toTypedArray())
                data.writeStringArray(environment)
                data.writeString(File("").absolutePath)
            },
        ) {}
    }

    /** Sends the terminal's size now and whenever it changes, for as long as the process lives. */
    private fun followWindowSize(server: IBinder, fd: Int) {
        TerminalNative.watchWindowChanges()
        Thread(
                {
                    try {
                        while (true) {
                            val size = TerminalNative.windowSize(fd)
                            post(server, KishTransactions.SET_WINDOW_SIZE) { it.writeLong(size) }
                            TerminalNative.awaitWindowChange()
                        }
                    } catch (e: RemoteException) {
                        Log.w(TAG, "setWindowSize", e)
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "awaitWindowChange", e)
                    }
                },
                "kish window size",
            )
            .apply { isDaemon = true }
            .start()
    }

    private inline fun <T> call(server: IBinder, code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Protocol.DESCRIPTOR)
            write(data)
            server.transact(code, data, reply, 0)
            reply.readException()
            return read(reply)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private inline fun post(server: IBinder, code: Int, write: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(Protocol.DESCRIPTOR)
            write(data)
            server.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }
}
