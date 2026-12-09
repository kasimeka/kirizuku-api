package kirizuku.log

import android.os.SystemClock
import android.system.Os
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Whether user 0 has unlocked, or null when that cannot be told; asked for every record. */
public fun interface UserUnlocked {
    public fun read(): Boolean?
}

/**
 * The server's only log: records in kirizuku's schema, each spooled and mirrored to logcat as it is written. Until
 * [init] it mirrors only, as in a user service's process, which has no spool.
 */
public object Log {
    /** The writer and the lifetime it opened, replaced together so no record sees one without the other. */
    private class Sink(val writer: Writer, val lifetime: Lifetime?)

    @Volatile private var sink = Sink(Writer(Environment.current(null), { null }, AndroidLogcat, null), null)

    /** Once, first thing in the server's main: opens the server's lifetime with a `begun` record. */
    @JvmStatic
    public fun init(environment: Environment, unlocked: UserUnlocked, spool: File) {
        val opened = Writer(environment, unlocked, AndroidLogcat, SpoolFile(spool) { Os.chmod(it.path, OWNER_ONLY) })
        sink = Sink(opened, opened.open())
    }

    /** A record of the server's lifetime, linked to it. */
    @JvmStatic
    public fun event(record: ServerRecord) {
        val current = sink
        current.writer.event(current.lifetime, record)
    }

    /** Writes [start] once; false when it was written already. */
    @JvmStatic
    public fun started(start: ServerStart): Boolean {
        val current = sink
        return current.writer.started(current.lifetime, start)
    }

    /** A throw out of main: the start's failure while it runs, a crash after. */
    @JvmStatic
    public fun crashed(start: ServerStart, error: Throwable) {
        start.fail(error)
        if (!started(start)) ended(ServerExit.crashed(error))
    }

    /** How the server ends, with how long it ran. */
    @JvmStatic
    public fun ended(exit: ServerExit) {
        val current = sink
        current.writer.ended(current.lifetime, exit)
    }

    /** 0600. */
    private const val OWNER_ONLY = 0b110_000_000
}

/** logcat, behind the one call the logger makes; a recorder in tests. */
internal fun interface Logcat {
    /** Whether logcat took the line. */
    fun write(level: Level, line: String): Boolean
}

/** The clocks a record is stamped with. */
internal interface Clock {
    fun wallMs(): Long

    fun uptimeMs(): Long
}

/** The server's run: its id is the begun's and the start's, and every other record's parent. */
internal class Lifetime(val id: RecordId, val openedAtMs: Long) {
    val startWritten = AtomicBoolean(false)
}

internal class Writer(
    private val environment: Environment,
    private val unlocked: UserUnlocked,
    private val logcat: Logcat,
    private val spool: SpoolFile?,
    private val clock: Clock = SystemClocks,
) {
    fun open(): Lifetime {
        val lifetime = Lifetime(RecordId.next(), clock.uptimeMs())
        write(lifetime.id, null, Begun(WorkKind.SERVER), durationMs = null)
        return lifetime
    }

    fun event(lifetime: Lifetime?, record: ServerRecord) = write(RecordId.next(), lifetime?.id, record, null)

    fun started(lifetime: Lifetime?, start: ServerStart): Boolean {
        if (lifetime == null) {
            event(null, start)
            return true
        }
        if (!lifetime.startWritten.compareAndSet(false, true)) return false
        write(lifetime.id, null, start, clock.uptimeMs() - lifetime.openedAtMs)
        return true
    }

    fun ended(lifetime: Lifetime?, exit: ServerExit) =
        write(RecordId.next(), lifetime?.id, exit, lifetime?.let { clock.uptimeMs() - it.openedAtMs })

    private fun write(id: RecordId, parent: RecordId?, record: ServerRecord, durationMs: Long?) {
        // Asked before the lock: answering may itself log.
        val unlockedNow = unlocked.read()
        synchronized(this) {
            val stamp = Stamp(id, parent, clock.wallMs(), clock.uptimeMs(), durationMs, unlockedNow)
            val body = render(environment, stamp, record)
            // Before the unlock logcat takes the line but may not keep it, so kirizuku mirrors it again later.
            val mirror = if (logcat.write(record.level, body) && unlockedNow == true) Mirror.DONE else Mirror.PENDING
            spool?.append(spoolLine(body, mirror), stamp.timeMs, stamp.timeMs)
        }
    }
}

private object SystemClocks : Clock {
    override fun wallMs() = System.currentTimeMillis()

    override fun uptimeMs() = SystemClock.elapsedRealtime()
}

/** logcat under kirizuku's one tag, the record's JSON as the message and its level as the priority. */
private object AndroidLogcat : Logcat {
    private const val TAG = "kirizuku"

    override fun write(level: Level, line: String): Boolean =
        android.util.Log.println(
            when (level) {
                Level.INFO -> android.util.Log.INFO
                Level.ERROR -> android.util.Log.ERROR
            },
            TAG,
            line,
        ) > 0
}
