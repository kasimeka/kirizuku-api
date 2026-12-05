package rikka.shizuku

import android.os.Handler
import android.os.IBinder
import android.os.RemoteException
import moe.shizuku.server.IShizukuService
import rikka.shizuku.protocol.ServerInfo

/** A binder call to the server failed: the server died, or the call could not be delivered. */
public class ShizukuCallException(cause: RemoteException) : RuntimeException(cause)

/**
 * The client side of a Shizuku server, API 13 or later.
 *
 * The server's binder arrives through ShizukuProvider (or [onBinderReceived]); the client attaches to it, and the
 * server answers with who it is and whether the app may use it. Until it answers, [server] is null and [pingBinder]
 * false; calls made before any binder arrives throw IllegalStateException.
 */
public object Shizuku {
    internal val receivedListeners = Listeners<BinderReceivedListener>()
    internal val deadListeners = Listeners<BinderDeadListener>()

    /** The server's binder while attaching or attached; normal apps should not need it. */
    @JvmStatic
    public val binder: IBinder?
        get() = ServerConnection.current.link?.binder

    /** Who the server is, once it has answered the attach. */
    @JvmStatic
    public val server: ServerInfo?
        get() = (ServerConnection.current as? Connection.Ready)?.server

    @JvmStatic public fun requireServer(): ServerInfo = checkNotNull(server) { "the server has not answered yet" }

    /** Whether the server has answered the attach and its binder is alive. */
    @JvmStatic
    public fun pingBinder(): Boolean =
        (ServerConnection.current as? Connection.Ready)?.link?.binder?.pingBinder() == true

    /** Attaches to the server behind [binder] on behalf of [packageName], replacing any previous server. */
    @JvmStatic
    public fun onBinderReceived(binder: IBinder, packageName: String): Unit =
        ServerConnection.receive(binder, packageName)

    /**
     * Calls [listener] on [handler] (the main thread when null) whenever a server answers the attach: again after the
     * server restarts, for instance.
     */
    @JvmStatic
    @JvmOverloads
    public fun addBinderReceivedListener(
        listener: BinderReceivedListener,
        delivery: Delivery = Delivery.FutureOnly,
        handler: Handler? = null,
    ) {
        // Checked before adding, so an answer that lands in between is missed rather than delivered twice.
        if (delivery == Delivery.IncludeCurrent && ServerConnection.current is Connection.Ready) {
            deliver(handler) { listener.onBinderReceived() }
        }
        receivedListeners.add(listener, handler)
    }

    @JvmStatic
    public fun removeBinderReceivedListener(listener: BinderReceivedListener): Boolean =
        receivedListeners.remove(listener)

    /**
     * Calls [listener] on [handler] (the main thread when null) when the server's binder dies or refuses the attach.
     */
    @JvmStatic
    @JvmOverloads
    public fun addBinderDeadListener(listener: BinderDeadListener, handler: Handler? = null): Unit =
        deadListeners.add(listener, handler)

    @JvmStatic
    public fun removeBinderDeadListener(listener: BinderDeadListener): Boolean = deadListeners.remove(listener)

    /**
     * Starts [command] on the server, as its uid, with [environment] (`NAME=value` entries; the server's own when null)
     * in [directory] (the server's when null).
     */
    @JvmStatic
    @JvmOverloads
    public fun newProcess(
        command: List<String>,
        environment: List<String>? = null,
        directory: String? = null,
    ): RemoteProcess =
        RemoteProcess(call { it.newProcess(command.toTypedArray(), environment?.toTypedArray(), directory) })

    /** The service of the attaching or attached server; throws before any binder is received. */
    internal fun requireService(): IShizukuService =
        checkNotNull(ServerConnection.current.link) { "the server's binder has not been received" }.service

    /** A server call, its transport failure turned into [ShizukuCallException]. */
    internal inline fun <T> call(block: (IShizukuService) -> T): T =
        try {
            block(requireService())
        } catch (e: RemoteException) {
            throw ShizukuCallException(e)
        }
}
