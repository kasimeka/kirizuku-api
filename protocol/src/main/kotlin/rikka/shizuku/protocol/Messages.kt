package rikka.shizuku.protocol

import android.os.Bundle

/** The API a client spoke when it attached, which decides the shape of some of its calls and replies. */
public sealed interface ClientApi {
    /** API 11 and 12 clients: attached with [Transactions.ATTACH_APPLICATION_V11], which carries no version. */
    public data object Legacy : ClientApi

    public data class Versioned(val version: Int) : ClientApi

    /**
     * Whether the client is API 13 or later: it sends its own flags inside transactRemote, and reads a user service's
     * version (or -1) from a peek where older clients read 0 (or 1).
     */
    public val isV13: Boolean
        get() = this is Versioned && version >= V13

    private companion object {
        const val V13 = 13
    }
}

/** attachApplication's arguments: the package the client says it is, and its API. */
public data class AttachRequest(val packageName: String, val api: ClientApi) {
    public fun toBundle(): Bundle =
        Bundle().apply {
            putString(PACKAGE_NAME, packageName)
            putInt(API_VERSION, if (api is ClientApi.Versioned) api.version else LEGACY_API_VERSION)
        }

    public companion object {
        private const val PACKAGE_NAME = "shizuku:attach-package-name"
        private const val API_VERSION = "shizuku:attach-api-version"
        private const val LEGACY_API_VERSION = -1

        /** A request from a current client, or null when it names no package. */
        public fun parse(bundle: Bundle): AttachRequest? {
            val packageName = bundle.getString(PACKAGE_NAME) ?: return null
            val version = bundle.getInt(API_VERSION, LEGACY_API_VERSION)
            val api = if (version == LEGACY_API_VERSION) ClientApi.Legacy else ClientApi.Versioned(version)
            return AttachRequest(packageName, api)
        }
    }
}

/** Who the server is, as bindApplication tells a client. */
public data class ServerInfo(val uid: Int, val version: Int, val patchVersion: Int, val seLinuxContext: String?)

/** What a client may do, as bindApplication tells it; the manager is told nothing. */
public data class ClientPermission(val granted: Boolean, val shouldShowRationale: Boolean)

/** bindApplication's data: the server's answer to attachApplication. */
public data class BindReply(val server: ServerInfo, val permission: ClientPermission?) {
    public fun toBundle(): Bundle =
        Bundle().apply {
            putInt(UID, server.uid)
            putInt(VERSION, server.version)
            putInt(PATCH_VERSION, server.patchVersion)
            putString(SE_CONTEXT, server.seLinuxContext)
            permission?.let {
                putBoolean(PERMISSION_GRANTED, it.granted)
                putBoolean(SHOULD_SHOW_RATIONALE, it.shouldShowRationale)
            }
        }

    public companion object {
        private const val UID = "shizuku:attach-reply-uid"
        private const val VERSION = "shizuku:attach-reply-version"
        private const val PATCH_VERSION = "shizuku:attach-reply-patch-version"
        private const val SE_CONTEXT = "shizuku:attach-reply-secontext"
        private const val PERMISSION_GRANTED = "shizuku:attach-reply-permission-granted"
        private const val SHOULD_SHOW_RATIONALE = "shizuku:attach-reply-should-show-request-permission-rationale"

        /** The reply, or null when it lacks the server's uid or version. */
        public fun parse(bundle: Bundle): BindReply? {
            if (!bundle.containsKey(UID) || !bundle.containsKey(VERSION)) return null
            val server =
                ServerInfo(
                    uid = bundle.getInt(UID),
                    version = bundle.getInt(VERSION),
                    patchVersion = bundle.getInt(PATCH_VERSION, -1),
                    seLinuxContext = bundle.getString(SE_CONTEXT),
                )
            val permission =
                if (bundle.containsKey(PERMISSION_GRANTED)) {
                    ClientPermission(bundle.getBoolean(PERMISSION_GRANTED), bundle.getBoolean(SHOULD_SHOW_RATIONALE))
                } else {
                    null
                }
            return BindReply(server, permission)
        }
    }
}

public enum class Grant {
    Allowed,
    Denied,
}

public enum class GrantDuration {
    /** For the requesting process only. */
    OneTime,

    /** For every process of the app, remembered by the server. */
    Permanent,
}

/** The answer to a permission request: what the manager sends the server, and the server the client. */
public data class PermissionDecision(val grant: Grant, val duration: GrantDuration) {
    public fun toBundle(): Bundle =
        Bundle().apply {
            putBoolean(ALLOWED, grant == Grant.Allowed)
            putBoolean(IS_ONE_TIME, duration == GrantDuration.OneTime)
        }

    public companion object {
        private const val ALLOWED = "shizuku:request-permission-reply-allowed"
        private const val IS_ONE_TIME = "shizuku:request-permission-reply-is-onetime"

        /** Missing keys read as denied and permanent, as upstream servers and clients read them. */
        public fun parse(bundle: Bundle): PermissionDecision =
            PermissionDecision(
                grant = if (bundle.getBoolean(ALLOWED, false)) Grant.Allowed else Grant.Denied,
                duration =
                    if (bundle.getBoolean(IS_ONE_TIME, false)) GrantDuration.OneTime else GrantDuration.Permanent,
            )
    }
}
