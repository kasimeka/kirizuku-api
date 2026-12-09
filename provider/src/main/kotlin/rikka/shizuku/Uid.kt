package rikka.shizuku

/** A uid; only [of] makes one, so a negative "unknown" never takes part in a comparison. */
@JvmInline
internal value class Uid private constructor(val value: Int) {
    companion object {
        val ROOT = Uid(0)
        val SHELL = Uid(2000)

        fun of(value: Int): Uid? = if (value >= 0) Uid(value) else null
    }
}

/**
 * Whether [caller] may hand this app's provider a server binder or take one from it: root and the shell, where Shizuku
 * servers run, and the app's own processes ([own]). The manifest permission is checked as well, by Android.
 */
internal fun mayExchangeBinder(caller: Uid, own: Uid): Boolean =
    caller == Uid.ROOT || caller == Uid.SHELL || caller == own
