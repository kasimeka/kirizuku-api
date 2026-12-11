package rikka.shizuku.server

import android.os.IBinder
import android.os.RemoteException
import java.util.concurrent.ConcurrentHashMap
import kirizuku.log.Log
import kirizuku.log.ServerEvent
import moe.shizuku.server.IShizukuApplication
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.Grant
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
                PermissionDecision(grant, Permanent).toBundle(),
            )
        } catch (e: RemoteException) {
            Log.event(ServerEvent.PermissionResultUndelivered(packageName, id.uid, e))
        }
    }
}

/** The attached clients, each until its process dies. */
public class Clients(private val onClientDied: (ClientId) -> Unit = {}) {
    /** A client and the link that removes it when its process dies. */
    private class Entry(val client: Client, val death: IBinder.DeathRecipient)

    private val byId = ConcurrentHashMap<ClientId, Entry>()

    public fun find(uid: Int, pid: Int): Client? = byId[ClientId(uid, pid)]?.client

    public fun ofUid(uid: Int): List<Client> = byId.values.map { it.client }.filter { it.id.uid == uid }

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
        val binder = application.asBinder()
        // Removes the entry only while it is still this attach's: a re-attach brings a death link of its own.
        val death =
            object : IBinder.DeathRecipient {
                override fun binderDied() {
                    var removed = false
                    byId.computeIfPresent(id) { _, current ->
                        if (current.death === this) {
                            removed = true
                            null
                        } else {
                            current
                        }
                    }
                    if (removed) onClientDied(id)
                }
            }
        var replaced: Entry? = null
        val entry =
            checkNotNull(
                byId.compute(id) { _, existing ->
                    replaced = existing
                    val client =
                        existing?.client?.copy(packageName = packageName, api = api, application = application)
                            ?: Client(id, packageName, api, application, allowed)
                    Entry(client, death)
                }
            )
        replaced?.let { it.client.application.asBinder().unlinkToDeath(it.death, 0) }
        try {
            binder.linkToDeath(death, 0)
        } catch (_: RemoteException) {
            Log.event(ServerEvent.ClientDiedAttaching(packageName, id.uid))
            death.binderDied()
            return null
        }
        return entry.client
    }

    /** Sets whether [id] is allowed; false when it is not attached. */
    public fun setAllowed(id: ClientId, allowed: Boolean): Boolean =
        byId.computeIfPresent(id) { _, entry -> Entry(entry.client.copy(allowed = allowed), entry.death) } != null
}
