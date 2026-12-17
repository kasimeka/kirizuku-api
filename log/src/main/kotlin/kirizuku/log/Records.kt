package kirizuku.log

import java.util.concurrent.ThreadLocalRandom

public enum class Level {
    INFO,
    ERROR,
}

/**
 * Whether logcat is known to hold a record: a spool line carries it as `logcat`, and kirizuku mirrors a pending one.
 */
public enum class Mirror {
    PENDING,
    DONE,
}

/** Random rather than counted: records of the app, the server and earlier server runs meet in one log. */
@JvmInline
public value class RecordId(public val value: Long) {
    public companion object {
        public fun next(): RecordId = RecordId(ThreadLocalRandom.current().nextLong() and Long.MAX_VALUE)
    }
}

/**
 * One of the records this log writes, in the schema kirizuku's log shares (its docs/log-schema.json): each type is one
 * `event`, and its properties are the event's fields. kirizuku reads them with types of its own over the same enums.
 *
 * Enum entries are named as the log writes them, in upper case: the JSON value is the lowercase name.
 */
public sealed interface Record {
    public val level: Level
}

internal fun level(failed: Boolean): Level = if (failed) ERROR else INFO

/** An exception's class name, never its message: messages are free text, and free text can carry a secret. */
internal fun classOf(error: Throwable): String = error.javaClass.name

/** Which work a [Begun] opens; the server's is its lifetime, whose start record shares the begun's id. */
public enum class WorkKind {
    SERVER
}

/** The short record written when work a process death can cut short begins: a begun with no end is visible. */
internal class Begun(val work: WorkKind) : Record {
    override val level: Level
        get() = INFO
}

/** What the server listed at its start, over every user. */
public class Listing(public val users: Int, public val packages: Int, public val whileLocked: Boolean)

/**
 * The server's start, from main until the binder has been handed to the manager and the apps, written once by
 * [Log.started] or [Log.crashed]. Each case carries what that start got as far as.
 */
public sealed class ServerStart private constructor(public val manager: String?) : Record {
    public val outcome: ServerOutcome
        get() =
            when (this) {
                is Running -> RUNNING
                is ManagerMissing -> MANAGER_MISSING
                is Failed -> FAILED
            }

    override val level: Level
        get() = level(outcome.failed)

    public class Running(
        manager: String,
        public val servicesWaitMs: Long,
        public val listing: Listing,
        public val clientsHanded: Int,
        public val clientsNotHanded: Int,
    ) : ServerStart(manager)

    /** [manager] is null when the server's path named no package. */
    public class ManagerMissing(manager: String?, public val servicesWaitMs: Long, public val listing: Listing) :
        ServerStart(manager)

    public class Failed(manager: String?, error: Throwable) : ServerStart(manager) {
        public val error: String = classOf(error)
    }
}

public enum class ServerOutcome(public val text: String, public val failed: Boolean) {
    RUNNING("the server started", failed = false),
    FAILED("the server failed to start", failed = true),
    MANAGER_MISSING("the server stopped at its start: kirizuku is not installed", failed = true),
}

/** One hand-over of the server's binder to an app's provider. */
public class ServerBinder
// A record's fields are its constructor's parameters.
@Suppress("LongParameterList")
private constructor(
    public val app: String,
    public val user: Int,
    public val to: Recipient,
    public val trigger: BinderTrigger,
    public val attempt: Int,
    public val result: Handover,
    public val error: String?,
) : Record {
    override val level: Level
        get() = level(result.failed)

    public fun withError(error: Throwable): ServerBinder =
        ServerBinder(app, user, to, trigger, attempt, result, classOf(error))

    public companion object {
        // Every field the hand-over always has, so no record is written without one.
        @Suppress("LongParameterList")
        public fun of(
            app: String,
            user: Int,
            to: Recipient,
            trigger: BinderTrigger,
            attempt: Int,
            result: Handover,
        ): ServerBinder = ServerBinder(app, user, to, trigger, attempt, result, error = null)
    }
}

public enum class Recipient {
    MANAGER,
    APP,
}

public enum class BinderTrigger {
    START,
    APP_STARTED,
    UNLOCKED,
    /** The user's kind became served while the server ran: its running apps never had the binder. */
    SERVED,
}

public enum class Handover(public val text: String, public val failed: Boolean) {
    TAKEN("took the binder", failed = false),
    NOT_TAKEN("did not take the binder", failed = true),
    NO_PROVIDER("has no provider to take the binder", failed = true),
    PROVIDER_DEAD("has a provider that died", failed = true),
    FAILED("could not be handed the binder", failed = true),
}

/** How the server ended, written just before it exits; a server killed from outside writes none. */
public class ServerExit
private constructor(
    public val why: ExitWhy,
    public val service: String?,
    public val frames: List<String>?,
    public val error: String?,
) : Record {
    override val level: Level
        get() = level(why.failed)

    public companion object {
        /** Frames of a hung main thread kept, innermost first. */
        public const val MAX_FRAMES: Int = 12

        public fun managerUninstalled(): ServerExit = ServerExit(MANAGER_UNINSTALLED, null, null, null)

        public fun managerAsked(): ServerExit = ServerExit(MANAGER_ASKED, null, null, null)

        public fun serviceGone(service: String, error: Throwable?): ServerExit =
            ServerExit(SYSTEM_SERVICE_GONE, service, null, error?.let(::classOf))

        public fun hung(trace: Array<StackTraceElement>): ServerExit =
            ServerExit(
                MAIN_THREAD_HUNG,
                null,
                trace.take(MAX_FRAMES).map { "${it.className}.${it.methodName}:${it.lineNumber}" },
                null,
            )

        public fun crashed(error: Throwable): ServerExit = ServerExit(CRASHED, null, null, classOf(error))
    }
}

public enum class ExitWhy(public val text: String, public val failed: Boolean) {
    MANAGER_UNINSTALLED("the server stopped: kirizuku was uninstalled", failed = false),
    MANAGER_ASKED("the server stopped when kirizuku asked it to", failed = false),
    SYSTEM_SERVICE_GONE("the server stopped: a system service it needs went away", failed = true),
    MAIN_THREAD_HUNG("the server stopped: its main thread stopped answering", failed = true),
    CRASHED("the server crashed", failed = true),
}
