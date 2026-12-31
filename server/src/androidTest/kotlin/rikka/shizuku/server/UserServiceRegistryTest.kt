package rikka.shizuku.server

import android.content.ComponentName
import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import moe.shizuku.server.IShizukuServiceConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.UserServiceAttach
import rikka.shizuku.protocol.UserServiceId
import rikka.shizuku.protocol.UserServiceOptions
import rikka.shizuku.protocol.UserServiceRemoval
import rikka.shizuku.protocol.UserServiceRemoveRequest
import rikka.shizuku.protocol.UserServiceStart

/** The user services an app built for Shizuku 13.6 sees; the test app stands in for it, and no process is started. */
class UserServiceRegistryTest {
    private val launches = LinkedBlockingQueue<UserServiceLaunch>()
    private var command = "true"
    private val registry =
        UserServiceRegistry(
            object : UserServiceHost {
                override fun startCommand(launch: UserServiceLaunch, appProcess: AppProcess): String {
                    launches += launch
                    return command
                }

                override fun onRecordCreated(record: UserServiceRecord, packageInfo: PackageInfo) = Unit

                override fun onRecordRemoved(record: UserServiceRecord) = Unit
            },
            Handler(Looper.getMainLooper()),
        )

    private class Connection : IShizukuServiceConnection.Stub() {
        val heard = LinkedBlockingQueue<String>()

        override fun connected(service: IBinder?) {
            heard += "connected"
        }

        override fun died() {
            heard += "died"
        }
    }

    private val id = UserServiceId(ComponentName(PACKAGE, "$PACKAGE.Service"), tag = null)

    private fun bind(connection: Connection, versionCode: Int, start: UserServiceStart = UserServiceStart.Start) =
        registry.add(
            connection,
            UserServiceOptions(id, "test", versionCode).toBundle(start),
            Process.myUid(),
            ClientApi.Versioned(13),
        )

    private fun startedToken() = checkNotNull(launches.poll(WAIT_SECONDS, TimeUnit.SECONDS)).token

    private fun attach(token: String) = registry.attach(Binder(), UserServiceAttach(token).toBundle())

    @Test
    fun aServiceIsStartedOnceAndSharedByItsBinds() {
        val first = Connection()
        val second = Connection()
        assertEquals(-1, bind(first, versionCode = 3, UserServiceStart.PeekOnly))
        assertEquals(0, bind(first, versionCode = 3))
        attach(startedToken())
        assertEquals(0, bind(second, versionCode = 3))
        assertEquals(3, bind(second, versionCode = 3, UserServiceStart.PeekOnly))

        assertNull(launches.poll())
        assertEquals("connected", first.heard.poll())
        assertEquals("connected", second.heard.poll())
    }

    /** Both libraries bind the new version with the connection of the old one, and drop one that hears of a death. */
    @Test
    fun aConnectionHearsOnlyOfTheNewVersion() {
        val connection = Connection()
        bind(connection, versionCode = 1)
        attach(startedToken())
        assertEquals("connected", connection.heard.poll())

        bind(connection, versionCode = 2)
        attach(startedToken())
        assertEquals("connected", connection.heard.poll())
        assertNull(connection.heard.poll())
    }

    /** The exception ends the process of a service that has no destroy method. */
    @Test
    fun aProcessNobodyWaitsForIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { attach("unknown") }

        bind(Connection(), versionCode = 1)
        val token = startedToken()
        bind(Connection(), versionCode = 2)
        assertThrows(IllegalArgumentException::class.java) { attach(token) }
    }

    @Test
    fun aServiceThatIsRemovedIsGone() {
        val connection = Connection()
        bind(connection, versionCode = 1)
        val removal = UserServiceRemoveRequest(id, UserServiceRemoval.Stop).toBundle()
        assertEquals(0, registry.remove(connection, removal, Process.myUid()))
        assertEquals(1, registry.remove(connection, removal, Process.myUid()))
    }

    /** Its binder is the app's to keep, so an app that is held back would go on using it. */
    @Test
    fun aServiceThatIgnoresDestroyIsKilledWhenItsAppMayNoLongerHaveIt() {
        command = "(sleep 60; true) &"
        bind(Connection(), versionCode = 1)
        val token = startedToken()
        assertTrue(eventually { MarkedProcesses.pidsOf(token).isNotEmpty() })
        attach(token)

        assertEquals(1, registry.removeOwnedBy { it == Process.myUid() })
        assertTrue(eventually { MarkedProcesses.pidsOf(token).isEmpty() })
    }

    private fun eventually(isSo: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!isSo()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(POLL_MILLIS)
        }
        return true
    }

    private companion object {
        const val POLL_MILLIS = 20L

        /** The test app: a registry gives a service only to the app that owns its package. */
        const val PACKAGE = "kirizuku.api.server.test"
        const val WAIT_SECONDS = 5L
    }
}
