package rikka.shizuku.server

import android.os.Parcel
import rikka.shizuku.protocol.Grant

/** What the server that embeds [ShizukuServer] decides: who its manager is, and where permissions are kept. */
// Every decision the embedder owns sits behind this one seam; splitting it would only scatter them.
@Suppress("TooManyFunctions")
public interface ServerHost {
    /** The manager's package: it attaches without asking for permission, and is told nothing about it. */
    public val managerPackageName: String

    public fun isManager(uid: Int): Boolean

    /** Whether a caller that never attached holds the API permission at runtime, which lets it call too. */
    public fun hasRuntimePermission(uid: Int, pid: Int): Boolean

    /** The decision kept for [uid], or null when the user has not made one. */
    public fun storedGrant(uid: Int): Grant?

    /** Whether [uid], an app other than the manager, may use the server now, whatever its grant. */
    public fun accessFor(uid: Int): Access

    /** A client attached, the manager among them ([Client.packageName] is [managerPackageName]). */
    public fun onAttached(client: Client)

    /**
     * Asks the user whether [client] may use the server; the manager answers with dispatchPermissionConfirmationResult.
     */
    public fun showPermissionConfirmation(client: Client, requestCode: Int)

    /**
     * The user decided for every process of [uid] (its [packages] are the ones attached), to be kept. Returns whether
     * it was: a yes that was not counts as a no.
     */
    public fun onPermanentDecision(uid: Int, packages: List<String>, grant: Grant): Boolean

    /** The manager reads [uid]'s [rikka.shizuku.protocol.PermissionFlags]. */
    public fun getFlagsForUid(uid: Int, mask: Int): Int

    /** The manager sets [uid]'s [rikka.shizuku.protocol.PermissionFlags]. */
    public fun updateFlagsForUid(uid: Int, mask: Int, value: Int)

    /** The manager asked the server to stop. */
    public fun exit()

    /** A transaction the server does not know, from anyone; true when the host handled it. */
    public fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean
}
