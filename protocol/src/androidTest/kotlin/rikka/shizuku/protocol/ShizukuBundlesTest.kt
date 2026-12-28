package rikka.shizuku.protocol

import android.content.ComponentName
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The Bundles that apps built against Shizuku-API 13.1 and servers of Shizuku 13.6 send and read, with upstream's keys
 * written out, so that a key renamed for both directions still fails here.
 */
class ShizukuBundlesTest {
    @Test
    fun attachRequest() {
        val sent = AttachRequest("org.example", ClientApi.Versioned(13)).toBundle()
        assertEquals(
            mapOf("shizuku:attach-package-name" to "org.example", "shizuku:attach-api-version" to 13),
            contents(sent),
        )
        assertEquals(AttachRequest("org.example", ClientApi.Versioned(13)), AttachRequest.parse(sent))

        val withoutVersion = Bundle().apply { putString("shizuku:attach-package-name", "org.example") }
        assertEquals(AttachRequest("org.example", ClientApi.Legacy), AttachRequest.parse(withoutVersion))
        assertNull(AttachRequest.parse(Bundle()))
    }

    @Test
    fun bindReply() {
        val server = ServerInfo(uid = 2000, version = 13, patchVersion = 6, seLinuxContext = "u:r:shell:s0")
        val identity =
            mapOf(
                "shizuku:attach-reply-uid" to 2000,
                "shizuku:attach-reply-version" to 13,
                "shizuku:attach-reply-patch-version" to 6,
                "shizuku:attach-reply-secontext" to "u:r:shell:s0",
            )
        assertEquals(identity, contents(BindReply(server, permission = null).toBundle()))
        assertEquals(
            identity +
                mapOf(
                    "shizuku:attach-reply-permission-granted" to false,
                    "shizuku:attach-reply-should-show-request-permission-rationale" to true,
                ),
            contents(BindReply(server, ClientPermission.DeniedBefore).toBundle()),
        )
        ClientPermission.entries.forEach {
            assertEquals(BindReply(server, it), BindReply.parse(BindReply(server, it).toBundle()))
        }

        val beforePatches =
            Bundle().apply {
                putInt("shizuku:attach-reply-uid", 0)
                putInt("shizuku:attach-reply-version", 12)
            }
        assertEquals(BindReply(ServerInfo(0, 12, null, null), permission = null), BindReply.parse(beforePatches))
    }

    @Test
    fun permissionDecision() {
        val sent = PermissionDecision(Grant.Allowed, GrantDuration.OneTime).toBundle()
        assertEquals(
            mapOf(
                "shizuku:request-permission-reply-allowed" to true,
                "shizuku:request-permission-reply-is-onetime" to true,
            ),
            contents(sent),
        )
        assertEquals(PermissionDecision(Grant.Allowed, GrantDuration.OneTime), PermissionDecision.parse(sent))
        assertEquals(PermissionDecision(Grant.Denied, GrantDuration.Permanent), PermissionDecision.parse(Bundle()))
    }

    @Test
    fun userServiceOptions() {
        val options =
            UserServiceOptions(
                id = UserServiceId(COMPONENT, "tag"),
                processNameSuffix = "shell",
                versionCode = 7,
                debuggable = true,
                lifetime = UserServiceLifetime.WhileBound,
                use32BitAppProcess = true,
            )
        val sent = options.toBundle(UserServiceStart.PeekOnly)
        assertEquals(
            mapOf(
                "shizuku:user-service-arg-component" to COMPONENT,
                "shizuku:user-service-arg-tag" to "tag",
                "shizuku:user-service-arg-version-code" to 7,
                "shizuku:user-service-arg-process-name" to "shell",
                "shizuku:user-service-arg-debuggable" to true,
                "shizuku:user-service-arg-daemon" to false,
                "shizuku:user-service-arg-use-32-bit-app-process" to true,
                "shizuku:user-service-arg-no-create" to true,
            ),
            contents(sent),
        )
        assertEquals(UserServiceOptions.Request(options, UserServiceStart.PeekOnly), UserServiceOptions.parse(sent))
    }

    /** An app that leaves options out gets version 1, a daemon, and a service that is started. */
    @Test
    fun userServiceDefaults() {
        val request = UserServiceOptions.parse(component())
        assertEquals(1, request?.options?.versionCode)
        assertEquals(UserServiceLifetime.Daemon, request?.options?.lifetime)
        assertEquals(false, request?.options?.debuggable)
        assertEquals(false, request?.options?.use32BitAppProcess)
        assertEquals(UserServiceKey("org.example", "org.example.Service"), request?.options?.id?.key)
        assertEquals(UserServiceStart.Start, request?.start)
    }

    /** Clients before 13.1.4 name no removal, and always meant to stop the service. */
    @Test
    fun userServiceRemoval() {
        val id = UserServiceId(COMPONENT, tag = null)
        assertEquals(
            mapOf("shizuku:user-service-arg-component" to COMPONENT, "shizuku:user-service-remove" to false),
            contents(UserServiceRemoveRequest(id, UserServiceRemoval.Disconnect).toBundle()),
        )
        assertEquals(
            UserServiceRemoveRequest(id, UserServiceRemoval.Stop),
            UserServiceRemoveRequest.parse(component()),
        )
    }

    @Test
    fun userServiceToken() =
        assertEquals(
            mapOf("shizuku:user-service-arg-token" to "token"),
            contents(UserServiceAttach("token").toBundle()),
        )

    /** Upstream's container is named by its class and holds one binder, which is what a Bundle writes and looks up. */
    @Test
    fun binderContainer() {
        val binder = Binder()
        val container = contents(deliveryBundle(binder))["moe.shizuku.privileged.api.intent.extra.BINDER"]
        assertEquals("moe.shizuku.api.BinderContainer", container?.javaClass?.name)

        val parcel = Parcel.obtain()
        try {
            (container as android.os.Parcelable).writeToParcel(parcel, 0)
            val size = parcel.dataPosition()
            parcel.setDataPosition(0)
            assertSame(binder, parcel.readStrongBinder())
            assertEquals(size, parcel.dataPosition())
        } finally {
            parcel.recycle()
        }
    }

    private fun component() = Bundle().apply { putParcelable("shizuku:user-service-arg-component", COMPONENT) }

    // The typed getters would need each key's type; what is compared here is every value as it is.
    @Suppress("DEPRECATION")
    private fun contents(bundle: Bundle): Map<String, Any?> = bundle.keySet().associateWith(bundle::get)

    private companion object {
        val COMPONENT = ComponentName("org.example", "org.example.Service")
    }
}
