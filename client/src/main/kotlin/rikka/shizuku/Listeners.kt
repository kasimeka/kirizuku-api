package rikka.shizuku

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

public fun interface BinderReceivedListener {
    public fun onBinderReceived()
}

public fun interface BinderDeadListener {
    public fun onBinderDead()
}

public fun interface PermissionResultListener {
    /** [requestCode] is the one passed to [Shizuku.requestPermission]. */
    public fun onPermissionResult(requestCode: Int, permission: Permission)
}

public enum class Permission {
    Granted,
    Denied,
}

/** Whether a binder-received listener also hears of the binder that is already there. */
public enum class Delivery {
    /** Only binders received after the listener is added. */
    FutureOnly,

    /** Also the current binder, at once, when there is one. */
    IncludeCurrent,
}

/** Listeners and the handler each is called on; null calls it on the main thread. */
internal class Listeners<L : Any> {
    private class Entry<L>(val listener: L, val handler: Handler?)

    private val entries = CopyOnWriteArrayList<Entry<L>>()

    fun add(listener: L, handler: Handler?) {
        entries += Entry(listener, handler)
    }

    fun remove(listener: L): Boolean = entries.removeIf { it.listener === listener }

    fun dispatch(call: (L) -> Unit) {
        entries.forEach { entry -> deliver(entry.handler) { call(entry.listener) } }
    }
}

// Lazy: a process such as rish's prepares its main looper after loading this library.
private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

/** Runs [action] on [handler], or on the main thread: at once when already there. */
internal fun deliver(handler: Handler?, action: Runnable) {
    when {
        handler != null -> handler.post(action)
        Looper.myLooper() == Looper.getMainLooper() -> action.run()
        else -> mainHandler.post(action)
    }
}
