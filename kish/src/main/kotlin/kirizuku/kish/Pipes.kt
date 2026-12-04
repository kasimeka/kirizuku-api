package kirizuku.kish

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private const val TRANSFER_BUFFER_BYTES = 8192

/** Copies [source] to [sink] until either ends, then closes both; [onSinkFailed] when it was the sink. */
public fun transfer(source: InputStream, sink: OutputStream, onSinkFailed: () -> Unit) {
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
public fun copy(name: String, source: InputStream, sink: OutputStream, onSinkFailed: () -> Unit): Thread =
    Thread({ transfer(source, sink, onSinkFailed) }, name).apply {
        isDaemon = true
        start()
    }
