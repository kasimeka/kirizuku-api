package rikka.shizuku.server

import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.Grant
import rikka.shizuku.protocol.PermissionDecision
import rikka.shizuku.protocol.Protocol
import rikka.shizuku.protocol.Transactions

/** What another app, whose identity the calls below are made under, can do: with access, and as it is taken back. */
class RevokedAccessTest {
    /** Stands in for the user, who may take the access back at any look at it. */
    private class Host : ServerHost {
        var onAccessRead: () -> Unit = {}
        var stored: Grant? = null
        var hasPlatformGrant = false
        var exits = 0

        override val managerPackageName = "manager"

        override fun isManager(uid: Int) = uid == Process.myUid()

        override fun hasRuntimePermission(uid: Int, pid: Int) = hasPlatformGrant

        override fun storedGrant(uid: Int) = stored

        override fun accessFor(uid: Int): Access {
            onAccessRead()
            return Access.Open
        }

        override fun onAttached(client: Client) = Unit

        override fun showPermissionConfirmation(client: Client, requestCode: Int) = Unit

        override fun onPermanentDecision(uid: Int, packages: List<String>, grant: Grant) = true

        override fun getFlagsForUid(uid: Int, mask: Int) = 0

        override fun updateFlagsForUid(uid: Int, mask: Int, value: Int) = Unit

        override fun exit() {
            exits++
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int) = false
    }

    private class App : IShizukuApplication.Stub() {
        override fun bindApplication(data: Bundle?) = Unit

        override fun dispatchRequestPermissionResult(requestCode: Int, data: Bundle?) = Unit

        override fun showPermissionConfirmation(
            requestUid: Int,
            requestPid: Int,
            requestPackageName: String?,
            requestCode: Int,
        ) = Unit
    }

    private val host = Host()
    private val server =
        ShizukuServer(
            host,
            UserServiceRegistry(
                object : UserServiceHost {
                    override fun startCommand(launch: UserServiceLaunch, appProcess: AppProcess) = "true"

                    override fun onRecordCreated(record: UserServiceRecord, packageInfo: PackageInfo) = Unit

                    override fun onRecordRemoved(record: UserServiceRecord) = Unit
                },
                Handler(Looper.getMainLooper()),
            ),
        )

    private val app = ClientId(Process.myUid() + 1, PID)

    private fun attach() =
        checkNotNull(server.clients.attach(app, "app", ClientApi.Versioned(API_VERSION), App(), allowed = true))

    private fun revoke() {
        server.clients.setAllowed(app, false)
        host.stored = Denied
        host.hasPlatformGrant = false
    }

    /** The calls are made in this process, where a caller is whoever the thread's identity says. */
    private fun <T> asTheApp(call: () -> T): T {
        val own = Binder.clearCallingIdentity()
        return try {
            Binder.restoreCallingIdentity((app.uid.toLong() shl Int.SIZE_BITS) or app.pid.toLong())
            assertEquals(app, ClientId(Binder.getCallingUid(), Binder.getCallingPid()))
            call()
        } finally {
            Binder.restoreCallingIdentity(own)
        }
    }

    /** As an API 13 client's ShizukuBinderWrapper sends it. */
    private fun forward(target: IBinder, code: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Protocol.DESCRIPTOR)
            data.writeStrongBinder(target)
            data.writeInt(code)
            data.writeInt(0)
            data.writeInterfaceToken(Protocol.DESCRIPTOR)
            assertTrue(server.transact(Transactions.TRANSACT_REMOTE, data, reply, 0))
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun startsAndEnds(process: IRemoteProcess) = process.waitForTimeout(WAIT_SECONDS, "SECONDS")

    private fun startSleep() = server.newProcess(arrayOf("sleep", "60"), null, null)

    @Test
    fun theCallThatFindsAGrantOverIsRefused() {
        attach()
        assertEquals(Process.myUid(), asTheApp { server.uid })

        host.onAccessRead = ::revoke
        assertThrows(SecurityException::class.java) { asTheApp { server.uid } }
    }

    @Test
    fun whatStartsWhileAccessIsTakenBackIsEnded() {
        attach()
        val kept = asTheApp { startSleep() }
        assertTrue(kept.alive())

        var looks = 0
        host.onAccessRead = { if (++looks == 2) revoke() }
        val late = asTheApp { startSleep() }
        assertTrue(startsAndEnds(late))
        assertTrue(startsAndEnds(kept))
    }

    private fun refuseOnce() =
        server.dispatchPermissionConfirmationResult(
            app.uid,
            app.pid,
            REQUEST_CODE,
            PermissionDecision(Denied, OneTime).toBundle(),
        )

    @Test
    fun aRefusalEndsWhatAnEarlierYesStarted() {
        attach()
        val kept = asTheApp { startSleep() }
        refuseOnce()
        assertTrue(startsAndEnds(kept))
        assertThrows(SecurityException::class.java) { asTheApp { server.uid } }
    }

    @Test
    fun aLateRefusalForOnceLeavesAnAppThatIsAllowedForGood() {
        attach()
        val kept = asTheApp { startSleep() }
        host.stored = Allowed
        refuseOnce()
        assertTrue(kept.alive())
        assertEquals(Process.myUid(), asTheApp { server.uid })
        kept.destroy()
    }

    @Test
    fun aDenialCountsMoreThanAPermissionThePlatformStillHolds() {
        host.hasPlatformGrant = true
        assertEquals(Process.myUid(), asTheApp { server.uid })

        host.stored = Denied
        assertThrows(SecurityException::class.java) { asTheApp { server.uid } }
    }

    /** Forwarded, it would come from the server itself, which may do what only the manager may. */
    @Test
    fun aCallIsNotForwardedToTheServerItself() {
        attach()
        assertThrows(SecurityException::class.java) {
            asTheApp { forward(server, IBinder.FIRST_CALL_TRANSACTION + 100) }
        }
        assertEquals(0, host.exits)
    }

    private companion object {
        const val PID = 4242
        const val REQUEST_CODE = 7
        const val API_VERSION = 13
        const val WAIT_SECONDS = 5L
    }
}
