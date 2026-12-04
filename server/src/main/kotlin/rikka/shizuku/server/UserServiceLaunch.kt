package rikka.shizuku.server

/**
 * What a user service's process is started with: the server passes it as arguments, and the process reads it back in
 * [UserServiceProcess.start] and hands its binder to the server with [token].
 */
public data class UserServiceLaunch(
    val token: String,
    val packageName: String,
    val className: String,
    /** The uid of the app that bound the service, whose user the service runs in. */
    val uid: Int,
    /** `<package>:<suffix>`, the name the process shows. */
    val processName: String,
    val debug: UserServiceDebug,
) {
    /** The process's arguments, each one shell-quoted. */
    public fun shellArguments(): String =
        listOfNotNull(
                "$TOKEN$token",
                "$PACKAGE$packageName",
                "$CLASS$className",
                "$UID$uid",
                "$DEBUG_NAME$processName".takeIf { debug == UserServiceDebug.Debuggable },
            )
            .joinToString(" ", transform = ::shellQuote)

    public companion object {
        private const val TOKEN = "--token="
        private const val PACKAGE = "--package="
        private const val CLASS = "--class="
        private const val UID = "--uid="
        private const val DEBUG_NAME = "--debug-name="

        /** The launch the process was started with, or null when [args] lack any part of it. */
        @JvmStatic
        public fun parse(args: Array<String>): UserServiceLaunch? {
            fun value(prefix: String) = args.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
            val token = value(TOKEN)
            val packageName = value(PACKAGE)
            val className = value(CLASS)
            val uid = value(UID)?.toIntOrNull()
            val debugName = value(DEBUG_NAME)
            return when {
                token == null || packageName == null -> null
                className == null || uid == null -> null
                else ->
                    UserServiceLaunch(
                        token = token,
                        packageName = packageName,
                        className = className,
                        uid = uid,
                        processName = debugName ?: "$packageName:user_service",
                        debug = if (debugName != null) UserServiceDebug.Debuggable else UserServiceDebug.Off,
                    )
            }
        }

        /** [value] as one shell word, whatever it holds. */
        @JvmStatic public fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}

public enum class UserServiceDebug {
    Off,

    /** A debugger can attach, and the process shows its name in the debugger's process list. */
    Debuggable,
}
