package rikka.shizuku.protocol

import android.os.Bundle

/** The API a client spoke when it attached, which decides the shape of some of its calls and replies. */
public sealed interface ClientApi {
    /** API 11 and 12 clients: attached with [Transactions.ATTACH_APPLICATION_V11], which carries no version. */
    public data object Legacy : ClientApi

    public data class Versioned(val version: Int) : ClientApi {
        init {
            require(version >= 0) { "API version $version" }
        }
    }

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
            val api = if (version < 0) ClientApi.Legacy else ClientApi.Versioned(version)
            return AttachRequest(packageName, api)
        }
    }
}

/** Who the server is, as bindApplication tells a client; servers before 13.1 send no [patchVersion]. */
public data class ServerInfo(val uid: Int, val version: Int, val patchVersion: Int?, val seLinuxContext: String?) {
    /** Whether the server is [version].[patch] or later. */
    public fun atLeast(version: Int, patch: Int): Boolean =
        this.version > version || this.version == version && (patchVersion ?: 0) >= patch
}

/** What a client may do, as bindApplication tells it; the manager is told nothing. */
public enum class ClientPermission {
    Granted,

    /** The user denied it before, so the app should explain itself before asking again. */
    DeniedBefore,
    Undecided,
}

/** bindApplication's data: the server's answer to attachApplication. */
public data class BindReply(val server: ServerInfo, val permission: ClientPermission?) {
    public fun toBundle(): Bundle =
        Bundle().apply {
            putInt(UID, server.uid)
            putInt(VERSION, server.version)
            server.patchVersion?.let { putInt(PATCH_VERSION, it) }
            putString(SE_CONTEXT, server.seLinuxContext)
            permission?.let {
                putBoolean(PERMISSION_GRANTED, it == ClientPermission.Granted)
                putBoolean(SHOULD_SHOW_RATIONALE, it == ClientPermission.DeniedBefore)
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
                    patchVersion = if (bundle.containsKey(PATCH_VERSION)) bundle.getInt(PATCH_VERSION) else null,
                    seLinuxContext = bundle.getString(SE_CONTEXT),
                )
            val permission =
                when {
                    !bundle.containsKey(PERMISSION_GRANTED) -> null
                    bundle.getBoolean(PERMISSION_GRANTED) -> ClientPermission.Granted
                    bundle.getBoolean(SHOULD_SHOW_RATIONALE) -> ClientPermission.DeniedBefore
                    else -> ClientPermission.Undecided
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
