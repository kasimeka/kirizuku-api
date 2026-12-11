package rikka.shizuku

import android.content.pm.PackageManager
import android.os.Handler
import rikka.shizuku.protocol.Grant

/** Whether this app may use the server, and asking the user for it. */
public object ShizukuPermission {
    internal val listeners = Listeners<PermissionResultListener>()

    /** Whether this app may use the server; a grant is remembered for as long as the server's binder lives. */
    @JvmStatic
    public fun check(): Grant {
        val known = ServerConnection.permission()
        if (known != null && known.second == Granted && known.first.binder.pingBinder()) return Allowed
        val granted = Shizuku.call { it.checkSelfPermission() }
        if (granted) known?.let { ServerConnection.learn(it.first, Granted) }
        return if (granted) Allowed else Denied
    }

    /** Whether the user denied the app before, so that it should explain itself before asking again. */
    @JvmStatic
    public fun shouldShowRationale(): Boolean {
        val known = ServerConnection.permission()
        return when (known?.second) {
            Granted -> false
            DeniedBefore -> true
            Undecided,
            null -> {
                val rationale = Shizuku.call { it.shouldShowRequestPermissionRationale() }
                if (rationale) known?.let { ServerConnection.learn(it.first, DeniedBefore) }
                rationale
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

    /** Whether the server's process holds [permission]. */
    @JvmStatic
    public fun checkRemote(permission: String): Grant {
        val result = Shizuku.call { it.checkPermission(permission) }
        return if (result == PackageManager.PERMISSION_GRANTED) Allowed else Denied
    }
}
