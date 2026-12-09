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
 * One of the server's records, in the schema kirizuku's log shares (its docs/log-schema.json): each type is one
 * `event`, and its properties are the event's fields. kirizuku reads them with types of its own over the same enums.
 *
 * Enum entries are named as the log writes them, in upper case: the JSON value is the lowercase name.
 */
public sealed interface ServerRecord {
    public val level: Level
}

internal fun level(failed: Boolean): Level = if (failed) Level.ERROR else Level.INFO

/** An exception's class name, never its message: messages are free text, and free text can carry a secret. */
internal fun classOf(error: Throwable): String = error.javaClass.name

/** Which work a [Begun] opens; the server's is its lifetime, whose start record shares the begun's id. */
public enum class WorkKind {
    SERVER
}

/** The short record written when work a process death can cut short begins: a begun with no end is visible. */
internal class Begun(val work: WorkKind) : ServerRecord {
    override val level: Level
        get() = Level.INFO
}

/**
 * The server's start, from main until the binder has been handed to the manager and the apps, built as it goes and
 * written once by [Log.started] or [Log.crashed].
 */
public class ServerStart : ServerRecord {
    public var manager: String? = null
    public var servicesWaitMs: Long? = null
    public var users: Int? = null
    public var packages: Int? = null
    public var listedWhileLocked: Boolean? = null
    public var clientsHanded: Int? = null
    public var clientsNotHanded: Int? = null
    public var outcome: ServerOutcome = ServerOutcome.FAILED
    public var error: String? = null
        private set

    public fun fail(error: Throwable) {
        outcome = ServerOutcome.FAILED
        if (this.error == null) this.error = classOf(error)
    }

