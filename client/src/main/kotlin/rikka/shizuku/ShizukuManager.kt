package rikka.shizuku

import android.os.Bundle
import android.os.IBinder
import rikka.shizuku.protocol.PermissionDecision

/** The calls only the manager may make; the server refuses them from anyone else. */
public object ShizukuManager {
    /** Stops the server. */
    @JvmStatic public fun exit(): Unit = Shizuku.call { it.exit() }

    /** Hands a started user service's binder to the server, with the token it was started with. */
    @JvmStatic
    public fun attachUserService(binder: IBinder, options: Bundle): Unit = Shizuku.call {
        it.attachUserService(binder, options)
    }

    /** The user's answer to a permission request the server forwarded. */
    @JvmStatic
    public fun dispatchPermissionConfirmationResult(
        requestUid: Int,
        requestPid: Int,
        requestCode: Int,
        decision: PermissionDecision,
    ): Unit = Shizuku.call {
        it.dispatchPermissionConfirmationResult(requestUid, requestPid, requestCode, decision.toBundle())
    }

    /** The [rikka.shizuku.protocol.PermissionFlags] of [uid] within [mask]. */
    @JvmStatic public fun getFlagsForUid(uid: Int, mask: Int): Int = Shizuku.call { it.getFlagsForUid(uid, mask) }

    /** Sets the [rikka.shizuku.protocol.PermissionFlags] of [uid] within [mask]. */
    @JvmStatic
    public fun updateFlagsForUid(uid: Int, mask: Int, value: Int): Unit = Shizuku.call {
        it.updateFlagsForUid(uid, mask, value)
    }
}
