package rikka.shizuku.server

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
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
                        LOGGER.i("destroying a process whose owner died")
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

    override fun waitFor(): Int = process.waitFor()

    override fun exitValue(): Int = process.exitValue()

    override fun destroy(): Unit = process.destroy()

    override fun alive(): Boolean = exitCode() == null

    override fun waitForTimeout(timeout: Long, unit: String?): Boolean {
        val deadline = System.nanoTime() + TimeUnit.valueOf(checkNotNull(unit)).toNanos(timeout)
        while (exitCode() == null) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            Thread.sleep(minOf(TimeUnit.NANOSECONDS.toMillis(remaining) + 1, POLL_MILLIS))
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
        val LOGGER = Logger("RemoteProcess")
        const val POLL_MILLIS = 100L
    }
}

private const val TRANSFER_BUFFER_BYTES = 8192

/** The read end of a pipe that [source] is copied into. */
internal fun pipeFrom(source: InputStream): ParcelFileDescriptor {
    val (read, write) = ParcelFileDescriptor.createPipe()
    transfer(source, ParcelFileDescriptor.AutoCloseOutputStream(write))
    return read
}

/** The write end of a pipe that is copied into [sink]. */
internal fun pipeTo(sink: OutputStream): ParcelFileDescriptor {
    val (read, write) = ParcelFileDescriptor.createPipe()
    transfer(ParcelFileDescriptor.AutoCloseInputStream(read), sink)
    return write
}

private fun transfer(source: InputStream, sink: OutputStream) {
    Thread(
            {
                source.use { input ->
                    sink.use { output ->
                        try {
                            val buffer = ByteArray(TRANSFER_BUFFER_BYTES)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                output.flush()
                            }
                        } catch (e: IOException) {
                            Logger("RemoteProcess").d("transfer ended: %s", e.message)
                        }
                    }
                }
            },
            "RemoteProcess transfer",
        )
        .apply { isDaemon = true }
        .start()
}
