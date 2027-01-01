package kirizuku.log

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpoolTest {
    private val dir: File = Files.createTempDirectory("spool").toFile().apply { deleteOnExit() }
    private val file = File(dir, "server.jsonl")
    private val secured = mutableListOf<String>()

    private fun spool(maxBytes: Int = Spool.MAX_BYTES, maxAgeMs: Long = Spool.MAX_AGE_MS) =
        SpoolFile(file, maxBytes, maxAgeMs, secure = { secured += it.name })

    private fun line(n: Int, timeMs: Long = 1_000L) = """{"event":"server_event","time_ms":$timeMs,"n":$n}"""

    @Test
    fun keptDropsTheTooOldThenTheOldestWholeRecordsUntilTheRestFit() {
        val entries = listOf(SpoolEntry(0, 10), SpoolEntry(500, 10), SpoolEntry(900, 10), SpoolEntry(950, 10))
        assertEquals(listOf(0, 1, 2, 3), kept(entries, nowMs = 1_000, maxBytes = 40, maxAgeMs = 1_000))
        assertEquals(listOf(1, 2, 3), kept(entries, nowMs = 1_001, maxBytes = 40, maxAgeMs = 1_000))
        assertEquals(listOf(2, 3), kept(entries, nowMs = 1_000, maxBytes = 25, maxAgeMs = 1_000))
        assertEquals(emptyList<Int>(), kept(listOf(SpoolEntry(1_000, 50)), 1_000, maxBytes = 40, maxAgeMs = 1_000))
    }

    @Test
    fun aLineIsReadForItsTime() {
        assertEquals(1_800_000_000_123L, timeOf("""{"event":"server","time_ms":1800000000123,"pid":4}"""))
        assertNull(timeOf("not a record"))
    }

    @Test
    fun theFileIsTouchedAsItsOwnerOnly() {
        val sizes = mutableListOf<Long>()
        val spool =
            SpoolFile(
                file,
                secure = {},
                asOwner = { work ->
                    sizes += file.length()
                    work()
                    sizes += file.length()
                },
            )
        spool.append(line(1), 1_000, 1_000)
        assertEquals(listOf(0L, line(1).length + 1L), sizes)
    }

    @Test
    fun aFileThatItsOwnerCannotTouchIsLeft() {
        file.writeText(line(1) + "\n")
        val spool = SpoolFile(file, secure = {}, asOwner = { throw IOException("root cannot act as the shell user") })
        spool.append(line(2), 1_000, 1_000)
        assertEquals(listOf(line(1)), file.readLines())
    }

    @Test
    fun linesAreAppendedAndTheNewFileIsMadeTheShellUsersAlone() {
        val spool = spool()
        spool.append(line(1), 1_000, 1_000)
        spool.append(line(2), 1_000, 1_000)
        assertEquals(listOf(line(1), line(2)), file.readLines())
        assertEquals(listOf(file.name), secured)
    }

    @Test
    fun atTheSizeBoundTheOldestWholeRecordsGoThroughATemporaryFileAndARename() {
        val one = bytesOf(line(1))
        val spool = spool(maxBytes = one * 3)
        (1..5).forEach { spool.append(line(it), 1_000, 1_000) }
        assertEquals(listOf(line(3), line(4), line(5)), file.readLines())
        assertFalse(File(dir, "${file.name}.next").exists())
        assertTrue("${file.name}.next" in secured)
    }

    /** Opening a pipe waits for its other end, which whoever made it never opens. */
    @Test(timeout = 10_000)
    fun aPipeInThePlaceOfAFileHoldsNothingUp() {
        val next = File(dir, "${file.name}.next")
        for (pipe in listOf(file, next)) {
            assertEquals(0, ProcessBuilder("mkfifo", pipe.path).start().waitFor())
        }
        spool().append(line(1), 1_000, 1_000)
        assertTrue(file.delete())
        file.writeText(line(1, timeMs = 0) + "\n")
        spool(maxAgeMs = 1_000).append(line(2, timeMs = 2_000), 2_000, 2_000)
        assertEquals(listOf(line(1, timeMs = 0)), file.readLines())
    }

    @Test
    fun recordsOlderThanTheAgeBoundAreDropped() {
        val spool = spool(maxAgeMs = 1_000)
        spool.append(line(1, timeMs = 0), 0, 0)
        spool.append(line(2, timeMs = 2_000), 2_000, 2_000)
        assertEquals(listOf(line(2, timeMs = 2_000)), file.readLines())
    }

    @Test
    fun anEarlierRunsSpoolIsReadBackAndBoundedWithTheNewLines() {
        file.writeText(listOf(line(1), "half a rec", line(2)).joinToString("\n", postfix = "\n"))
        spool(maxAgeMs = 1_000).append(line(3, timeMs = 1_500), 1_500, 1_500)
        assertEquals(listOf(line(1), line(2), line(3, timeMs = 1_500)), file.readLines())
    }

    @Test
    fun aRecordCutShortDoesNotTakeTheNextOneWithIt() {
        file.writeText(line(1) + "\n" + line(2).dropLast(1))
        val spool = spool()
        spool.append(line(3), 1_000, 1_000)
        spool.append(line(4), 1_000, 1_000)
        assertEquals(listOf(line(1), line(3), line(4)), file.readLines())
    }

    @Test
    fun aRecordTooBigForTheSpoolIsNotKeptAndDropsNothingElse() {
        val spool = spool(maxBytes = bytesOf(line(1)))
        spool.append(line(1), 1_000, 1_000)
        spool.append(line(1) + " ".repeat(100), 1_000, 1_000)
        assertEquals(listOf(line(1)), file.readLines())
    }
}
