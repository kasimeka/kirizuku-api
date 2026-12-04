package rikka.shizuku

import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import java.util.concurrent.atomic.AtomicReference
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuService
import rikka.shizuku.protocol.AttachRequest
import rikka.shizuku.protocol.BindReply
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.Grant
import rikka.shizuku.protocol.PermissionDecision
import rikka.shizuku.protocol.Protocol
import rikka.shizuku.protocol.ServerInfo
import rikka.shizuku.protocol.Transactions

/** One server binder, watched for its death; states that hold the same link are about the same binder. */
internal class Link(val binder: IBinder, private val onDied: (Link) -> Unit) : IBinder.DeathRecipient {
    val service: IShizukuService = IShizukuService.Stub.asInterface(binder)

    override fun binderDied() = onDied(this)
}

/** The client's connection to a server: one value, replaced whole, so no reader sees half of a change. */
internal sealed interface Connection {
    val link: Link?

    data object Disconnected : Connection {
        override val link: Link? = null
    }

    /** attachApplication was sent; the server's bindApplication has not come yet. */
    data class Attaching(override val link: Link) : Connection

    data class Ready(override val link: Link, val server: ServerInfo, val permission: PermissionState) : Connection
}

/** What the client knows of its own permission; each part, once true, stays true for the binder's life. */
internal data class PermissionState(val granted: Boolean, val shouldShowRationale: Boolean) {
    companion object {
        val UNKNOWN = PermissionState(granted = false, shouldShowRationale = false)
    }
}

/** The connection's state machine; every change is a [transition] from the state it was decided on. */
internal object ServerConnection {
    private const val TAG = "Shizuku"

    private val state = AtomicReference<Connection>(Connection.Disconnected)

    val current: Connection
        get() = state.get()

    fun receive(binder: IBinder, packageName: String) {
        if (state.get().link?.binder === binder) return

        val link = Link(binder, ::onDied)
        state.getAndSet(Connection.Attaching(link)).link?.let { it.binder.unlinkToDeath(it, 0) }
        val attached =
            try {
                binder.linkToDeath(link, 0)
                attach(link, packageName)
            } catch (e: RemoteException) {
                Log.w(TAG, "attaching to a dead server", e)
                false
            }
        if (!attached) {
            Log.e(TAG, "the server refused attachApplication: it is older than API 13")
            if (transition({ it.attachingOn(link) }) { Connection.Disconnected }) binder.unlinkToDeath(link, 0)
        }
    }

    /** attachApplication, by hand: an older server answers false for a code it does not know, rather than failing. */
    private fun attach(link: Link, packageName: String): Boolean {
        val args = AttachRequest(packageName, ClientApi.Versioned(Protocol.SERVER_VERSION)).toBundle()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Protocol.DESCRIPTOR)
            data.writeStrongBinder(Application(link).asBinder())
            data.writeInt(1)
            args.writeToParcel(data, 0)
            val known = link.binder.transact(Transactions.ATTACH_APPLICATION, data, reply, 0)
            reply.readException()
            return known
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    fun onBind(link: Link, data: Bundle?) {
        val reply = data?.let(BindReply::parse)
        if (reply == null) {
            Log.e(TAG, "bindApplication without the server's identity")
            return
        }
        val permission =
            reply.permission?.let { PermissionState(it.granted, it.shouldShowRationale) } ?: PermissionState.UNKNOWN
        if (transition({ it.attachingOn(link) }) { Connection.Ready(link, reply.server, permission) }) {
            Shizuku.receivedListeners.dispatch { it.onBinderReceived() }
        }
    }

    fun onPermissionResult(link: Link, requestCode: Int, data: Bundle?) {
        val grant = data?.let(PermissionDecision::parse)?.grant ?: Grant.Denied
        val permission = if (grant == Grant.Allowed) Permission.Granted else Permission.Denied
        if (permission == Permission.Granted) updatePermission(link) { it.copy(granted = true) }
        ShizukuPermission.listeners.dispatch { it.onPermissionResult(requestCode, permission) }
    }

    private fun onDied(link: Link) {
        if (transition({ it.takeIf { state -> state.link === link } }) { Connection.Disconnected }) {
            Shizuku.deadListeners.dispatch { it.onBinderDead() }
        }
    }

    fun updatePermission(link: Link, change: (PermissionState) -> PermissionState) {
        transition({ it.readyOn(link) }) { it.copy(permission = change(it.permission)) }
    }

    /**
     * Replaces the state with [next] of what [match] finds in it; false, changing nothing, once [match] finds nothing
     * because another change came first.
     */
    private inline fun <T : Connection> transition(match: (Connection) -> T?, next: (T) -> Connection): Boolean {
        while (true) {
            val current = state.get()
            val matched = match(current) ?: return false
            if (state.compareAndSet(current, next(matched))) return true
        }
    }

    private fun Connection.attachingOn(link: Link) = (this as? Connection.Attaching)?.takeIf { it.link === link }

    private fun Connection.readyOn(link: Link) = (this as? Connection.Ready)?.takeIf { it.link === link }
}

/** The server's callbacks for one attach; a callback from an earlier attach finds its link replaced and is dropped. */
private class Application(private val link: Link) : IShizukuApplication.Stub() {
    override fun bindApplication(data: Bundle?) = ServerConnection.onBind(link, data)

    override fun dispatchRequestPermissionResult(requestCode: Int, data: Bundle?) =
        ServerConnection.onPermissionResult(link, requestCode, data)

    // The upstream manager's confirmation dialog under a root server; this client is never asked.
    override fun showPermissionConfirmation(
        requestUid: Int,
        requestPid: Int,
        requestPackageName: String?,
        requestCode: Int,
    ) = Unit
}
