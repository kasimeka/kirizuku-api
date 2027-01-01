package kirizuku.log

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/** Where the server keeps its records and how big they may grow; kirizuku reads them through the server. */
public object Spool {
    /**
     * The shell user's device-encrypted directory: writable from boot, before the first unlock too, and by nothing else
     * on the phone. `adb shell cat` reads it from a computer.
     */
    public const val SERVER_PATH: String = "/data/user_de/0/com.android.shell/kirizuku-server.jsonl"

    /** A quarter of kirizuku's own store, which collects it: the server writes a few records an hour. */
    public const val MAX_BYTES: Int = 256 * 1024

    /** As kirizuku's own store. */
    public const val MAX_AGE_MS: Long = 24 * 60 * 60 * 1000L
}

/** One spooled line, as the bounds see it; [timeMs] is null for a line that is not a record, which is never kept. */
internal data class SpoolEntry(val timeMs: Long?, val bytes: Int)

/**
 * The indices of [entries] (oldest first) to keep: records no older than [maxAgeMs] that fit in [maxBytes] on their
 * own, less the oldest whole records until the rest fit in [maxBytes].
 */
internal fun kept(entries: List<SpoolEntry>, nowMs: Long, maxBytes: Int, maxAgeMs: Long): List<Int> {
    val young =
        entries.indices.filter { index ->
            val entry = entries[index]
            entry.timeMs != null && nowMs - entry.timeMs <= maxAgeMs && entry.bytes <= maxBytes
        }
    var bytes = young.sumOf { entries[it].bytes }
    return young.dropWhile { index -> (bytes > maxBytes).also { over -> if (over) bytes -= entries[index].bytes } }
}

private val TIME_MS = Regex(""""time_ms":(\d+)""")

/** A spooled line's `time_ms`; null for a line that has none. */
internal fun timeOf(line: String): Long? = TIME_MS.find(line)?.groupValues?.get(1)?.toLongOrNull()

/** The bytes a line takes in the file, with its newline. */
internal fun bytesOf(line: String): Int = line.encodeToByteArray().size + 1

/**
 * The spool file, which only this process writes. Lines are appended; when a line would pass a bound, the file is
 * rewritten whole through a temporary file and a rename, so a reader never sees half a record. Only each line's time
 * and size are kept in memory.
 */
internal class SpoolFile(
    private val file: File,
    private val maxBytes: Int = Spool.MAX_BYTES,
    private val maxAgeMs: Long = Spool.MAX_AGE_MS,
    /** Makes a new file the shell user's alone. */
    private val secure: (File) -> Unit,
    /** Runs what touches the file as its owner. */
    private val asOwner: (() -> Unit) -> Unit = { it() },
) {
    private val next = File(file.parentFile, "${file.name}.next")
    private var entries: MutableList<SpoolEntry>? = null

    /** Fails quietly: logcat already has the record, and telling would be another write here. */
    fun append(line: String, timeMs: Long, nowMs: Long) {
        try {
            asOwner { appendAsOwner(line, timeMs, nowMs) }
        } catch (_: IOException) {
            entries = null
        }
    }

    private fun appendAsOwner(line: String, timeMs: Long, nowMs: Long) {
        // Opening a pipe that another process of the owner's put there waits for its other end.
        if (listOf(file, next).any { it.exists() && !it.isFile }) throw IOException("no place for the spool")
        val known = entries ?: load().also { entries = it }
        val all = known + SpoolEntry(timeMs, bytesOf(line))
        val keep = kept(all, nowMs, maxBytes, maxAgeMs)
        if (keep.size == all.size) appendLine(line) else rewrite(keep.toSet(), line, keepsNew = all.lastIndex in keep)
        entries = keep.mapTo(ArrayList(keep.size)) { all[it] }
    }

    private fun load(): MutableList<SpoolEntry> {
        if (!file.exists()) return ArrayList()
        val entries = file.useLines { lines -> lines.mapTo(ArrayList()) { SpoolEntry(timeOf(it), bytesOf(it)) } }
        // A write that was cut short: the next line would go on where it stopped.
        if (entries.isNotEmpty() && !endsInNewline()) entries[entries.lastIndex] = entries.last().copy(timeMs = null)
        return entries
    }

    private fun endsInNewline(): Boolean =
        RandomAccessFile(file, "r").use {
            it.seek(it.length() - 1)
            it.read() == '\n'.code
        }

    private fun appendLine(line: String) {
        val created = !file.exists()
        FileOutputStream(file, true).use { it.write((line + "\n").encodeToByteArray()) }
        if (created) secure(file)
    }

    private fun rewrite(keep: Set<Int>, line: String, keepsNew: Boolean) {
        next.bufferedWriter().use { out ->
            if (file.exists()) {
                file.useLines { lines ->
                    lines.forEachIndexed { index, old -> if (index in keep) out.append(old).append('\n') }
                }
            }
            if (keepsNew) out.append(line).append('\n')
        }
        secure(next)
        if (!next.renameTo(file)) throw IOException("could not replace ${file.name}")
    }
}
