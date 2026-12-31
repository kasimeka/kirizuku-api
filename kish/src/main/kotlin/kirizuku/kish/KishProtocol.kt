package kirizuku.kish

import java.io.ByteArrayOutputStream
import rikka.shizuku.protocol.Transactions

/** kish's transactions on the server's binder, with IShizukuService's interface token. */
internal object KishTransactions {
    /** tty mask, stdin, stdout, stderr (only when not a tty), argv, environment, working directory. */
    const val CREATE_HOST = Transactions.SHELL_FIRST

    /** The terminal's window size, a packed `struct winsize`. */
    const val SET_WINDOW_SIZE = Transactions.SHELL_FIRST + 1

    /** The remote shell's exit code. */
    const val GET_EXIT_CODE = Transactions.SHELL_FIRST + 2
}

/** Which of the terminal's standard streams are a tty, sent as one byte. */
internal data class Ttys(val stdin: Boolean, val stdout: Boolean, val stderr: Boolean) {
    val any: Boolean
        get() = stdin || stdout || stderr

    /**
     * Those to tell the server of. With stdout elsewhere it is none: what the remote terminal shows comes back as
     * stdout alone, so stderr on it would reach nobody, and stdin on it would never end.
     */
    val remote: Ttys
        get() = if (stdout) this else Ttys(stdin = false, stdout = false, stderr = false)

    /** Whether every key goes to the remote terminal, which then does what this one did with it. */
    val raw: Boolean
        get() = stdin && stdout

    fun toByte(): Byte = ((if (stdin) IN else 0) or (if (stdout) OUT else 0) or (if (stderr) ERR else 0)).toByte()

    companion object {
        private const val IN = 1
        private const val OUT = 1 shl 1
        private const val ERR = 1 shl 2

        fun of(mask: Byte): Ttys = mask.toInt().let { Ttys(it and IN != 0, it and OUT != 0, it and ERR != 0) }
    }
}

/** How the server starts the client's shell: its environment (null for the server's own) and working directory. */
internal data class ShellSetup(val environment: List<String>?, val dir: WorkingDir)

internal sealed interface WorkingDir {
    val path: String

    /** The client's own. */
    data class Client(override val path: String) : WorkingDir

    /** [FALLBACK_DIR], since the client's, [unreadable], is not the server's to enter (or the client sent none). */
    data class Fallback(val unreadable: String?) : WorkingDir {
        override val path: String = FALLBACK_DIR

        val notice: String?
            get() = unreadable?.let { "kish: $it is not readable here; starting in $FALLBACK_DIR" }
    }
}

/** What [shellSetup] needs to know of the server. */
internal data class ServerSide(val path: String?, val canEnter: (String) -> Boolean)

/** Where a shell starts when the client's directory is not the server's to enter: a terminal app's, under adb. */
internal const val FALLBACK_DIR = "/data/local/tmp"

/**
 * The shell's setup. KISH_PRESERVE_ENV=1 keeps the client's environment as it is, and 0 takes the server's. Unset, it
 * is adapted: a terminal app's PATH, LD_PRELOAD, HOME and TMPDIR point into the app's private files, which the server's
 * user cannot read, so the system's PATH goes first, LD_PRELOAD goes, and an unreachable HOME or TMPDIR becomes
 * [FALLBACK_DIR]. Upstream rish's RISH_PRESERVE_ENV is read the same way.
 */
internal fun shellSetup(clientEnvironment: List<String>, clientDir: String?, server: ServerSide): ShellSetup {
    val preserve =
        clientEnvironment.firstNotNullOfOrNull {
            when (it) {
                "KISH_PRESERVE_ENV=1",
                "RISH_PRESERVE_ENV=1" -> Preserve.Verbatim
                "KISH_PRESERVE_ENV=0",
                "RISH_PRESERVE_ENV=0" -> Preserve.ServerOwn
                else -> null
            }
        } ?: Preserve.Adapted
    val environment =
        when (preserve) {
            Verbatim -> clientEnvironment
            ServerOwn -> null
            Adapted -> adapted(clientEnvironment, server)
        }
    val dir = clientDir?.takeIf(server.canEnter)?.let(WorkingDir::Client) ?: WorkingDir.Fallback(clientDir)
    return ShellSetup(environment, dir)
}

