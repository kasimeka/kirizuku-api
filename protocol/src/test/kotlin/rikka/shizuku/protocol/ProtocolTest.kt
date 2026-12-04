package rikka.shizuku.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private fun server(version: Int, patch: Int?) = ServerInfo(uid = 2000, version, patch, seLinuxContext = null)

    @Test
    fun serverVersionsCompareByVersionThenPatch() {
        assertTrue(server(13, 4).atLeast(13, 4))
        assertTrue(server(14, 0).atLeast(13, 4))
        assertFalse(server(13, 3).atLeast(13, 4))
        assertFalse(server(13, null).atLeast(13, 4))
        assertFalse(server(12, 9).atLeast(13, 0))
    }

    @Test
    fun onlyVersionedClientsFromApi13SendTransactFlags() {
        assertFalse(ClientApi.Legacy.isV13)
        assertFalse(ClientApi.Versioned(12).isV13)
        assertTrue(ClientApi.Versioned(13).isV13)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aNegativeVersionIsNotAVersion() {
        ClientApi.Versioned(-1)
    }

    @Test
    fun permissionFlagsRoundTrip() {
        listOf(Grant.Allowed, Grant.Denied, null).forEach {
            assertEquals(it, PermissionFlags.grantOf(PermissionFlags.flagsOf(it)))
        }
        assertNull(PermissionFlags.grantOf(0))
        assertEquals(Grant.Allowed, PermissionFlags.grantOf(PermissionFlags.ALLOWED or 1))
    }
}
