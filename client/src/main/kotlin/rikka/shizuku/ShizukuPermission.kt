package rikka.shizuku

import android.content.pm.PackageManager
import android.os.Handler

/** Whether this app may use the server, and asking the user for it. */
public object ShizukuPermission {
    internal val listeners = Listeners<PermissionResultListener>()

    /** Whether this app may use the server; a grant is remembered for as long as the server's binder lives. */
    @JvmStatic
    public fun check(): Permission {
        val (link, known) = permissionState() ?: (null to PermissionState.UNKNOWN)
        if (known.granted) return Permission.Granted
        val granted = Shizuku.call { it.checkSelfPermission() }
        if (granted && link != null) ServerConnection.updatePermission(link) { it.copy(granted = true) }
        return if (granted) Permission.Granted else Permission.Denied
    }

    /** Whether the user denied the app before, so that it should explain itself before asking again. */
    @JvmStatic
    public fun shouldShowRationale(): Boolean {
        val (link, known) = permissionState() ?: (null to PermissionState.UNKNOWN)
        return when {
            known.granted -> false
            known.shouldShowRationale -> true
            else ->
                Shizuku.call { it.shouldShowRequestPermissionRationale() }
                    .also { rationale ->
                        if (rationale && link != null) {
                            ServerConnection.updatePermission(link) { it.copy(shouldShowRationale = true) }
                        }
                    }
        }
    }

    /** Asks the user; the answer goes to the [addResultListener] listeners with [requestCode]. */
    @JvmStatic public fun request(requestCode: Int): Unit = Shizuku.call { it.requestPermission(requestCode) }

    /** Calls [listener] on [handler] (the main thread when null) with the answers to [request]. */
    @JvmStatic
    @JvmOverloads
    public fun addResultListener(listener: PermissionResultListener, handler: Handler? = null): Unit =
        listeners.add(listener, handler)

    @JvmStatic public fun removeResultListener(listener: PermissionResultListener): Boolean = listeners.remove(listener)

    /** Whether the server's process holds [permission]; a root server holds every one. */
    @JvmStatic
    public fun checkRemote(permission: String): Permission {
        if (Shizuku.server?.uid == ROOT_UID) return Permission.Granted
        val result = Shizuku.call { it.checkPermission(permission) }
        return if (result == PackageManager.PERMISSION_GRANTED) Permission.Granted else Permission.Denied
    }

    private fun permissionState(): Pair<Link, PermissionState>? =
        (ServerConnection.current as? Connection.Ready)?.let { it.link to it.permission }

    private const val ROOT_UID = 0
}
