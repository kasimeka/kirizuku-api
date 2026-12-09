package rikka.shizuku

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import moe.shizuku.server.IRemoteProcess

/** A process the server started with [Shizuku.newProcess]; the server destroys it if this app dies first. */
public class RemoteProcess internal constructor(private val remote: IRemoteProcess) : Process() {
    private val stdin: OutputStream by lazy { ParcelFileDescriptor.AutoCloseOutputStream(call { it.outputStream }) }
    private val stdout: InputStream by lazy { ParcelFileDescriptor.AutoCloseInputStream(call { it.inputStream }) }
    private val stderr: InputStream by lazy { ParcelFileDescriptor.AutoCloseInputStream(call { it.errorStream }) }

    override fun getOutputStream(): OutputStream = stdin

    override fun getInputStream(): InputStream = stdout

    override fun getErrorStream(): InputStream = stderr

    override fun waitFor(): Int = call { it.waitFor() }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = call { it.waitForTimeout(timeout, unit.name) }

    // The server's IllegalThreadStateException crosses binder as a bare IllegalArgumentException.
    override fun exitValue(): Int =
        if (isAlive) throw IllegalThreadStateException("process hasn't exited") else call { it.exitValue() }

    /** Callers run this in `finally`: a server that died took the process with it, so there is nothing to throw. */
    override fun destroy() {
        unlessServerGone({ it.destroy() }) { Log.w(TAG, "destroy: the server is gone, and the process with it") }
    }

    /** False once the server is gone: the process went with it. */
    override fun isAlive(): Boolean = unlessServerGone({ it.alive() }) { false }

    /** [block]'s answer, or [gone]'s when the server is dead; any other failure still throws. */
    private inline fun <T> unlessServerGone(block: (IRemoteProcess) -> T, gone: () -> T): T =
        try {
            call(block)
        } catch (e: ShizukuCallException) {
            if (e.cause !is DeadObjectException) throw e
            gone()
        }

    private inline fun <T> call(block: (IRemoteProcess) -> T): T =
        try {
            block(remote)
        } catch (e: RemoteException) {
            throw ShizukuCallException(e)
        }

    private companion object {
        const val TAG = "ShizukuRemoteProcess"
    }
}
