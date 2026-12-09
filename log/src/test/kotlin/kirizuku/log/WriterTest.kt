package kirizuku.log

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WriterTest {
    private val environment =
        Environment(
            pid = 2000,
            app = AppVersion("1.4.6", 1234),
            apiLevel = 36,
            abi = "arm64-v8a",
            device = "Test \"Phone\"",
            buildFingerprint = "test/phone:16/1:user/release-keys",
        )

    private class Recorder(var accepting: Boolean = true) : Logcat {
        val written = mutableListOf<Pair<Level, String>>()

        override fun write(level: Level, line: String): Boolean {
            written += level to line
            return accepting
        }
    }

    private class FakeClock(var wallMs: Long = 1_800_000_000_000L, var uptimeMs: Long = 5_000L) : Clock {
        override fun wallMs() = wallMs

        override fun uptimeMs() = uptimeMs
    }

    private val file = File(Files.createTempDirectory("writer").toFile(), "server.jsonl")
    private val logcat = Recorder()
    private val clock = FakeClock()
    private var unlocked: Boolean? = true

    private val writer = Writer(environment, { unlocked }, logcat, SpoolFile(file) {}, clock)

    private fun field(line: String, name: String): String? =
        Regex(""""$name":("([^"\\]|\\.)*"|[^,}\]]+)""").find(line)?.groupValues?.get(1)?.removeSurrounding("\"")

    @Test
    fun theLifetimeOpensWithABegunAndTheStartSharesItsId() {
        val lifetime = writer.open()
        clock.uptimeMs += 700
        val start =
            ServerStart().apply {
                manager = "moe.shizuku.privileged.api"
                outcome = ServerOutcome.RUNNING
            }
        assertTrue(writer.started(lifetime, start))
        assertFalse("the start is written once", writer.started(lifetime, start))

        val (begun, written) = file.readLines()
        assertEquals("begun", field(begun, "event"))
        assertEquals("server", field(begun, "work"))
        assertEquals("server", field(written, "event"))
        assertEquals(field(begun, "id"), field(written, "id"))
        assertEquals("700", field(written, "duration_ms"))
        assertEquals("running", field(written, "outcome"))
        assertEquals("info", field(written, "level"))
    }

    @Test
    fun everyOtherRecordIsTheLifetimesChild() {
        val lifetime = writer.open()
        writer.event(lifetime, ServerEvent.of(ServerWhat.CLIENT_ATTACHED).withApp("com.example").withUid(10_123))
        val line = file.readLines().last()
        assertEquals(lifetime.id.value.toString(), field(line, "parent_id"))
        assertEquals("client_attached", field(line, "what"))
        assertEquals("com.example", field(line, "app"))
        assertEquals("10123", field(line, "uid"))
    }

    @Test
    fun theSharedFieldsAreFilledInAndAbsentOnesLeftOut() {
        writer.event(null, ServerEvent.of(ServerWhat.CONFIG_WRITE_FAILED).withError(java.io.IOException()))
        val line = file.readLines().single()
        assertTrue(line.startsWith("""{"event":"server_event","schema":1,"id":"""))
        assertEquals("server", field(line, "process"))
        assertEquals("2000", field(line, "pid"))
        assertEquals("1.4.6", field(line, "app_version_name"))
        assertEquals("1234", field(line, "app_version_code"))
        assertEquals("1800000000000", field(line, "time_ms"))
        assertEquals("true", field(line, "user_unlocked"))
        assertEquals("error", field(line, "level"))
        assertEquals("java.io.IOException", field(line, "error"))
        assertTrue("""Test \"Phone\"""" in line)
        listOf("parent_id", "duration_ms", "boot_count", "app", "uid", "count").forEach {
            assertEquals("$it is absent", null, field(line, it))
        }
    }

    @Test
    fun everyRecordIsMirroredAtItsLevelWithoutTheSpoolsState() {
        writer.event(null, ServerEvent.of(ServerWhat.CLIENT_ATTACHED))
        writer.ended(null, ServerExit.serviceGone("package", null))
        assertEquals(listOf(Level.INFO, Level.ERROR), logcat.written.map { it.first })
        logcat.written.forEach { (_, line) -> assertEquals(null, field(line, "logcat")) }
        assertEquals(listOf("done", "done"), file.readLines().map { field(it, "logcat") })
    }

    @Test
    fun aMirrorIsPendingBeforeTheUnlockOrWhenLogcatRefusedIt() {
        unlocked = false
        writer.event(null, ServerEvent.of(ServerWhat.CLIENT_ATTACHED))
        unlocked = null
        writer.event(null, ServerEvent.of(ServerWhat.CLIENT_ATTACHED))
        unlocked = true
        logcat.accepting = false
        writer.event(null, ServerEvent.of(ServerWhat.CLIENT_ATTACHED))
        assertEquals(listOf("pending", "pending", "pending"), file.readLines().map { field(it, "logcat") })
        assertEquals(listOf("false", null, "true"), file.readLines().map { field(it, "user_unlocked") })
    }

    @Test
    fun stringsAreEscapedSoEveryRecordStaysOneLine() {
        val line =
            render(
                environment,
                Stamp(RecordId(1), null, 0, 0, null, null),
                ServerEvent.of(ServerWhat.CLIENT_ATTACHED).withApp("a\"b\\c\nd\te\u0001"),
            )
        assertTrue(line, line.contains(""""app":"a\"b\\c\nd\te\u0001""""))
        assertFalse(line.contains('\n'))
    }

    @Test
    fun aHungMainThreadKeepsItsInnermostFrames() {
        val trace = Array(20) { StackTraceElement("a.B", "m$it", "B.kt", it) }
        writer.ended(null, ServerExit.hung(trace))
        val line = file.readLines().single()
        assertEquals("main_thread_hung", field(line, "why"))
        assertTrue(line.contains(""""frames":["a.B.m0:0","a.B.m1:1""""))
        assertEquals(ServerExit.MAX_FRAMES, Regex("a\\.B\\.m").findAll(line).count())
    }

    @Test
    fun aFailedStartIsWrittenAsFailedWithItsErrorClass() {
        val lifetime = writer.open()
        val start = ServerStart()
        start.fail(IllegalStateException())
        assertTrue(writer.started(lifetime, start))
        assertEquals("failed", field(file.readLines().last(), "outcome"))
        assertEquals("java.lang.IllegalStateException", field(file.readLines().last(), "error"))
    }
}
