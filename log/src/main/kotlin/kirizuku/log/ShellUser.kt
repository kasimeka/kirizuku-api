package kirizuku.log

import android.system.ErrnoException
import android.system.Os
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** The user of `adb shell`, in whose folders the server keeps its files, whichever user it runs as. */
public object ShellUser {
    public const val UID: Int = 2000
    private const val ROOT = 0

    /**
     * Does [work], which must start no thread and no process, as the shell user as far as files go. What a root server
     * makes in the shell's folders is then the shell's, as if a server without root had made it; and a link that
     * another process of the shell's left there leads root nowhere. Any other server is that user already.
     *
     * Never on the main thread itself: the kernel signs the calls that any thread of a process makes to Android with
     * the user of its main one.
     */
    public fun <T> act(work: () -> T): T =
        when {
            Os.getuid() != ROOT || Os.geteuid() != ROOT -> work()
            Os.gettid() == Os.getpid() -> standIn.run { asShell(work) }
            else -> asShell(work)
        }

    private val standIn by lazy { StandInThread("shell-user") }

    // Deprecated because they change this thread alone, which is what is wanted.
    @Suppress("DEPRECATION")
    private fun <T> asShell(work: () -> T): T {
        try {
            try {
                Os.setegid(UID)
                Os.seteuid(UID)
            } catch (e: ErrnoException) {
                throw IOException("root cannot act as the shell user", e)
            }
            return work()
        } finally {
            Os.seteuid(ROOT)
            Os.setegid(ROOT)
        }
    }
}

/** Does one piece of work after another on a thread of its own, while the thread that asks waits. */
internal class StandInThread(name: String) {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }

    fun <T> run(work: () -> T): T =
        try {
            thread.submit(Callable(work)).get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
}
