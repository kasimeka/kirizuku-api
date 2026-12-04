package rikka.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import moe.shizuku.server.IShizukuServiceConnection
import rikka.shizuku.protocol.UserServiceId
import rikka.shizuku.protocol.UserServiceOptions
import rikka.shizuku.protocol.UserServiceRemoval
import rikka.shizuku.protocol.UserServiceRemoveRequest
import rikka.shizuku.protocol.UserServiceStart

/** What [UserServices.peek] found. */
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
        val remote = ServiceConnections.of(options.id).also { it.add(connection) }
        Shizuku.call { it.addUserService(remote, options.toBundle(UserServiceStart.Start)) }
    }

    /** Connects [connection] to the service only if it is already running. */
    @JvmStatic
    public fun peek(options: UserServiceOptions, connection: ServiceConnection): UserServicePeek {
        val remote = ServiceConnections.of(options.id).also { it.add(connection) }
        val versionCode = Shizuku.call { it.addUserService(remote, options.toBundle(UserServiceStart.PeekOnly)) }
        return if (versionCode >= 0) UserServicePeek.Running(versionCode) else UserServicePeek.NotRunning
    }

    /** Disconnects every connection to the service; the service keeps running. */
    @JvmStatic
    public fun unbind(id: UserServiceId) {
        val remote = ServiceConnections.remove(id) ?: return
        remote.clear()
        // Servers before 13.4 cannot drop one connection, and keep calling it; clearing it above covers those.
        val server = Shizuku.requireServer()
        val dropsConnections =
            server.version > UNBIND_VERSION || server.version == UNBIND_VERSION && server.patchVersion >= UNBIND_PATCH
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

    private const val UNBIND_VERSION = 13
    private const val UNBIND_PATCH = 4
}

/** One remote connection per service, shared by the app's [ServiceConnection]s to it. */
private object ServiceConnections {
    private val byKey = ConcurrentHashMap<String, RemoteServiceConnection>()

    fun of(id: UserServiceId): RemoteServiceConnection =
        byKey.computeIfAbsent(id.key) { RemoteServiceConnection(id.component) { remove(id, it) } }

    fun remove(id: UserServiceId): RemoteServiceConnection? = byKey.remove(id.key)

    private fun remove(id: UserServiceId, connection: RemoteServiceConnection) {
        byKey.remove(id.key, connection)
    }
}

/** The server's callbacks for one service, passed on to the app's connections on the main thread. */
private class RemoteServiceConnection(
    private val component: ComponentName,
    private val onDead: (RemoteServiceConnection) -> Unit,
) : IShizukuServiceConnection.Stub() {
    private val connections = CopyOnWriteArraySet<ServiceConnection>()
    private val dead = AtomicBoolean(false)

    // Held so that the death link below stays: the link goes with the last reference to the binder.
    @Volatile private var service: IBinder? = null

    fun add(connection: ServiceConnection) {
        connections += connection
    }

    fun clear() = connections.clear()

    override fun connected(service: IBinder?) {
        service ?: return
        this.service = service
        deliver(null) { connections.forEach { it.onServiceConnected(component, service) } }
        try {
            service.linkToDeath(::died, 0)
        } catch (_: RemoteException) {
            died()
        }
    }

    override fun died() {
        if (dead.getAndSet(true)) return
        service = null
        onDead(this)
        deliver(null) {
            connections.forEach { it.onServiceDisconnected(component) }
            connections.clear()
        }
    }
}
