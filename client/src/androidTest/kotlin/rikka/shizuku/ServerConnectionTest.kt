package rikka.shizuku

import android.os.Binder
import android.os.Parcel
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ServerConnectionTest {
    /** Shizuku 13.6's server: a process that attaches a second time gets an exception for it. */
    private class OfficialServer(private val asked: CyclicBarrier) : Binder() {
        val attaches = AtomicInteger()

        override fun getInterfaceDescriptor(): String {
            asked.await(WAIT_SECONDS, TimeUnit.SECONDS)
            return "moe.shizuku.server.IShizukuService"
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != ATTACH_APPLICATION) return false
            if (attaches.incrementAndGet() == 1) reply?.writeNoException()
            else reply?.writeException(NullPointerException())
            return true
        }
    }

    @After
    fun disconnect() {
        ServerConnection.current.link?.binderDied()
    }

    /**
     * The official server has two observers, which can deliver its binder at the same moment. Both deliveries are held
     * until each has asked whose binder it is, past any check made before that.
     */
    @Test
    fun aBinderDeliveredTwiceAtOnceIsAttachedOnce() {
        val server = OfficialServer(CyclicBarrier(2))
        val deliveries = List(2) { thread { ServerConnection.receive(server, "org.example") } }
        deliveries.forEach { it.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) }

        assertEquals(1, server.attaches.get())
        assertSame(server, ServerConnection.current.link?.binder)
    }

    private companion object {
        const val ATTACH_APPLICATION = 18
        const val WAIT_SECONDS = 5L
    }
}
