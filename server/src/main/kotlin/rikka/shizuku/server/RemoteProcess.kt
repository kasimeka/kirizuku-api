package rikka.shizuku.server

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kirizuku.kish.copy
import kirizuku.log.Log
import kirizuku.log.ServerEvent
import kirizuku.log.ServerWhat
import moe.shizuku.server.IRemoteProcess

/** A process the server started for a client (newProcess); it is destroyed when [owner], the client, dies. */
internal class RemoteProcess(private val process: Process, owner: IBinder?) : IRemoteProcess.Stub() {
    private val stdin by lazy { pipeTo(process.outputStream) }
    private val stdout by lazy { pipeFrom(process.inputStream) }
    private val stderr by lazy { pipeFrom(process.errorStream) }

    init {
        try {
            owner?.linkToDeath(
                {
                    if (alive()) {
                        Log.event(ServerEvent.of(ServerWhat.PROCESS_OWNER_DIED))
                        process.destroy()
                    }
                },
                0,
            )
        } catch (_: RemoteException) {
            process.destroy()
        }
    }

    override fun getOutputStream(): ParcelFileDescriptor = stdin

    override fun getInputStream(): ParcelFileDescriptor = stdout

    override fun getErrorStream(): ParcelFileDescriptor = stderr

    override fun waitFor(): Int =
        try {
            process.waitFor()
        } catch (e: InterruptedException) {
            throw IllegalStateException(e)
        }

    override fun exitValue(): Int = process.exitValue()

    override fun destroy(): Unit = process.destroy()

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
