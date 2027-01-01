package kirizuku.log

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class StandInThreadTest {
    private val standIn = StandInThread("test")

    @Test
    fun theWorkIsDoneElsewhereAndItsAnswerComesBack() {
        val threads = List(2) { standIn.run { Thread.currentThread() } }
        assertNotEquals(Thread.currentThread(), threads.first())
        assertEquals(1, threads.toSet().size)
    }

    @Test
    fun aFailureArrivesAsItself() {
        val failure = IOException("no such file")
        assertSame(failure, assertThrows(IOException::class.java) { standIn.run { throw failure } })
    }
}
