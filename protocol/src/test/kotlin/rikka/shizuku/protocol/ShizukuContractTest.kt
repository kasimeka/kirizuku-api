package rikka.shizuku.protocol

import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuService
import moe.shizuku.server.IShizukuServiceConnection
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What apps built against Shizuku-API 13.1 and servers of Shizuku 13.6 have compiled in. The values are written out
 * from upstream's sources, never read from this library's constants, so that a change on both sides still fails here.
 */
class ShizukuContractTest {
    @Test
    fun serviceTransactions() =
        assertEquals(
            mapOf(
                "getVersion" to 3,
                "getUid" to 4,
                "checkPermission" to 5,
                "newProcess" to 8,
                "getSELinuxContext" to 9,
                "getSystemProperty" to 10,
                "setSystemProperty" to 11,
                "addUserService" to 12,
                "removeUserService" to 13,
                "requestPermission" to 15,
                "checkSelfPermission" to 16,
                "shouldShowRequestPermissionRationale" to 17,
                "attachApplication" to 18,
                "exit" to 101,
                "attachUserService" to 102,
                "dispatchPackageChanged" to 103,
                "isHidden" to 104,
                "dispatchPermissionConfirmationResult" to 105,
                "getFlagsForUid" to 106,
                "updateFlagsForUid" to 107,
            ),
            transactionsOf(IShizukuService.Stub::class.java),
        )

    @Test
    fun applicationTransactions() =
        assertEquals(
            mapOf(
                "bindApplication" to 2,
                "dispatchRequestPermissionResult" to 3,
                "showPermissionConfirmation" to 10_001,
            ),
            transactionsOf(IShizukuApplication.Stub::class.java),
        )

    /** Without ids in its AIDL, this one's codes are the order its methods are declared in. */
    @Test
    fun remoteProcessTransactions() =
        assertEquals(
            mapOf(
                "getOutputStream" to 1,
                "getInputStream" to 2,
                "getErrorStream" to 3,
                "waitFor" to 4,
                "exitValue" to 5,
                "destroy" to 6,
                "alive" to 7,
                "waitForTimeout" to 8,
            ),
            transactionsOf(IRemoteProcess.Stub::class.java),
        )

    /** Without ids in its AIDL, this one's codes are the order its methods are declared in. */
    @Test
    fun serviceConnectionTransactions() =
        assertEquals(mapOf("connected" to 1, "died" to 2), transactionsOf(IShizukuServiceConnection.Stub::class.java))

    @Test
    fun handWrittenTransactions() {
        assertEquals(1, Transactions.TRANSACT_REMOTE)
        assertEquals(14, Transactions.ATTACH_APPLICATION_V11)
        assertEquals(18, Transactions.ATTACH_APPLICATION)
        assertEquals(16_777_115, Transactions.USER_SERVICE_DESTROY)
        assertEquals(30_000, Transactions.SHELL_FIRST)
    }

    @Test
    fun descriptors() {
        assertEquals("moe.shizuku.server.IShizukuService", Protocol.DESCRIPTOR)
        assertEquals("moe.shizuku.server.IShizukuService", IShizukuService.DESCRIPTOR)
        assertEquals("moe.shizuku.server.IShizukuApplication", IShizukuApplication.DESCRIPTOR)
        assertEquals("moe.shizuku.server.IRemoteProcess", IRemoteProcess.DESCRIPTOR)
        assertEquals("moe.shizuku.server.IShizukuServiceConnection", IShizukuServiceConnection.DESCRIPTOR)
    }

    @Test
    fun versionThatAppsAskFor() {
        assertEquals(13, Protocol.SERVER_VERSION)
        assertEquals(6, Protocol.SERVER_PATCH_VERSION)
    }

    @Test
    fun permissionFlags() {
        assertEquals(2, PermissionFlags.ALLOWED)
        assertEquals(4, PermissionFlags.DENIED)
    }

    @Test
    fun binderDelivery() {
        assertEquals("moe.shizuku.manager.permission.API_V23", BinderDelivery.PERMISSION)
        assertEquals("moe.shizuku.client.V3_SUPPORT", BinderDelivery.META_DATA_V3_SUPPORT)
        assertEquals("sendBinder", BinderDelivery.METHOD_SEND_BINDER)
        assertEquals("getBinder", BinderDelivery.METHOD_GET_BINDER)
        assertEquals("moe.shizuku.api.action.BINDER_RECEIVED", BinderDelivery.ACTION_BINDER_RECEIVED)
        assertEquals("moe.shizuku.privileged.api.intent.extra.BINDER", BinderDelivery.EXTRA_BINDER)
        assertEquals("moe.shizuku.privileged.api", BinderDelivery.MANAGER_APPLICATION_ID)
        assertEquals("org.example.app.shizuku", BinderDelivery.authority("org.example.app"))
    }

    private fun transactionsOf(stub: Class<*>): Map<String, Int> =
        stub.declaredFields
            .filter { it.name.startsWith(PREFIX) }
            .associate {
                it.isAccessible = true
                it.name.removePrefix(PREFIX) to it.getInt(null)
            }

    private companion object {
        const val PREFIX = "TRANSACTION_"
    }
}
