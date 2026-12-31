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

    private val writer = Writer(environment, { unlocked }, logcat, SpoolFile(file, secure = {}), clock)

    private fun field(line: String, name: String): String? =
        Regex(""""$name":("([^"\\]|\\.)*"|[^,}\]]+)""").find(line)?.groupValues?.get(1)?.removeSurrounding("\"")

    @Test
    fun theLifetimeOpensWithABegunAndTheStartSharesItsId() {
        val lifetime = writer.open()
        clock.uptimeMs += 700
        val start = ServerStart.Running("moe.shizuku.privileged.api", 1_200, Listing(1, 300, whileLocked = true), 3, 1)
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
        assertEquals("1200", field(written, "services_wait_ms"))
        assertEquals("300", field(written, "packages"))
        assertEquals("true", field(written, "listed_while_locked"))
        assertEquals("3", field(written, "clients_handed"))
        assertEquals("1", field(written, "clients_not_handed"))
        assertEquals(null, field(written, "error"))
    }

    @Test
    fun aStartWithNoManagerHasItsListingButNoClients() {
        writer.event(null, ServerStart.ManagerMissing(null, 900, Listing(2, 10, whileLocked = false)))
        val line = file.readLines().single()
        assertEquals("manager_missing", field(line, "outcome"))
        assertEquals("error", field(line, "level"))
        assertEquals("900", field(line, "services_wait_ms"))
        assertEquals("false", field(line, "listed_while_locked"))
        listOf("manager", "clients_handed", "clients_not_handed", "error").forEach {
            assertEquals("$it is absent", null, field(line, it))
        }
    }

    @Test
    fun aStubRecordIsWrittenAsTheStubs() {
        val stub = Writer(environment.copyAs(ProcessKind.STUB), { null }, logcat, null, clock)
        stub.event(null, StubForward.Forwarded(StubVia.AUTOMATION, "a.START", "b"))
        val line = logcat.written.single().second
        assertEquals("stub_forward", field(line, "event"))
        assertEquals("stub", field(line, "process"))
        assertEquals("automation", field(line, "via"))
        assertEquals("forwarded", field(line, "outcome"))
        assertEquals("b", field(line, "target"))
    }

    private fun Environment.copyAs(process: ProcessKind) =
        Environment(pid, app, apiLevel, abi, device, buildFingerprint, process)

    @Test
    fun everyOtherRecordIsTheLifetimesChild() {
        val lifetime = writer.open()
        writer.event(lifetime, ServerEvent.ClientAttached("com.example", 10_123))
        val line = file.readLines().last()
        assertEquals(lifetime.id.value.toString(), field(line, "parent_id"))
        assertEquals("client_attached", field(line, "what"))
        assertEquals("com.example", field(line, "app"))
        assertEquals("10123", field(line, "uid"))
    }

    @Test
    fun theSharedFieldsAreFilledInAndAbsentOnesLeftOut() {
        writer.event(null, ServerEvent.ConfigWriteFailed(java.io.IOException()))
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
        writer.event(null, ServerEvent.UnlockWait)
        writer.ended(null, ServerExit.serviceGone("package", null))
        assertEquals(listOf(Level.INFO, Level.ERROR), logcat.written.map { it.first })
        logcat.written.forEach { (_, line) -> assertEquals(null, field(line, "logcat")) }
        assertEquals(listOf("done", "done"), file.readLines().map { field(it, "logcat") })
    }

    @Test
    fun aMirrorIsPendingBeforeTheUnlockOrWhenLogcatRefusedIt() {
        unlocked = false
        writer.event(null, ServerEvent.UnlockWait)
        unlocked = null
        writer.event(null, ServerEvent.UnlockWait)
        unlocked = true
        logcat.accepting = false
        writer.event(null, ServerEvent.UnlockWait)
        assertEquals(listOf("pending", "pending", "pending"), file.readLines().map { field(it, "logcat") })
        assertEquals(listOf("false", null, "true"), file.readLines().map { field(it, "user_unlocked") })
    }

    @Test
    fun stringsAreEscapedSoEveryRecordStaysOneLine() {
        val line =
            render(
                environment,
                Stamp(RecordId(1), null, 0, 0, null, null),
                ServerEvent.ClientAttached("a\"b\\c\nd\te\u0001", 10_123),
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
        assertTrue(writer.started(lifetime, ServerStart.Failed("moe.shizuku.privileged.api", IllegalStateException())))
        val line = file.readLines().last()
        assertEquals("failed", field(line, "outcome"))
        assertEquals("java.lang.IllegalStateException", field(line, "error"))
        assertEquals("moe.shizuku.privileged.api", field(line, "manager"))
        assertEquals(null, field(line, "clients_handed"))
    }
}
