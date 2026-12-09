package rikka.shizuku

import org.junit.Assert.assertEquals
import org.junit.Test

class BinderIdentityTest {
    @Test
    fun onlyTheServersDescriptorOrNoneIsAttached() {
        mapOf(
                "moe.shizuku.server.IShizukuService" to BinderIdentity.ShizukuServer,
                null to BinderIdentity.Unnamed,
                "" to BinderIdentity.Unnamed,
                "android.content.pm.IPackageManager" to BinderIdentity.Foreign,
                "moe.shizuku.server.IShizukuService " to BinderIdentity.Foreign,
                "moe.shizuku.server.IRemoteProcess" to BinderIdentity.Foreign,
            )
            .forEach { (descriptor, identity) -> assertEquals("$descriptor", identity, identify(descriptor)) }
    }
}
