package rikka.shizuku

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import rikka.shizuku.protocol.BinderDelivery
import rikka.shizuku.protocol.deliveredBinder
import rikka.shizuku.protocol.deliveryBundle

/**
 * Receives the server's binder: the server calls this provider when the app's process starts, and when the server
 * itself starts. Declare it in the app's manifest:
 * ```
 * <provider
 *     android:name="rikka.shizuku.ShizukuProvider"
 *     android:authorities="${applicationId}.shizuku"
 *     android:exported="true"
 *     android:multiprocess="false"
 *     android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />
 * ```
 *
 * The permission must be one the shell holds and apps do not, so that only the app itself and the server reach it;
 * exported, so that the server can; and not multiprocess, since the server knows the app by its first process.
 *
 * An app with more processes calls [enableMultiProcessSupport] early in each, and [requestBinderForNonProviderProcess]
 * in the ones without the provider.
 */
public open class ShizukuProvider : ContentProvider() {
    override fun attachInfo(context: Context, info: ProviderInfo) {
        super.attachInfo(context, info)
        check(!info.multiprocess) { "android:multiprocess must be false" }
        check(info.exported) { "android:exported must be true" }
        processRole = ProcessRole.Provider
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        when (method) {
            BinderDelivery.METHOD_SEND_BINDER -> {
                requireBinderCaller()
                extras?.let(::receiveBinder)
            }
            BinderDelivery.METHOD_GET_BINDER -> {
                requireBinderCaller()
                Shizuku.binder?.takeIf { it.pingBinder() }?.let(::deliveryBundle)
            }
            else -> null
        }

    private fun requireBinderCaller() {
        val calling = Binder.getCallingUid()
        val own = checkNotNull(Uid.of(Process.myUid())) { "a process's own uid is never negative" }
        if (Uid.of(calling)?.let { mayExchangeBinder(it, own) } != true) {
            throw SecurityException("uid $calling may not exchange the Shizuku binder with this app")
        }
    }

    /** The server's binder; the reply, even empty, tells the server it arrived. */
    private fun receiveBinder(extras: Bundle): Bundle {
        val context = checkNotNull(context) { "called before attachInfo" }
        val binder = extras.deliveredBinder()
        when {
            Shizuku.binder?.pingBinder() == true -> Log.d(TAG, "sendBinder while a live binder is attached")
            binder == null -> Log.w(TAG, "sendBinder without a binder")
            else -> {
                Shizuku.onBinderReceived(binder, context.packageName)
                if (multiProcess == MultiProcess.On) {
                    val intent =
                        Intent(BinderDelivery.ACTION_BINDER_RECEIVED)
                            .putExtras(deliveryBundle(binder))
                            .setPackage(context.packageName)
                    context.sendBroadcast(intent, broadcastPermission(context))
                }
            }
        }
        return Bundle()
    }

    final override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    final override fun getType(uri: Uri): String? = null

    final override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    final override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    final override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private enum class MultiProcess {
        Off,
        On,
    }

    private enum class ProcessRole {
        Provider,
        Other,
    }

    public companion object {
        private const val TAG = "ShizukuProvider"

        @Volatile private var multiProcess = MultiProcess.Off
        @Volatile private var processRole = ProcessRole.Other
        private val receiverRegistered = AtomicBoolean(false)

        /** Shares the binder with the app's other processes; call it as early as possible in every process. */
        @JvmStatic
        public fun enableMultiProcessSupport(isProviderProcess: Boolean) {
            multiProcess = MultiProcess.On
            if (isProviderProcess) processRole = ProcessRole.Provider
        }

        /**
         * In a process without the provider, takes the binder from the provider's process now and whenever it receives
         * a new one. Needs [enableMultiProcessSupport] in both processes.
         */
        @JvmStatic
        public fun requestBinderForNonProviderProcess(context: Context) {
            if (processRole == ProcessRole.Provider) return
            // The application context: an activity's would be kept alive for as long as the process lives.
            if (receiverRegistered.compareAndSet(false, true)) {
                registerBinderReceiver(context.applicationContext ?: context)
            }

            val reply =
                try {
                    context.contentResolver.call(
                        Uri.parse("content://${BinderDelivery.authority(context.packageName)}"),
                        BinderDelivery.METHOD_GET_BINDER,
                        null,
                        Bundle(),
                    )
                } catch (
                    // Whatever the provider's process throws comes back here; none of it is this process's to handle.
                    @Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                    Log.w(TAG, "the provider's process has no binder to share", e)
                    null
                }
            reply?.deliveredBinder()?.let { Shizuku.onBinderReceived(it, context.packageName) }
        }
    }
}

internal fun registerBinderReceiver(context: Context) {
    val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                intent.extras?.deliveredBinder()?.let { Shizuku.onBinderReceived(it, context.packageName) }
            }
        }
    val filter = IntentFilter(BinderDelivery.ACTION_BINDER_RECEIVED)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.registerReceiver(receiver, filter, broadcastPermission(context), null, Context.RECEIVER_NOT_EXPORTED)
    } else {
        registerPermissionGuardedReceiver(context, receiver, filter)
    }
}

// Before API 33 a receiver cannot be registered as not exported; the signature permission keeps other apps out instead.
@SuppressLint("UnspecifiedRegisterReceiverFlag")
private fun registerPermissionGuardedReceiver(context: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
    context.registerReceiver(receiver, filter, broadcastPermission(context), null)
}

/** The signature permission this library's manifest declares for the app. */
internal fun broadcastPermission(context: Context) = "${context.packageName}.permission.SHIZUKU_BINDER_RECEIVED"
