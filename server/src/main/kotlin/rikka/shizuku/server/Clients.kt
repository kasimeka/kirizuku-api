package rikka.shizuku.server

import android.os.IBinder
import android.os.RemoteException
import java.util.concurrent.ConcurrentHashMap
import moe.shizuku.server.IShizukuApplication
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.Grant
import rikka.shizuku.protocol.GrantDuration
import rikka.shizuku.protocol.PermissionDecision

/** A process of an app: clients are known by the uid and pid they attached from. */
public data class ClientId(val uid: Int, val pid: Int)

/** An attached client process, as of its last change; [Clients] replaces it whole. */
public data class Client(
    val id: ClientId,
    val packageName: String,
    val api: ClientApi,
    val application: IShizukuApplication,
    val allowed: Boolean,
) {
    /** Tells the client the answer to its [requestCode]; a client that died meanwhile is skipped. */
    public fun dispatchPermissionResult(requestCode: Int, grant: Grant) {
        try {
            application.dispatchRequestPermissionResult(
                requestCode,
                PermissionDecision(grant, GrantDuration.Permanent).toBundle(),
            )
        } catch (e: RemoteException) {
            LOGGER.w(e, "dispatchRequestPermissionResult to %s (uid %d, pid %d)", packageName, id.uid, id.pid)
        }
    }

    private companion object {
        val LOGGER = Logger("Client")
    }
}

/** The attached clients, each until its process dies. */
public class Clients {
    private val byId = ConcurrentHashMap<ClientId, Client>()

    public fun find(uid: Int, pid: Int): Client? = byId[ClientId(uid, pid)]

    public fun ofUid(uid: Int): List<Client> = byId.values.filter { it.id.uid == uid }

    /**
     * Attaches a process, or re-attaches one with its new callbacks, keeping what it was allowed; null when the process
     * died before it could be watched.
     */
    public fun attach(
        id: ClientId,
        packageName: String,
        api: ClientApi,
        application: IShizukuApplication,
        allowed: Boolean,
    ): Client? {
        val client =
            byId[id]?.copy(packageName = packageName, api = api, application = application)
                ?: Client(id, packageName, api, application, allowed)
        val binder: IBinder = application.asBinder()
        try {
            binder.linkToDeath({ byId.remove(id, byId[id]?.takeIf { it.application === application }) }, 0)
        } catch (e: RemoteException) {
            LOGGER.w(e, "%s (uid %d, pid %d) died while attaching", packageName, id.uid, id.pid)
            return null
        }
        byId[id] = client
        return client
    }

    /** Sets whether [id] is allowed; false when it is not attached. */
    public fun setAllowed(id: ClientId, allowed: Boolean): Boolean =
        byId.computeIfPresent(id) { _, client -> client.copy(allowed = allowed) } != null

    private companion object {
        val LOGGER = Logger("Clients")
    }
}
