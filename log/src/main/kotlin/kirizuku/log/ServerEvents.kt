package kirizuku.log

/**
 * Something the server saw that is not one of its units of work: one case per [ServerWhat], each taking exactly the
 * fields that event has. They are written as one `server_event`, its [what] and the fields the case sets.
 */
public sealed class ServerEvent
// The fields every case may set, each case setting its own few.
@Suppress("LongParameterList")
private constructor(
    public val what: ServerWhat,
    internal val app: String? = null,
    internal val uid: Int? = null,
    internal val user: Int? = null,
    internal val count: Int? = null,
    internal val exitCode: Int? = null,
    error: Throwable? = null,
) : Record {
    internal val error: String? = error?.let(::classOf)

    override val level: Level
        get() = level(what.failed)

    public data object ManagerApkWatchRetry : ServerEvent(MANAGER_APK_WATCH_RETRY)

    public class ManagerReinstalled(uid: Int) : ServerEvent(MANAGER_REINSTALLED, uid = uid)

    public class ManagerRetrySkipped(user: Int) : ServerEvent(MANAGER_RETRY_SKIPPED, user = user)

    public class StarterLinkFailed(error: Throwable) : ServerEvent(STARTER_LINK_FAILED, error = error)

    public data object UnlockWait : ServerEvent(UNLOCK_WAIT)

    public data object UnlockWaitGaveUp : ServerEvent(UNLOCK_WAIT_GAVE_UP)

    public class IdleExemptionFailed(app: String, user: Int, error: Throwable) :
        ServerEvent(IDLE_EXEMPTION_FAILED, app = app, user = user, error = error)

    public class ProviderReleaseFailed(app: String, user: Int, error: Throwable) :
        ServerEvent(PROVIDER_RELEASE_FAILED, app = app, user = user, error = error)

    public class ClientsUnlisted(user: Int, error: Throwable) :
        ServerEvent(CLIENTS_UNLISTED, user = user, error = error)

    public class ProcessObserverFailed(error: Throwable) : ServerEvent(PROCESS_OBSERVER_FAILED, error = error)

    public class UidObserverFailed(error: Throwable) : ServerEvent(UID_OBSERVER_FAILED, error = error)

    public class PackageListenerFailed(error: Throwable) : ServerEvent(PACKAGE_LISTENER_FAILED, error = error)

    public class ClientAttached(app: String, uid: Int) : ServerEvent(CLIENT_ATTACHED, app = app, uid = uid)

    public class ClientDiedAttaching(app: String, uid: Int) : ServerEvent(CLIENT_DIED_ATTACHING, app = app, uid = uid)

    public class ClientBindFailed(app: String, uid: Int, error: Throwable) :
        ServerEvent(CLIENT_BIND_FAILED, app = app, uid = uid, error = error)

    public class ClientStopFailed(uid: Int, error: Throwable) :
        ServerEvent(CLIENT_STOP_FAILED, uid = uid, error = error)

    public class CallDeniedNoPermission(uid: Int) : ServerEvent(CALL_DENIED_NO_PERMISSION, uid = uid)

    public class CallDeniedNotClient(uid: Int) : ServerEvent(CALL_DENIED_NOT_CLIENT, uid = uid)

    public class CallDeniedNotManager(uid: Int) : ServerEvent(CALL_DENIED_NOT_MANAGER, uid = uid)

    public class CallDeniedNotOwner(uid: Int) : ServerEvent(CALL_DENIED_NOT_OWNER, uid = uid)

    public class CallDeniedPaused(uid: Int) : ServerEvent(CALL_DENIED_PAUSED, uid = uid)

    public class CallDeniedUserBlocked(uid: Int) : ServerEvent(CALL_DENIED_USER_BLOCKED, uid = uid)

    public class CallDeniedToServer(uid: Int) : ServerEvent(CALL_DENIED_TO_SERVER, uid = uid)

    public data object AccessPaused : ServerEvent(ACCESS_PAUSED)

    public data object AccessResumed : ServerEvent(ACCESS_RESUMED)

    public data object UserAccessChanged : ServerEvent(USER_ACCESS_CHANGED)

    public class UserServicesStopped(count: Int) : ServerEvent(USER_SERVICES_STOPPED, count = count)

    public class PermissionAllowed(uid: Int) : ServerEvent(PERMISSION_ALLOWED, uid = uid)

    public class PermissionAllowedOnce(uid: Int) : ServerEvent(PERMISSION_ALLOWED_ONCE, uid = uid)

    public class PermissionDenied(uid: Int) : ServerEvent(PERMISSION_DENIED, uid = uid)

    public class PermissionDeniedOnce(uid: Int) : ServerEvent(PERMISSION_DENIED_ONCE, uid = uid)

    public class PermissionResultUndelivered(app: String, uid: Int, error: Throwable) :
        ServerEvent(PERMISSION_RESULT_UNDELIVERED, app = app, uid = uid, error = error)

    public class PermissionPromptNoManager(uid: Int, user: Int) :
        ServerEvent(PERMISSION_PROMPT_NO_MANAGER, uid = uid, user = user)

    public class PermissionCheckFailed(uid: Int, error: Throwable) :
        ServerEvent(PERMISSION_CHECK_FAILED, uid = uid, error = error)

    public class GrantFailed(app: String, user: Int, error: Throwable) :
        ServerEvent(GRANT_FAILED, app = app, user = user, error = error)

    public class GrantUnsupported(app: String, user: Int) : ServerEvent(GRANT_UNSUPPORTED, app = app, user = user)

    public class RevokeFailed(app: String, user: Int, error: Throwable) :
        ServerEvent(REVOKE_FAILED, app = app, user = user, error = error)

    public class RevokeUnsupported(app: String, user: Int) : ServerEvent(REVOKE_UNSUPPORTED, app = app, user = user)

    public class PackageInfoUnsupported(app: String, user: Int) :
        ServerEvent(PACKAGE_INFO_UNSUPPORTED, app = app, user = user)

    public class ApplicationInfoUnsupported(app: String, user: Int) :
        ServerEvent(APPLICATION_INFO_UNSUPPORTED, app = app, user = user)

    public class PackagesUnlistable(user: Int, error: Throwable) :
        ServerEvent(PACKAGES_UNLISTABLE, user = user, error = error)

    public class PackagesForUidFailed(uid: Int, error: Throwable) :
        ServerEvent(PACKAGES_FOR_UID_FAILED, uid = uid, error = error)

    public class PackageManagerMissing(error: Throwable) : ServerEvent(PACKAGE_MANAGER_MISSING, error = error)

    public class PermissionManagerMissing(error: Throwable) : ServerEvent(PERMISSION_MANAGER_MISSING, error = error)

    public class UserManagerMissing(error: Throwable) : ServerEvent(USER_MANAGER_MISSING, error = error)

    public data object UsersUnreadable : ServerEvent(USERS_UNREADABLE)

    public class PlatformCallRefused(error: Throwable) : ServerEvent(PLATFORM_CALL_REFUSED, error = error)

    public class PlatformCallFailed(error: Throwable) : ServerEvent(PLATFORM_CALL_FAILED, error = error)

    public class SelinuxContextMissing(error: Throwable) : ServerEvent(SELINUX_CONTEXT_MISSING, error = error)

    public data object ConfigCreated : ServerEvent(CONFIG_CREATED)

    public class ConfigUnreadable(error: Throwable) : ServerEvent(CONFIG_UNREADABLE, error = error)

    public class ConfigWriteFailed(error: Throwable) : ServerEvent(CONFIG_WRITE_FAILED, error = error)

    public class ConfigCleanupPutOff(user: Int) : ServerEvent(CONFIG_CLEANUP_PUT_OFF, user = user)

    public class ConfigEntryKept(uid: Int) : ServerEvent(CONFIG_ENTRY_KEPT, uid = uid)

    public class ConfigEntryRemoved(uid: Int) : ServerEvent(CONFIG_ENTRY_REMOVED, uid = uid)

    public class ConfigEntryChanged(uid: Int) : ServerEvent(CONFIG_ENTRY_CHANGED, uid = uid)

    public class ConfigEntryDeduped(uid: Int, count: Int) : ServerEvent(CONFIG_ENTRY_DEDUPED, uid = uid, count = count)

    public data object ProcessOwnerDied : ServerEvent(PROCESS_OWNER_DIED)

    public class UserServiceStarting(app: String) : ServerEvent(USER_SERVICE_STARTING, app = app)

    public class UserServiceStartTimeout(app: String) : ServerEvent(USER_SERVICE_START_TIMEOUT, app = app)

    public class UserServiceQueueFull(app: String, count: Int) :
        ServerEvent(USER_SERVICE_QUEUE_FULL, app = app, count = count)

    public class UserServiceShellFailed(app: String, exitCode: Int) :
        ServerEvent(USER_SERVICE_SHELL_FAILED, app = app, exitCode = exitCode)

    public class UserServiceShellUnavailable(error: Throwable) :
        ServerEvent(USER_SERVICE_SHELL_UNAVAILABLE, error = error)

    public data object UserServiceShellTimedOut : ServerEvent(USER_SERVICE_SHELL_TIMED_OUT)

    public data object UserServiceUnexpected : ServerEvent(USER_SERVICE_UNEXPECTED)

    public class UserServiceDiedAttaching(app: String) : ServerEvent(USER_SERVICE_DIED_ATTACHING, app = app)

    public class UserServiceReplaced(app: String) : ServerEvent(USER_SERVICE_REPLACED, app = app)

    public class UserServiceUnbound(app: String) : ServerEvent(USER_SERVICE_UNBOUND, app = app)

    public class UserServiceRemoved(app: String) : ServerEvent(USER_SERVICE_REMOVED, app = app)

    public class UserServiceLoadFailed(app: String, error: Throwable) :
        ServerEvent(USER_SERVICE_LOAD_FAILED, app = app, error = error)

    public class UserServiceNotInstalled(app: String, user: Int, error: Throwable) :
        ServerEvent(USER_SERVICE_NOT_INSTALLED, app = app, user = user, error = error)

    public class UserServiceSent(app: String) : ServerEvent(USER_SERVICE_SENT, app = app)

    public class UserServiceNoProvider(app: String, attempts: Int) :
        ServerEvent(USER_SERVICE_NO_PROVIDER, app = app, count = attempts)

    public class UserServiceProviderDead(app: String) : ServerEvent(USER_SERVICE_PROVIDER_DEAD, app = app)

    public class UserServiceNotTaken(app: String) : ServerEvent(USER_SERVICE_NOT_TAKEN, app = app)

    public class UserServiceNoServer(app: String) : ServerEvent(USER_SERVICE_NO_SERVER, app = app)

    public class UserServiceSendFailed(app: String, error: Throwable) :
        ServerEvent(USER_SERVICE_SEND_FAILED, app = app, error = error)

    public class UserServiceServerGone(app: String) : ServerEvent(USER_SERVICE_SERVER_GONE, app = app)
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
    PACKAGE_LISTENER_FAILED(
        "Android's news of updated apps cannot be heard, so an update may be missed",
        failed = true,
    ),
    CLIENT_ATTACHED("an app attached"),
    CLIENT_DIED_ATTACHING("an app died while attaching"),
    CLIENT_BIND_FAILED("an app could not be told it attached", failed = true),
    CLIENT_STOP_FAILED("an app's process could not be stopped", failed = true),
    CALL_DENIED_NO_PERMISSION("an app called the server without permission", failed = true),
    CALL_DENIED_NOT_CLIENT("an app called the server without attaching first", failed = true),
    CALL_DENIED_NOT_MANAGER("an app made a call only kirizuku may make", failed = true),
    CALL_DENIED_NOT_OWNER("an app attached under a package that is not its own", failed = true),
    CALL_DENIED_PAUSED("an app called the server while app access was paused"),
    CALL_DENIED_USER_BLOCKED("an app in a user or profile that is not served called the server"),
    CALL_DENIED_TO_SERVER("an app asked the server to forward a call to the server itself", failed = true),
    ACCESS_PAUSED("app access was paused"),
    ACCESS_RESUMED("app access was resumed"),
    USER_ACCESS_CHANGED("which users and profiles are served changed"),
    USER_SERVICES_STOPPED("apps' services were stopped: those apps may no longer use the server"),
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
    USER_SERVICE_SENT("an app's service was handed to kirizuku"),
    USER_SERVICE_NO_PROVIDER("an app's service could not reach kirizuku to be handed over", failed = true),
    USER_SERVICE_PROVIDER_DEAD("an app's service found kirizuku not answering", failed = true),
    USER_SERVICE_NOT_TAKEN("kirizuku did not take an app's service", failed = true),
    USER_SERVICE_NO_SERVER("kirizuku took an app's service but did not send the server back", failed = true),
    USER_SERVICE_SEND_FAILED("an app's service could not be handed to kirizuku", failed = true),
    USER_SERVICE_SERVER_GONE("an app's service stopped because the server went away"),
}
