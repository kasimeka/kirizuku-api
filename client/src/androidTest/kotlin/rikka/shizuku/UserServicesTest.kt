package rikka.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import moe.shizuku.server.IShizukuServiceConnection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import rikka.shizuku.protocol.BindReply
import rikka.shizuku.protocol.ServerInfo
import rikka.shizuku.protocol.UserServiceId
import rikka.shizuku.protocol.UserServiceOptions

/** What an app hears of its user services from Shizuku 13.6's server, which this stands in for. */
class UserServicesTest {
    /** Answers every call, and keeps the connection the last bind sent. */
    private class Server : Binder() {
        lateinit var connection: IShizukuServiceConnection

        override fun getInterfaceDescriptor() = "moe.shizuku.server.IShizukuService"

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("moe.shizuku.server.IShizukuService")
            if (code == ADD_USER_SERVICE) {
                connection = IShizukuServiceConnection.Stub.asInterface(data.readStrongBinder())
            }
            reply?.writeNoException()
            reply?.writeInt(0)
            return true
        }
    }

    /** A service in a process that ends when the test says; as with the platform's, only a link there is can go. */
    private class Service(private val onLink: () -> Unit = {}) : Binder() {
        private val links = mutableSetOf<IBinder.DeathRecipient>()

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            onLink()
            links += recipient
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (!links.remove(recipient)) throw NoSuchElementException("Death link does not exist")
            return true
        }

        fun die() = links.toList().forEach(IBinder.DeathRecipient::binderDied)
    }

    private class Connection : ServiceConnection {
        val heard = LinkedBlockingQueue<IBinder>()

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            heard += service
        }

        override fun onServiceDisconnected(name: ComponentName) {
            heard += gone
        }

        fun next(): IBinder? = heard.poll(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private val server = Server()
    private val connection = Connection()
    private val id = UserServiceId(ComponentName("org.example", "org.example.Service"), tag = null)

    private fun bind(versionCode: Int) = UserServices.bind(UserServiceOptions(id, "test", versionCode), connection)

    @Before
    fun attach() {
        ServerConnection.receive(server, "org.example")
        val info = ServerInfo(uid = 2000, version = 13, patchVersion = 6, seLinuxContext = null)
        ServerConnection.onBind(checkNotNull(ServerConnection.current.link), BindReply(info, null).toBundle())
    }

    @After
    fun disconnect() {
        UserServices.unbind(id)
        ServerConnection.current.link?.binderDied()
    }

    /** The server starts the new version, tells the old one to end, and says nothing of that to the app. */
    @Test
    fun aNewVersionConnectsAfterTheOldOneDies() {
        val old = Service()
        val new = Service()
        bind(versionCode = 1)
        server.connection.connected(old)
        assertEquals(old, connection.next())

        bind(versionCode = 2)
        old.die()
        assertEquals(gone, connection.next())
        server.connection.connected(new)
        assertEquals(new, connection.next())
    }

    @Test
    fun aServiceThatDiesUnaskedIsBoundAnew() {
        val service = Service()
        bind(versionCode = 1)
        val first = server.connection.asBinder()
        server.connection.connected(service)
        assertEquals(service, connection.next())
        service.die()
        assertEquals(gone, connection.next())

        bind(versionCode = 1)
        assertFalse(server.connection.asBinder() === first)
    }

    @Test
    fun unbindingWhileItConnectsDoesNotThrow() {
        var failure: Throwable? = null
        bind(versionCode = 1)
        val service = Service {
            thread { failure = runCatching { UserServices.unbind(id) }.exceptionOrNull() }.join()
        }
        server.connection.connected(service)

        assertNull(failure)
        assertNull(connection.heard.poll())
    }

    private companion object {
        const val ADD_USER_SERVICE = 12
        const val WAIT_SECONDS = 5L

        /** Stands for onServiceDisconnected among what was heard. */
        val gone = Binder()
    }
}
