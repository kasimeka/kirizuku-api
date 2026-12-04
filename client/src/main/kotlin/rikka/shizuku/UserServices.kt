package rikka.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import java.util.concurrent.ConcurrentHashMap
import moe.shizuku.server.IShizukuServiceConnection
import rikka.shizuku.protocol.UserServiceId
import rikka.shizuku.protocol.UserServiceKey
import rikka.shizuku.protocol.UserServiceOptions
import rikka.shizuku.protocol.UserServiceRemoval
import rikka.shizuku.protocol.UserServiceRemoveRequest
import rikka.shizuku.protocol.UserServiceStart

public sealed interface UserServicePeek {
    public data class Running(val versionCode: Int) : UserServicePeek

    public data object NotRunning : UserServicePeek
}

/**
 * User services: an app's own class, run by the server in a process of its own with the server's identity (root, or
 * shell under adb), and bound to like a bound service.
 *
 * The service class implements the app's AIDL interface and has a constructor taking a [android.content.Context], or
 * none. The server never kills it on unbind: when it is removed the server sends it
 * [rikka.shizuku.protocol.Transactions.USER_SERVICE_DESTROY] (`destroy() = 16777114` in AIDL), and the service cleans
 * up and exits. Every user service dies with the server.
 */
public object UserServices {
    /** Starts the service when it is not running, and connects [connection] to it. */
    @JvmStatic
    public fun bind(options: UserServiceOptions, connection: ServiceConnection) {
        val remote = ServiceConnections.connect(options.id, connection)
        Shizuku.call { it.addUserService(remote, options.toBundle(UserServiceStart.Start)) }
    }

    /** Connects [connection] to the service only if it is already running. */
    @JvmStatic
    public fun peek(options: UserServiceOptions, connection: ServiceConnection): UserServicePeek {
        val remote = ServiceConnections.connect(options.id, connection)
        val versionCode = Shizuku.call { it.addUserService(remote, options.toBundle(UserServiceStart.PeekOnly)) }
        return if (versionCode == NOT_RUNNING) UserServicePeek.NotRunning else UserServicePeek.Running(versionCode)
    }

    /** Disconnects every connection to the service; the service keeps running. */
    @JvmStatic
    public fun unbind(id: UserServiceId) {
        // Servers before 13.4 cannot drop one connection and keep calling it; clearing it locally covers those.
        val dropsConnections = Shizuku.requireServer().atLeast(UNBIND_VERSION, UNBIND_PATCH)
        val remote = ServiceConnections.disconnect(id) ?: return
        if (dropsConnections) {
            Shizuku.call {
                it.removeUserService(remote, UserServiceRemoveRequest(id, UserServiceRemoval.Disconnect).toBundle())
            }
        }
    }

    /** Stops the service: the server sends it destroy and forgets it. */
    @JvmStatic
    public fun remove(id: UserServiceId) {
        Shizuku.call { it.removeUserService(null, UserServiceRemoveRequest(id, UserServiceRemoval.Stop).toBundle()) }
    }

    /** What a v13 server answers a peek with when the service is not running. */
    private const val NOT_RUNNING = -1
    private const val UNBIND_VERSION = 13
    private const val UNBIND_PATCH = 4
}

/** One remote connection per service, shared by the app's [ServiceConnection]s to it. */
private object ServiceConnections {
    private val byKey = ConcurrentHashMap<UserServiceKey, RemoteServiceConnection>()

    /** Adds [connection] to the service's live remote connection, made anew when there is none or it died. */
    fun connect(id: UserServiceId, connection: ServiceConnection): RemoteServiceConnection =
        checkNotNull(
            byKey.compute(id.key) { _, existing ->
                existing?.takeIf { it.add(connection) }
                    ?: RemoteServiceConnection(id.component) { byKey.remove(id.key, it) }.also { it.add(connection) }
            }
        )

    /** Takes the service's remote connection out of use, and drops the app's connections from it. */
    fun disconnect(id: UserServiceId): RemoteServiceConnection? = byKey.remove(id.key)?.also { it.close() }
}

/** The server's callbacks for one service, passed on to the app's connections on the main thread. */
private class RemoteServiceConnection(
    private val component: ComponentName,
    private val onClosed: (RemoteServiceConnection) -> Unit,
) : IShizukuServiceConnection.Stub() {
    private sealed interface State {
        data object Waiting : State

        /** The binder is held so that its death link stays: the link goes with the last reference to the binder. */
        data class Connected(val service: IBinder, val death: IBinder.DeathRecipient) : State

        data object Closed : State
    }

    // Guarded by this; the app's connections are only called outside it, on the main thread.
    private var state: State = State.Waiting
    private val connections = mutableSetOf<ServiceConnection>()

    /** Adds [connection]; false once closed, when it must go to a new remote connection instead. */
    @Synchronized
    fun add(connection: ServiceConnection): Boolean {
        if (state == State.Closed) return false
        connections += connection
        return true
    }

    /** Stops passing anything on; the app's connections hear nothing more. */
    fun close() {
        val previous = synchronized(this) { state.also { closeLocked() } }
        (previous as? State.Connected)?.let { it.service.unlinkToDeath(it.death, 0) }
    }

    override fun connected(service: IBinder?) {
        service ?: return
        val death = IBinder.DeathRecipient { onServiceDied(service) }
        val (previous, notify) =
            synchronized(this) {
                val previous = state
                if (previous == State.Closed) return
                state = State.Connected(service, death)
                previous to connections.toList()
            }
        (previous as? State.Connected)?.let { it.service.unlinkToDeath(it.death, 0) }
        try {
            service.linkToDeath(death, 0)
        } catch (_: RemoteException) {
            onServiceDied(service)
            return
        }
        deliver(null) { notify.forEach { it.onServiceConnected(component, service) } }
    }

    override fun died() = disconnect { true }

    /** Only the death of the binder that is connected now: an earlier one's is old news. */
    private fun onServiceDied(service: IBinder) = disconnect { it is State.Connected && it.service === service }

    private fun disconnect(applies: (State) -> Boolean) {
        val notify =
            synchronized(this) {
                if (state == State.Closed || !applies(state)) return
                connections.toList().also { closeLocked() }
            }
        onClosed(this)
        deliver(null) { notify.forEach { it.onServiceDisconnected(component) } }
    }

    private fun closeLocked() {
        state = State.Closed
        connections.clear()
    }
}
