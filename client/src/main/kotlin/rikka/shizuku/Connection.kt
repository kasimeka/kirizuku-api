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
import rikka.shizuku.protocol.ClientPermission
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

    /** [permission] is what the client has learnt so far, from the server's answer and calls since. */
    data class Ready(override val link: Link, val server: ServerInfo, val permission: ClientPermission) : Connection
}

/** The connection's state machine; every change is a [transition] from the state it was decided on. */
internal object ServerConnection {
    private const val TAG = "Shizuku"

    private val state = AtomicReference<Connection>(Disconnected)

    val current: Connection
        get() = state.get()

    fun receive(binder: IBinder, packageName: String) {
        if (state.get().link?.binder === binder || !isServer(binder)) return

        val link = Link(binder, ::onDied)
        try {
            binder.linkToDeath(link, 0)
        } catch (e: RemoteException) {
            Log.w(TAG, "the server died before it could be attached", e)
            return
        }
        if (!claim(link)) {
            binder.unlinkToDeath(link, 0)
            return
        }

        val attachResult =
            try {
                if (attach(link, packageName)) AttachOutcome.Sent else AttachOutcome.Unsupported
            } catch (e: RemoteException) {
                Log.w(TAG, "the server died while attaching", e)
                AttachOutcome.Failed
            } catch (
                // SecurityException / IllegalStateException from reply.readException() must also disconnect cleanly.
                @Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                Log.w(TAG, "attachApplication threw", e)
                AttachOutcome.Failed
            }
        when (attachResult) {
            AttachOutcome.Sent -> Unit
            AttachOutcome.Unsupported -> {
                Log.e(TAG, "the server refused attachApplication: it is older than API 13")
                disconnectAttaching(link)
            }
            AttachOutcome.Failed -> disconnectAttaching(link)
        }
    }

    /**
     * Makes [link] the one to attach on; false when its binder is being attached already. A server may deliver its
     * binder twice at once, and upstream's fails the second attach of a process.
     */
    private fun claim(link: Link): Boolean {
        while (true) {
            val current = state.get()
            val replaced = current.link
            if (replaced?.binder === link.binder) return false
            if (state.compareAndSet(current, Connection.Attaching(link))) {
                replaced?.let { it.binder.unlinkToDeath(it, 0) }
                return true
            }
        }
    }

    private fun disconnectAttaching(link: Link) {
        if (transition({ it.attachingOn(link) }) { Disconnected }) {
            link.binder.unlinkToDeath(link, 0)
            Shizuku.deadListeners.dispatch { it.onBinderDead() }
        }
    }

    private enum class AttachOutcome {
        Sent,
        Unsupported,
        Failed,
    }

    /** Whether [binder] is a live Shizuku server's; anything else is logged and dropped. */
    private fun isServer(binder: IBinder): Boolean {
        val descriptor =
            try {
                binder.interfaceDescriptor
            } catch (e: RemoteException) {
                Log.w(TAG, "the server died before it could be attached", e)
                return false
            }
        val identity = identify(descriptor)
        if (identity == Foreign) Log.w(TAG, "dropped a binder that is not a Shizuku server: $descriptor")
        return identity != Foreign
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
        val permission = reply.permission ?: ClientPermission.Undecided
        if (transition({ it.attachingOn(link) }) { Connection.Ready(link, reply.server, permission) }) {
            Shizuku.receivedListeners.dispatch { it.onBinderReceived() }
        }
    }

    fun onPermissionResult(link: Link, requestCode: Int, data: Bundle?) {
        if (state.get().link !== link) return
        val grant = data?.let(PermissionDecision::parse)?.grant ?: Grant.Denied
        if (grant == Allowed) learn(link, Granted)
        ShizukuPermission.listeners.dispatch { it.onPermissionResult(requestCode, grant) }
    }

    private fun onDied(link: Link) {
        if (transition({ it.takeIf { state -> state.link === link } }) { Disconnected }) {
            Shizuku.deadListeners.dispatch { it.onBinderDead() }
        }
    }

    /** What the client knows of its permission, and the link that knowledge is about; null before Ready. */
    fun permission(): Pair<Link, ClientPermission>? = (state.get() as? Ready)?.let { it.link to it.permission }

    /** Remembers [permission] for as long as [link] is the server. */
    fun learn(link: Link, permission: ClientPermission) {
        transition({ it.readyOn(link) }) { it.copy(permission = permission) }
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

    private fun Connection.attachingOn(link: Link) = (this as? Attaching)?.takeIf { it.link === link }

    private fun Connection.readyOn(link: Link) = (this as? Ready)?.takeIf { it.link === link }
}

/** What a delivered binder's interface descriptor says it is. */
internal enum class BinderIdentity {
    ShizukuServer,

    /** No descriptor at all, which old servers report. */
    Unnamed,
    Foreign,
}

internal fun identify(descriptor: String?): BinderIdentity =
    when {
        descriptor == Protocol.DESCRIPTOR -> ShizukuServer
        descriptor.isNullOrEmpty() -> Unnamed
        else -> Foreign
    }

/** The server's callbacks for one attach; a callback from an earlier attach finds its link replaced and is dropped. */
private class Application(private val link: Link) : IShizukuApplication.Stub() {
    override fun bindApplication(data: Bundle?) = ServerConnection.onBind(link, data)

    override fun dispatchRequestPermissionResult(requestCode: Int, data: Bundle?) =
        ServerConnection.onPermissionResult(link, requestCode, data)

    // Upstream Sui's confirmation dialog; this client is never asked.
    override fun showPermissionConfirmation(
        requestUid: Int,
        requestPid: Int,
        requestPackageName: String?,
        requestCode: Int,
    ) = Unit
}
