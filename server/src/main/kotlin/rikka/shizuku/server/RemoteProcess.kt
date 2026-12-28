package rikka.shizuku.server

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kirizuku.kish.copy
import kirizuku.log.Log
import kirizuku.log.ServerEvent
import kotlin.concurrent.thread
import moe.shizuku.server.IRemoteProcess

/**
 * A process the server started for a client of [uid] (newProcess); it is destroyed when [owner], the client, dies, and
 * [onExit] is called once it ended.
 */
internal class RemoteProcess(
    private val process: Process,
    val uid: Int,
    private val owner: IBinder?,
    private val onExit: (RemoteProcess) -> Unit,
) : IRemoteProcess.Stub() {
    private val stdin by lazy { pipeTo(process.outputStream) }
    private val stdout by lazy { pipeFrom(process.inputStream) }

    private val ownerDeath = IBinder.DeathRecipient {
        if (alive()) {
            Log.event(ServerEvent.ProcessOwnerDied)
            process.destroy()
        }
    }

    /** Watches both ends: the owner's, until the process's own comes. */
    fun watch() {
        val isLinked =
            try {
                owner?.linkToDeath(ownerDeath, 0)
                owner != null
            } catch (_: RemoteException) {
                process.destroy()
                false
            }
        thread(name = "RemoteProcess wait", isDaemon = true) {
            val _ = process.waitFor()
            // The link holds this process and what it left unread for as long as the app lives.
            if (isLinked) owner?.unlinkToDeath(ownerDeath, 0)
            onExit(this)
        }
    }

    override fun getOutputStream(): ParcelFileDescriptor = stdin

    override fun getInputStream(): ParcelFileDescriptor = stdout

    /** A pipe a call: upstream's client asks again each time an app does, and the reply closes the one it is given. */
    override fun getErrorStream(): ParcelFileDescriptor = pipeFrom(process.errorStream)

    override fun waitFor(): Int =
        try {
            process.waitFor()
        } catch (e: InterruptedException) {
            throw IllegalStateException(e)
        }

    override fun exitValue(): Int = process.exitValue()

    override fun destroy(): Unit = process.destroy()

    /**
     * For work that may not go on: a command may ignore what [destroy] sends, and Android's destroyForcibly sends the
     * same.
     */
    fun kill() {
        val pid = pidOf(process)
        if (pid == null || !alive()) {
            process.destroy()
            return
        }
        try {
            Os.kill(pid, OsConstants.SIGKILL)
        } catch (_: ErrnoException) {
            // It ended by itself meanwhile.
        }
    }

    override fun alive(): Boolean = exitCode() == null

    override fun waitForTimeout(timeout: Long, unit: String?): Boolean {
        val deadline = System.nanoTime() + TimeUnit.valueOf(checkNotNull(unit)).toNanos(timeout)
        while (exitCode() == null) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            try {
                Thread.sleep(minOf(TimeUnit.NANOSECONDS.toMillis(remaining) + 1, POLL_MILLIS))
            } catch (e: InterruptedException) {
                throw IllegalStateException(e)
            }
        }
        return true
    }

    // Process.isAlive and waitFor(timeout) are API 26; this is the way below it.
    private fun exitCode(): Int? =
        try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            null
        }

    private companion object {
        const val POLL_MILLIS = 100L
    }
}

/** Null where the platform's class for a process keeps it elsewhere. */
@SuppressLint("DiscouragedPrivateApi") // Android has no public way to it, and the server runs outside the restriction.
internal fun pidOf(process: Process): Int? =
    try {
        process.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(process)
    } catch (_: ReflectiveOperationException) {
        null
    }

/** The read end of a pipe that [source] is copied into. */
internal fun pipeFrom(source: InputStream): ParcelFileDescriptor {
    val (read, write) = ParcelFileDescriptor.createPipe()
    copy("RemoteProcess output", source, ParcelFileDescriptor.AutoCloseOutputStream(write), onSinkFailed = {})
    return read
}

/** The write end of a pipe that is copied into [sink]. */
internal fun pipeTo(sink: OutputStream): ParcelFileDescriptor {
    val (read, write) = ParcelFileDescriptor.createPipe()
    copy("RemoteProcess input", ParcelFileDescriptor.AutoCloseInputStream(read), sink, onSinkFailed = {})
    return write
}