private enum class Preserve {
    Verbatim,
    ServerOwn,
    Adapted,
}

/** The client's environment made usable by the shell user; none at all is the server's own, as rish had it. */
private fun adapted(clientEnvironment: List<String>, server: ServerSide): List<String>? {
    if (clientEnvironment.isEmpty()) return null
    val variables = clientEnvironment.mapNotNull { adapt(it, server) }
    val path = server.path?.takeIf { variables.none { it.startsWith("PATH=") } }?.let { "PATH=$it" }
    return variables + listOfNotNull(path)
}

private fun adapt(variable: String, server: ServerSide): String? {
    val name = variable.substringBefore('=')
    val value = variable.substringAfter('=', "")
    return when (name) {
        "LD_PRELOAD" -> null
        "PATH" -> "PATH=" + listOfNotNull(server.path, value.ifEmpty { null }).joinToString(":")
        "HOME",
        "TMPDIR" -> if (server.canEnter(value)) variable else "$name=$FALLBACK_DIR"
        else -> variable
    }
}

/**
 * What the remote `sh` is run with for the arguments kish was given: none starts a shell, interactive on a terminal;
 * ones starting with `-` are `sh`'s own (`kish -c '...'`); anything else is a command to run, as with sudo (`kish pm
 * list packages`).
 */
internal fun shellArguments(args: List<String>, ttys: Ttys): List<String> =
    when {
        args.isEmpty() && ttys.stdin && ttys.stdout -> listOf("-c", INTERACTIVE, "kish", INTERACTIVE_RC)
        args.isEmpty() || args.first().startsWith("-") -> args
        else -> listOf("-c", "exec \"${'$'}@\"", "kish") + args
    }

/**
 * Starts `sh -i` on [INTERACTIVE_RC], which comes as the argument after it and never touches a file: mksh takes an rc
 * only as a path (ENV), so a coprocess writes it into a pipe that the interactive shell reads as /proc/self/fd/9. The
 * redirection is on the exec'd command, since mksh closes on exec what a bare exec redirection opened.
 */
private const val INTERACTIVE = """print -r -- "${'$'}1" |& ENV=/proc/self/fd/9 exec /system/bin/sh -i 9<&p"""

/**
 * The interactive shell's rc: Android's mkshrc, then a coloured prompt (user@host:dir, the last exit code when it
 * failed) and coloured ls and grep. Last, it closes the pipe it was read from.
 */
private val INTERACTIVE_RC =
    """
    . /system/etc/mkshrc
    e=${'$'}(printf '\033') d=${'$'}(printf '\001') r=${'$'}(printf '\r') name=${'$'}(id -un)
    PS1="${'$'}d${'$'}r${'$'}d${'$'}e[1;32m${'$'}d${'$'}name@${'$'}HOSTNAME${'$'}d${'$'}e[0m${'$'}d:${'$'}d${'$'}e[1;34m${'$'}d\${'$'}{PWD:-?}${'$'}d${'$'}e[0m${'$'}d\${'$'}{|
    	local x=\${'$'}?
    	(( x )) && REPLY=\" ${'$'}d${'$'}e[31m${'$'}d\${'$'}x${'$'}d${'$'}e[0m${'$'}d\"
    	return \${'$'}x
    } \${'$'} "
    alias ls='ls --color=auto' grep='grep --color=auto'
    unset e d r name
    exec 9<&-
    """
        .trimIndent()

/** [strings] as consecutive NUL-terminated UTF-8 strings, for the native side's argv and envp. */
internal fun nulTerminated(strings: List<String>): ByteArray {
    require(strings.none { '\u0000' in it }) { "a C string cannot hold NUL" }
    return ByteArrayOutputStream()
        .apply {
            strings.forEach {
                write(it.toByteArray())
                write(0)
            }
        }
        .toByteArray()
}
