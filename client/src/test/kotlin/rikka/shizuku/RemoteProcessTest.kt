package rikka.shizuku

import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import moe.shizuku.server.IRemoteProcess
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteProcessTest {
    /** A remote whose every call fails with [failure], as a dead server's proxy does with a DeadObjectException. */
    private class FailingRemote(private val failure: () -> RemoteException) : IRemoteProcess {
        override fun asBinder(): IBinder? = null

        override fun getOutputStream(): ParcelFileDescriptor = throw failure()

        override fun getInputStream(): ParcelFileDescriptor = throw failure()

        override fun getErrorStream(): ParcelFileDescriptor = throw failure()

        override fun waitFor(): Int = throw failure()

        override fun exitValue(): Int = throw failure()

        override fun destroy(): Unit = throw failure()

        override fun alive(): Boolean = throw failure()

        override fun waitForTimeout(timeout: Long, unit: String?): Boolean = throw failure()
    }

    private val dead = RemoteProcess(FailingRemote(::DeadObjectException))

    @Test
    fun destroyOnADeadServerDoesNotThrow() {
        dead.destroy()
    }

    @Test
    fun aProcessOfADeadServerIsNotAlive() {
        assertFalse(dead.isAlive)
    }

    @Test
    fun everyOtherCallStillReportsADeadServer() {
        listOf<(RemoteProcess) -> Unit>({ it.waitFor() }, { it.inputStream }, { it.outputStream }, { it.errorStream })
            .forEach { call ->
                val thrown = assertThrows(ShizukuCallException::class.java) { call(dead) }
                assertSame(DeadObjectException::class.java, thrown.cause?.javaClass)
            }
    }

    @Test
    fun aFailureOtherThanADeadServerStillThrowsFromDestroyAndIsAlive() {
        val failing = RemoteProcess(FailingRemote(::RemoteException))
        assertThrows(ShizukuCallException::class.java) { failing.destroy() }
        assertThrows(ShizukuCallException::class.java) { failing.isAlive }
    }
}
