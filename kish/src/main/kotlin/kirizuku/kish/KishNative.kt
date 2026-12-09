package kirizuku.kish

import android.annotation.SuppressLint

/** libkish: what the JVM cannot do itself. Registered by name in JNI_OnLoad (src/main/rust). */
internal object HostNative {
    /**
     * Forks and execs `/system/bin/sh` with [argBlock] (as [nulTerminated] makes it) after it, in a new session in
     * [dirBlock] when it can, with the client's environment [envBlock] or the server's when null. Streams [ttyMask]
     * marks are a pseudo-terminal's, the others pipes.
     *
     * @return the pid, then the server's ends of stdin (to write), stdout and stderr (to read), and of the terminal (to
     *   resize); -1 for an end there is none of. Every end is the caller's to close.
     */
    @JvmStatic
    external fun spawn(argBlock: ByteArray, envBlock: ByteArray?, dirBlock: ByteArray, ttyMask: Byte): IntArray

    /** Sets the terminal's window size, a `struct winsize` packed into a long. */
    @JvmStatic external fun setWindowSize(terminal: Int, size: Long)

    /**
     * Blocks until [pid] exits, and returns its exit code, 128 plus the signal when a signal killed it, without reaping
     * it: until [reap], the pid cannot be anyone else's.
     */
    @JvmStatic external fun awaitExit(pid: Int): Int

    @JvmStatic external fun reap(pid: Int)
}

internal object TerminalNative {
    /** Puts the terminal [fd] in raw mode, to be undone by [restore]; false when it is not a terminal. */
    @JvmStatic external fun makeRaw(fd: Int): Boolean

    @JvmStatic external fun restore(fd: Int)

    /** The window size of the terminal [fd], a `struct winsize` packed into a long. */
    @JvmStatic external fun windowSize(fd: Int): Long

    /** Starts listening for window size changes (SIGWINCH); call it before the first [windowSize]. */
    @JvmStatic external fun watchWindowChanges()

    /** Blocks until the window size changes, after [watchWindowChanges]. */
    @JvmStatic external fun awaitWindowChange()
}

public object KishLibrary {
    /** Loads libkish from [directory], or from the app's own libraries when null. */
    @JvmStatic
    @SuppressLint("UnsafeDynamicallyLoadedCode") // the server's own library directory, passed by whoever started it
    public fun load(directory: String?) {
        if (directory == null) System.loadLibrary("kish") else System.load("$directory/libkish.so")
    }
}
