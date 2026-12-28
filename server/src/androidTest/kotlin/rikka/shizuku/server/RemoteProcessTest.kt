package rikka.shizuku.server

import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteProcessTest {
    private val exited = CountDownLatch(1)

    /** Counts the deaths it is asked to tell of. */
    private class Owner : Binder() {
        val links = AtomicInteger()

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            links.incrementAndGet()
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            links.decrementAndGet()
            return true
        }
    }

    private val owner = Owner()

    private fun start(command: String) =
        RemoteProcess(
                ProcessBuilder("sh", "-c", command).start(),
                Process.myUid(),
                owner = owner,
                onExit = { exited.countDown() },
            )
            .also { it.watch() }

    /** Upstream's client calls the server again for each getErrorStream, and each reply closes what it handed out. */
    @Test
    fun theErrorStreamCanBeAskedForAgain() {
        val process = start("echo oops >&2")
        val first = AutoCloseInputStream(process.errorStream).use { it.readBytes().decodeToString() }
        val second = AutoCloseInputStream(process.errorStream).use { it.readBytes().decodeToString() }

        assertEquals("oops\n", first)
        assertEquals("", second)
    }

    @Test
    fun aProcessThatEndsIsLetGo() {
        val process = start("exit 3")

        assertTrue(exited.await(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(3, process.exitValue())
        assertEquals(0, owner.links.get())
    }

    @Test
    fun workThatMayNotGoOnCannotRefuseToEnd() {
        val process = start("trap '' TERM; echo ready; while :; do sleep 1; done")
        AutoCloseInputStream(process.inputStream).use { assertEquals('r'.code, it.read()) }
        assertEquals(1, owner.links.get())
        process.destroy()
        assertTrue(process.alive())

        process.kill()
        assertTrue(exited.await(WAIT_SECONDS, TimeUnit.SECONDS))
    }

    private companion object {
        const val WAIT_SECONDS = 5L
    }
}
