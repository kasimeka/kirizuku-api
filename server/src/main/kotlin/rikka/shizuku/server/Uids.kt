package rikka.shizuku.server

/** An app's uid is its user's range plus its app id. */
public object Uids {
    private const val PER_USER_RANGE = 100_000

    @JvmStatic public fun userId(uid: Int): Int = uid / PER_USER_RANGE

    @JvmStatic public fun appId(uid: Int): Int = uid % PER_USER_RANGE
}
