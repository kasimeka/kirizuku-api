package rikka.shizuku

import android.os.IBinder
import rikka.shizuku.protocol.Grant
import rikka.shizuku.protocol.PermissionDecision
import rikka.shizuku.protocol.PermissionFlags
import rikka.shizuku.protocol.UserServiceAttach

/** The calls only the manager may make; the server refuses them from anyone else. */
public object ShizukuManager {
    @JvmStatic public fun exit(): Unit = Shizuku.call { it.exit() }

    /** Hands a started user service's binder to the server, with the token the server started it with. */
    @JvmStatic
    public fun attachUserService(binder: IBinder, attach: UserServiceAttach): Unit = Shizuku.call {
        it.attachUserService(binder, attach.toBundle())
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

    /** The decision the server keeps for [uid], or null when there is none. */
    @JvmStatic
    public fun storedGrant(uid: Int): Grant? {
        val flags = Shizuku.call { it.getFlagsForUid(uid, PermissionFlags.MASK_PERMISSION) }
        return PermissionFlags.grantOf(flags)
    }

    /** Keeps [grant] for [uid]; null forgets the decision, so that the app is asked again. */
    @JvmStatic
    public fun setStoredGrant(uid: Int, grant: Grant?): Unit = Shizuku.call {
        it.updateFlagsForUid(uid, PermissionFlags.MASK_PERMISSION, PermissionFlags.flagsOf(grant))
    }
}
