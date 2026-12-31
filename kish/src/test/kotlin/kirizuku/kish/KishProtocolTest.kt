package kirizuku.kish

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KishProtocolTest {
    private val termuxHome = "/data/data/com.termux/files/home"
    private val adb = ServerSide(path = "/system/bin") { !it.startsWith("/data/data/") }
    private val termux =
        listOf("PATH=/data/data/com.termux/files/usr/bin", "LD_PRELOAD=libtermux-exec.so", "HOME=$termuxHome", "LANG=C")

    @Test
    fun ttysRoundTripThroughTheirByte() {
        for (mask in 0..7) assertEquals(mask.toByte(), Ttys.of(mask.toByte()).toByte())
        assertEquals(Ttys(stdin = true, stdout = false, stderr = true), Ttys.of(5))
    }

    @Test
    fun withStdoutElsewhereNothingIsOnTheRemoteTerminal() {
        for (mask in 0..7) {
            val ttys = Ttys.of(mask.toByte())
            assertEquals(if (ttys.stdout) ttys else Ttys.of(0), ttys.remote)
        }
    }

    @Test
    fun keysGoToTheRemoteTerminalAlsoWithStderrInAFile() {
        assertEquals(listOf(3, 7), (0..7).filter { Ttys.of(it.toByte()).raw })
    }

    @Test
    fun adbAdaptsATerminalAppsEnvironment() {
        val setup = shellSetup(termux, termuxHome, adb)
        assertEquals(
            listOf(
                "PATH=/system/bin:/data/data/com.termux/files/usr/bin",
                "HOME=$FALLBACK_DIR",
                "LANG=C",
            ),
            setup.environment,
        )
        assertEquals(WorkingDir.Fallback(termuxHome), setup.dir)
        assertEquals(
            "kish: $termuxHome is not readable here; starting in $FALLBACK_DIR",
            (setup.dir as Fallback).notice,
        )
    }

    @Test
    fun preserveEnvOverridesTheDefault() {
        assertEquals(termux + "KISH_PRESERVE_ENV=1", shellSetup(termux + "KISH_PRESERVE_ENV=1", null, adb).environment)
        assertNull(shellSetup(termux + "RISH_PRESERVE_ENV=0", null, adb).environment)
    }

    @Test
    fun aReachableDirectoryIsKeptWithoutNotice() {
        assertEquals(WorkingDir.Client("/sdcard"), shellSetup(emptyList(), "/sdcard", adb).dir)
    }

    @Test
    fun aClientWithoutPathGetsTheServers() {
        assertEquals(listOf("LANG=C", "PATH=/system/bin"), shellSetup(listOf("LANG=C"), null, adb).environment)
    }

    @Test
    fun anEmptyEnvironmentIsTheServersOwn() {
        assertNull(shellSetup(emptyList(), null, adb).environment)
    }

    @Test
    fun aCommandRunsLikeSudo() {
        val pipes = Ttys(stdin = false, stdout = false, stderr = false)
        assertEquals(
            listOf("-c", "exec \"\$@\"", "kish", "pm", "list", "users"),
            shellArguments(listOf("pm", "list", "users"), pipes),
        )
        assertEquals(listOf("-c", "id"), shellArguments(listOf("-c", "id"), pipes))
        assertEquals(emptyList<String>(), shellArguments(emptyList(), pipes))
    }

    @Test
    fun noArgumentsOnATerminalIsAnInteractiveShell() {
        val terminal = Ttys(stdin = true, stdout = true, stderr = true)
        val args = shellArguments(emptyList(), terminal)
        assertEquals(listOf("-c", "kish"), listOf(args[0], args[2]))
        assert(args[1].contains("ENV=/proc/self/fd/9 exec /system/bin/sh -i 9<&p"))
        assert(args[3].startsWith(". /system/etc/mkshrc") && args[3].endsWith("exec 9<&-"))
    }

    @Test
    fun stringsAreNulTerminated() {
        assertArrayEquals(byteArrayOf('a'.code.toByte(), 0, 0), nulTerminated(listOf("a", "")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aStringWithNulIsRefused() {
        nulTerminated(listOf("a\u0000b"))
    }
}
