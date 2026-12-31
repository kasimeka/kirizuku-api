package kirizuku.kish

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import rikka.shizuku.protocol.Protocol

/** Shells that a client starts over the server's binder; the test is both, and stands in for the shell user. */
class KishServiceTest {
    private class Server(private val kish: KishService) : Binder() {
        var windowSizeFlags: Int? = null

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == KishTransactions.SET_WINDOW_SIZE) windowSizeFlags = flags
            return kish.onTransact(code, data, reply, flags)
        }
    }

    private val kish = KishService(KEEP_EXITED_MILLIS) {}
    private val server = Server(kish)

    @Before fun load() = KishLibrary.load(null)

    /** What the shell writes, to be read to its end; stderr goes with it. */
    private fun start(script: String, ttys: Ttys = Ttys.of(0)): AutoCloseInputStream {
        val stdin = ParcelFileDescriptor.createPipe()
        val stdout = ParcelFileDescriptor.createPipe()
        transact(KishTransactions.CREATE_HOST) { data ->
            data.writeByte(ttys.toByte())
            data.writeFileDescriptor(stdin[0].fileDescriptor)
            data.writeFileDescriptor(stdout[1].fileDescriptor)
            if (!ttys.stderr) data.writeFileDescriptor(stdout[1].fileDescriptor)
            data.writeStringArray(arrayOf("-c", script))
            data.writeStringArray(emptyArray())
            data.writeString("/")
        }
        (stdin + stdout[1]).forEach(ParcelFileDescriptor::close)
        return AutoCloseInputStream(stdout[0])
    }

    private fun exitCode(): Int = transact(KishTransactions.GET_EXIT_CODE)

    /** The first number of the reply, 0 when it has none. */
    private fun transact(code: Int, write: (Parcel) -> Unit = {}): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Protocol.DESCRIPTOR)
            write(data)
            assertTrue(server.transact(code, data, reply, 0))
            reply.readException()
            return reply.readInt()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun isGone(pid: Int): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (File("/proc/$pid").exists()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(POLL_MILLIS)
        }
        return true
    }

    @Test
    fun whatAShellStartedEndsWithIt() {
        start("sleep 60 & echo \$!; wait").bufferedReader().use { output ->
            val child = output.readLine().toInt()
            assertFalse(!File("/proc/$child").exists())

            kish.terminateOwnedBy { true }
            assertTrue(isGone(child))
        }
    }

    /** The client asks once its output ended, which here is long after the shell did. */
    @Test
    fun theExitCodeWaitsForTheOutputToEnd() {
        start("sleep ${KEEP_EXITED_MILLIS * 4 / 1000.0} & exit 3").use { assertEquals(0, it.readBytes().size) }
        assertEquals(3, exitCode())
    }

    @Test
    fun theTerminalHasTheWindowSizeOfTheClients() {
        start(
                "for i in \$(seq 100); do [ \"\$(stty size)\" = '0 0' ] || break; sleep 0.05; done; stty size",
                Ttys.of(ALL),
            )
            .bufferedReader()
            .use { output ->
                Kish.sendWindowSize(server, ROWS or (COLUMNS shl Short.SIZE_BITS))
                // One way, it would come without the pid that says whose shell it is about.
                assertEquals(0, checkNotNull(server.windowSizeFlags) and IBinder.FLAG_ONEWAY)
                assertEquals("24 80", output.readLine().trim())
            }
    }

    private companion object {
        const val KEEP_EXITED_MILLIS = 250L
        const val WAIT_SECONDS = 5L
        const val POLL_MILLIS = 20L
        const val ALL: Byte = 7
        const val ROWS = 24L
        const val COLUMNS = 80L
    }
}
