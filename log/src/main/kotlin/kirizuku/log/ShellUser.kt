package kirizuku.log

import android.system.ErrnoException
import android.system.Os
import java.io.IOException

/** The user of `adb shell`, in whose folders the server keeps its files, whichever user it runs as. */
public object ShellUser {
    public const val UID: Int = 2000
    private const val ROOT = 0

    /**
     * Does [work], which must start no thread and no process, as the shell user as far as files go. What a root server
     * makes in the shell's folders is then the shell's, as if a server without root had made it; and a link that
     * another process of the shell's left there leads root nowhere. Any other server is that user already.
     */
    // Deprecated because they change this thread alone, which is what is wanted.
    @Suppress("DEPRECATION")
    public fun <T> act(work: () -> T): T {
        if (Os.getuid() != ROOT || Os.geteuid() != ROOT) return work()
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