    override val level: Level
        get() = level(outcome.failed)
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
) : ServerRecord {
    override val level: Level
        get() = level(result.failed)

    public fun withError(error: Throwable): ServerBinder =
        ServerBinder(app, user, to, trigger, attempt, result, classOf(error))

    public companion object {
        // Every field the hand-over always has, so no record is written without one.
        @Suppress("LongParameterList")
        @JvmStatic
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
) : ServerRecord {
    override val level: Level
        get() = level(why.failed)

    public companion object {
        /** Frames of a hung main thread kept, innermost first. */
        public const val MAX_FRAMES: Int = 12

        @JvmStatic
        public fun managerUninstalled(): ServerExit = ServerExit(ExitWhy.MANAGER_UNINSTALLED, null, null, null)

        @JvmStatic public fun managerAsked(): ServerExit = ServerExit(ExitWhy.MANAGER_ASKED, null, null, null)

        @JvmStatic
        public fun serviceGone(service: String, error: Throwable?): ServerExit =
            ServerExit(ExitWhy.SYSTEM_SERVICE_GONE, service, null, error?.let(::classOf))

        @JvmStatic
        public fun hung(trace: Array<StackTraceElement>): ServerExit =
            ServerExit(
                ExitWhy.MAIN_THREAD_HUNG,
                null,
                trace.take(MAX_FRAMES).map { "${it.className}.${it.methodName}:${it.lineNumber}" },
                null,
            )

        @JvmStatic
        public fun crashed(error: Throwable): ServerExit = ServerExit(ExitWhy.CRASHED, null, null, classOf(error))
    }
}

public enum class ExitWhy(public val text: String, public val failed: Boolean) {
    MANAGER_UNINSTALLED("the server stopped: kirizuku was uninstalled", failed = false),
    MANAGER_ASKED("the server stopped when kirizuku asked it to", failed = false),
    SYSTEM_SERVICE_GONE("the server stopped: a system service it needs went away", failed = true),
    MAIN_THREAD_HUNG("the server stopped: its main thread stopped answering", failed = true),
    CRASHED("the server crashed", failed = true),
}

/** Something the server saw that is not one of its units of work. */
public class ServerEvent
// A record's fields are its constructor's parameters.
@Suppress("LongParameterList")
private constructor(
    public val what: ServerWhat,
    public val app: String?,
    public val uid: Int?,
    public val user: Int?,
    public val count: Int?,
    public val exitCode: Int?,
    public val error: String?,
) : ServerRecord {
    override val level: Level
        get() = level(what.failed)

    public fun withApp(app: String): ServerEvent = copy(app = app)

    public fun withUid(uid: Int): ServerEvent = copy(uid = uid)

    public fun withUser(user: Int): ServerEvent = copy(user = user)

    public fun withCount(count: Int): ServerEvent = copy(count = count)

    public fun withExitCode(exitCode: Int): ServerEvent = copy(exitCode = exitCode)

    public fun withError(error: Throwable): ServerEvent = copy(error = classOf(error))

    @Suppress("LongParameterList") // One per field the with-functions change.
    private fun copy(
        app: String? = this.app,
        uid: Int? = this.uid,
        user: Int? = this.user,
        count: Int? = this.count,
        exitCode: Int? = this.exitCode,
        error: String? = this.error,
    ) = ServerEvent(what, app, uid, user, count, exitCode, error)

    public companion object {
        @JvmStatic public fun of(what: ServerWhat): ServerEvent = ServerEvent(what, null, null, null, null, null, null)
    }
}

public enum class ServerWhat(public val text: String, public val failed: Boolean = false) {
    MANAGER_APK_WATCH_RETRY("kirizuku's APK could not be watched yet, so the server tries again"),
    MANAGER_REINSTALLED("kirizuku was reinstalled under a new uid"),
    MANAGER_RETRY_SKIPPED("kirizuku did not take the binder and is not installed for that user, so it was not retried"),
    STARTER_LINK_FAILED("the short path to the starter could not be made", failed = true),
    UNLOCK_WAIT("the phone was locked at the start, so apps get the binder again after the unlock"),
    UNLOCK_WAIT_GAVE_UP("the phone was not unlocked in time, so apps did not get the binder again", failed = true),
    IDLE_EXEMPTION_FAILED("an app could not be woken for the binder", failed = true),
    PROVIDER_RELEASE_FAILED("an app's provider could not be let go after the binder was handed over", failed = true),
    CLIENTS_UNLISTED("the apps to hand the binder to could not be listed", failed = true),
    PROCESS_OBSERVER_FAILED("apps starting cannot be watched, so they get the binder only at the start", failed = true),
    UID_OBSERVER_FAILED("apps waking up cannot be watched, so they get the binder only at the start", failed = true),
    CLIENT_ATTACHED("an app attached"),
    CLIENT_DIED_ATTACHING("an app died while attaching"),
    CLIENT_BIND_FAILED("an app could not be told it attached", failed = true),
    CLIENT_STOP_FAILED("an app's process could not be stopped", failed = true),
    CALL_DENIED_NO_PERMISSION("an app called the server without permission", failed = true),
    CALL_DENIED_NOT_CLIENT("an app called the server without attaching first", failed = true),
    CALL_DENIED_NOT_MANAGER("an app made a call only kirizuku may make", failed = true),
    CALL_DENIED_NOT_OWNER("an app attached under a package that is not its own", failed = true),
    PERMISSION_ALLOWED("an app was allowed"),
    PERMISSION_ALLOWED_ONCE("an app was allowed this once"),
    PERMISSION_DENIED("an app was denied"),
    PERMISSION_DENIED_ONCE("an app was denied this once"),
    PERMISSION_RESULT_UNDELIVERED("an app could not be told its permission answer", failed = true),
    PERMISSION_PROMPT_NO_MANAGER("an app asked for permission in a user without kirizuku, so it was denied"),
    PERMISSION_CHECK_FAILED("an app's permission could not be checked", failed = true),
    GRANT_FAILED("a permission could not be granted", failed = true),
    GRANT_UNSUPPORTED("a permission could not be granted: this Android has no way the server knows", failed = true),
    REVOKE_FAILED("a permission could not be taken back", failed = true),
    REVOKE_UNSUPPORTED("a permission could not be taken back: this Android has no way the server knows", failed = true),
    PACKAGE_INFO_UNSUPPORTED(
        "an app's details could not be read: this Android has no way the server knows",
        failed = true,
    ),
    APPLICATION_INFO_UNSUPPORTED(
        "an app's install details could not be read: this Android has no way the server knows",
        failed = true,
    ),
    PACKAGES_UNLISTABLE("the installed apps could not be listed", failed = true),
    PACKAGES_FOR_UID_FAILED("the apps of a uid could not be read", failed = true),
    PACKAGE_MANAGER_MISSING("the package service could not be reached", failed = true),
    PERMISSION_MANAGER_MISSING("the permission service could not be reached", failed = true),
    USER_MANAGER_MISSING("the user service could not be reached", failed = true),
    USERS_UNREADABLE("the phone's users could not be read, so only the main user's apps are served", failed = true),
    PLATFORM_CALL_REFUSED("Android refused a call the server made", failed = true),
    PLATFORM_CALL_FAILED("a call the server made to Android could not be made", failed = true),
    SELINUX_CONTEXT_MISSING("the server could not read its SELinux context"),
    CONFIG_CREATED("the server had no saved permissions, so it started a new list"),
    CONFIG_UNREADABLE("the saved permissions could not be read", failed = true),
    CONFIG_WRITE_FAILED("the saved permissions could not be written", failed = true),
    CONFIG_CLEANUP_PUT_OFF("a user was locked, so its saved permissions are checked at a later start"),
    CONFIG_ENTRY_KEPT("an app's saved permission was kept: its apps could not be read"),
    CONFIG_ENTRY_REMOVED("an app's saved permission was removed: the app is gone"),
    CONFIG_ENTRY_CHANGED("an app's saved permission was removed: its apps changed"),
    CONFIG_ENTRY_DEDUPED("an app's saved permission listed an app twice"),
    PROCESS_OWNER_DIED("a process an app started was stopped: the app died"),
    USER_SERVICE_STARTING("an app's service is starting"),
    USER_SERVICE_START_TIMEOUT("an app's service did not start in time", failed = true),
    USER_SERVICE_QUEUE_FULL("too many app services were starting, so one was not started", failed = true),
    USER_SERVICE_SHELL_FAILED("the shell could not start an app's service", failed = true),
    USER_SERVICE_SHELL_UNAVAILABLE("the shell could not be run to start an app's service", failed = true),
    USER_SERVICE_SHELL_TIMED_OUT("the shell starting an app's service did not finish in time", failed = true),
    USER_SERVICE_UNEXPECTED("a service no app was waiting for was stopped"),
    USER_SERVICE_DIED_ATTACHING("an app's service died while starting", failed = true),
    USER_SERVICE_REPLACED("an app's service was replaced"),
    USER_SERVICE_UNBOUND("an app's service was stopped: no app uses it"),
    USER_SERVICE_REMOVED("an app's service was removed"),
    USER_SERVICE_LOAD_FAILED("an app's service could not be loaded", failed = true),
    USER_SERVICE_NOT_INSTALLED("an app's service could not be loaded: the app is not installed", failed = true),
}
