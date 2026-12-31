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
import rikka.shizuku.protocol.UserServiceRemoveRequest

public sealed interface UserServicePeek {
    public data class Running(val versionCode: Int) : UserServicePeek

    public data object NotRunning : UserServicePeek
}

/**
 * User services: an app's own class, run by the server in a process of its own with the server's identity (shell under
 * adb), and bound to like a bound service.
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
        remote.expectService()
        Shizuku.call { it.addUserService(remote, options.toBundle(Start)) }
    }

    /** Connects [connection] to the service only if it is already running. */
    @JvmStatic
    public fun peek(options: UserServiceOptions, connection: ServiceConnection): UserServicePeek {
        val remote = ServiceConnections.connect(options.id, connection)
        val versionCode = Shizuku.call { it.addUserService(remote, options.toBundle(PeekOnly)) }
        return if (versionCode == NOT_RUNNING) NotRunning else UserServicePeek.Running(versionCode)
    }

    /** Disconnects every connection to the service; the service keeps running. */
    @JvmStatic
    public fun unbind(id: UserServiceId) {
        // Servers before 13.4 cannot drop one connection and keep calling it; clearing it locally covers those.
        val dropsConnections = Shizuku.requireServer().atLeast(UNBIND_VERSION, UNBIND_PATCH)
        val remote = ServiceConnections.disconnect(id) ?: return
        if (dropsConnections) {
            Shizuku.call {
                it.removeUserService(remote, UserServiceRemoveRequest(id, Disconnect).toBundle())
            }
        }
    }

    /** Stops the service: the server sends it destroy and forgets it. */
    @JvmStatic
    public fun remove(id: UserServiceId) {
        Shizuku.call { it.removeUserService(null, UserServiceRemoveRequest(id, Stop).toBundle()) }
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
        data class Connected(val service: IBinder, val death: IBinder.DeathRecipient, val next: Next) : State

        data object Closed : State
    }

    /** What follows the service that is connected, once it dies. */
    private enum class Next {
        Nothing,

        /** The app bound again since: the server connects this one, or another it starts in its place. */
        AnotherService,
    }

    // Guarded by this; the app's connections are only called outside it, on the main thread.
    private var state: State = Waiting
    private val connections = mutableSetOf<ServiceConnection>()

    /** Adds [connection]; false once closed, when it must go to a new remote connection instead. */
    @Synchronized
    fun add(connection: ServiceConnection): Boolean {
        if (state == Closed) return false
        connections += connection
        return true
    }

    /** The app is about to bind: should the service that is connected be on its way out, another will come. */
    @Synchronized
    fun expectService() {
        (state as? Connected)?.let { state = it.copy(next = AnotherService) }
    }

    /** Stops passing anything on; the app's connections hear nothing more. */
    fun close() {
        val previous = synchronized(this) { state.also { closeLocked() } }
        (previous as? Connected)?.let { it.service.unlinkToDeath(it.death, 0) }
    }

    override fun connected(service: IBinder?) {
        service ?: return
        val death = IBinder.DeathRecipient { onServiceDied(service) }
        // Linked before it is published, so that whoever closes this has a link to take away.
        try {
            service.linkToDeath(death, 0)
        } catch (_: RemoteException) {
            died()
            return
        }
        publish(service, death)
    }

    private fun publish(service: IBinder, death: IBinder.DeathRecipient) {
        val (previous, notify) =
            synchronized(this) {
                val previous = state
                if (previous != Closed) state = State.Connected(service, death, Nothing)
                previous to connections.toList()
            }
        if (previous == Closed) {
            service.unlinkToDeath(death, 0)
            return
        }
        (previous as? Connected)?.let { it.service.unlinkToDeath(it.death, 0) }
        // It died before it was published, when its death found nothing to disconnect.
        if (service.isBinderAlive) {
            deliver(null) { notify.forEach { it.onServiceConnected(component, service) } }
        } else {
            onServiceDied(service)
        }
    }

    override fun died() = disconnect { true }

    /** Only the death of the binder that is connected now: an earlier one's is old news. */
    private fun onServiceDied(service: IBinder) = disconnect { it is Connected && it.service === service }

    private fun disconnect(applies: (State) -> Boolean) {
        val notify =
            synchronized(this) {
                val previous = state
                if (previous == Closed || !applies(previous)) return
                connections.toList().also {
                    if ((previous as? Connected)?.next == AnotherService) state = Waiting else closeLocked()
                }
            }
        if (synchronized(this) { state == Closed }) onClosed(this)
        deliver(null) { notify.forEach { it.onServiceDisconnected(component) } }
    }

    private fun closeLocked() {
        state = Closed
        connections.clear()
    }
}
