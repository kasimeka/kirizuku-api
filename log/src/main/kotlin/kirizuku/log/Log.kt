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
 * The only log of kirizuku's processes outside the app (the server, its user services, the stub app): records in
 * kirizuku's schema, each spooled and mirrored to logcat as it is written. Until [init] it mirrors only, as in a user
 * service's process, which has no spool.
 */
public object Log {
    /** The writer and the lifetime it opened, replaced together so no record sees one without the other. */
    private class Sink(val writer: Writer, val lifetime: Lifetime?)

    @Volatile private var sink = mirroring(Environment.current(null))

    /** Once, first thing in the server's main: opens the server's lifetime with a `begun` record. */
    public fun init(environment: Environment, unlocked: UserUnlocked, spool: File) {
        val opened =
            Writer(
                environment,
                unlocked,
                AndroidLogcat,
                SpoolFile(spool, secure = { Os.chmod(it.path, OWNER_ONLY) }, asOwner = ShellUser::act),
            )
        sink = Sink(opened, opened.open())
    }

    /** For a process with no spool and no lifetime of its own, such as the stub app's: records go to logcat only. */
    public fun initMirrorOnly(environment: Environment) {
        sink = mirroring(environment)
    }

    private fun mirroring(environment: Environment) = Sink(Writer(environment, { null }, AndroidLogcat, null), null)

    /** A record of the server's lifetime, linked to it. */
    public fun event(record: Record) {
        val current = sink
        current.writer.event(current.lifetime, record)
    }

    /** Writes [start] once; false when it was written already. */
    public fun started(start: ServerStart): Boolean {
        val current = sink
        return current.writer.started(current.lifetime, start)
    }

    /** A throw out of main: the start's failure while it runs, a crash after. */
    public fun crashed(manager: String?, error: Throwable) {
        if (!started(ServerStart.Failed(manager, error))) ended(ServerExit.crashed(error))
    }

    /** How the server ends, with how long it ran. */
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
        write(lifetime.id, null, Begun(SERVER), durationMs = null)
        return lifetime
    }

    fun event(lifetime: Lifetime?, record: Record) = write(RecordId.next(), lifetime?.id, record, null)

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

    private fun write(id: RecordId, parent: RecordId?, record: Record, durationMs: Long?) {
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
                INFO -> android.util.Log.INFO
                ERROR -> android.util.Log.ERROR
            },
            TAG,
            line,
        ) > 0
}
