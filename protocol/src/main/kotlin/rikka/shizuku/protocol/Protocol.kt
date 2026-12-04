package rikka.shizuku.protocol

import android.os.IBinder

/**
 * The wire protocol between Shizuku servers and the apps that use them. Every value here is fixed by apps built against
 * upstream Shizuku-API and by the upstream servers this library talks to; changing one breaks them.
 */
public object Protocol {
    /** The server API this library implements, and the patch level of its behaviour. */
    public const val SERVER_VERSION: Int = 13
    public const val SERVER_PATCH_VERSION: Int = 6

    /** IShizukuService's descriptor, also the interface token of every hand-written transaction below. */
    public const val DESCRIPTOR: String = "moe.shizuku.server.IShizukuService"
}

/** Transaction codes outside IShizukuService.aidl's generated stub. */
public object Transactions {
    /** Forwards a transaction to another binder as the server (the client's ShizukuBinderWrapper). */
    public const val TRANSACT_REMOTE: Int = IBinder.FIRST_CALL_TRANSACTION

    /** attachApplication as API 11 and 12 clients send it: their binder and a package name, no Bundle. */
    public const val ATTACH_APPLICATION_V11: Int = 14

    /** attachApplication = 17 in IShizukuService.aidl, sent by hand so the client can tell an older server. */
    public const val ATTACH_APPLICATION: Int = IBinder.FIRST_CALL_TRANSACTION + 17

    /** Sent to a user service when it is removed: `destroy() = 16777114` in the app's own AIDL. */
    public const val USER_SERVICE_DESTROY: Int = 16_777_115

    /** The first of the remote shell's transactions on the server binder: kish's, and upstream rish's before it. */
    public const val SHELL_FIRST: Int = 30_000
}

/** The per-uid flags the manager reads and writes with getFlagsForUid and updateFlagsForUid. */
public object PermissionFlags {
    public const val ALLOWED: Int = 1 shl 1
    public const val DENIED: Int = 1 shl 2
    public const val MASK_PERMISSION: Int = ALLOWED or DENIED

    /** The decision [flags] hold, or null when they hold none. */
    @JvmStatic
    public fun grantOf(flags: Int): Grant? =
        when {
            flags and ALLOWED != 0 -> Grant.Allowed
            flags and DENIED != 0 -> Grant.Denied
            else -> null
        }

    /** The flags that hold [grant]; null holds none. */
    @JvmStatic
    public fun flagsOf(grant: Grant?): Int =
        when (grant) {
            Grant.Allowed -> ALLOWED
            Grant.Denied -> DENIED
            null -> 0
        }
}

/** How the server hands its binder to an app: a call on the app's own content provider. */
public object BinderDelivery {
    /** The permission an app declares to be a client; the server hands its binder to every app that asks for it. */
    public const val PERMISSION: String = "moe.shizuku.manager.permission.API_V23"

    /** Meta-data an app sets to say it speaks API 3 or later. */
    public const val META_DATA_V3_SUPPORT: String = "moe.shizuku.client.V3_SUPPORT"

    /** Provider call from the server: extras hold the binder under [EXTRA_BINDER]. */
    public const val METHOD_SEND_BINDER: String = "sendBinder"

    /** Provider call from the app's other processes, which reads the binder the provider's process holds. */
    public const val METHOD_GET_BINDER: String = "getBinder"

    /** Broadcast from the provider's process to the app's other processes when it receives the binder. */
    public const val ACTION_BINDER_RECEIVED: String = "moe.shizuku.api.action.BINDER_RECEIVED"

    /** The Bundle key of the [moe.shizuku.api.BinderContainer] that carries a binder. */
    public const val EXTRA_BINDER: String = "moe.shizuku.privileged.api.intent.extra.BINDER"

    /** The upstream manager's application id. */
    public const val MANAGER_APPLICATION_ID: String = "moe.shizuku.privileged.api"

    /** The authority of a package's binder provider. */
    public fun authority(packageName: String): String = "$packageName.shizuku"
}
