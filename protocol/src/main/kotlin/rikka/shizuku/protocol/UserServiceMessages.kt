package rikka.shizuku.protocol

import android.content.ComponentName
import android.os.Bundle
import android.os.IBinder

/** A user service as the server keys it: one per package and name (its tag, or its class). */
public data class UserServiceKey(val packageName: String, val name: String)

/** Which user service: an app's class, or a tag the app chose so that the class can be renamed or obfuscated. */
public data class UserServiceId(val component: ComponentName, val tag: String?) {
    val key: UserServiceKey
        get() = UserServiceKey(component.packageName, tag ?: component.className)

    internal fun putInto(bundle: Bundle) {
        bundle.putParcelable(COMPONENT, component)
        tag?.let { bundle.putString(TAG, it) }
    }

    internal companion object {
        private const val COMPONENT = "shizuku:user-service-arg-component"
        private const val TAG = "shizuku:user-service-arg-tag"

        fun parse(bundle: Bundle): UserServiceId? =
            bundle.componentName(COMPONENT)?.let { UserServiceId(it, bundle.getString(TAG)) }
    }
}

public enum class UserServiceLifetime {
    /** Runs until it is removed, or the server stops. */
    Daemon,

    /** Stops once no client is bound to it. */
    WhileBound,
}

public enum class UserServiceStart {
    /** Start the service when it is not running. */
    Start,

    /** Only connect to a service that is already running. */
    PeekOnly,
}

/** addUserService's options. */
public data class UserServiceOptions(
    val id: UserServiceId,
    /** The service's process is named `<package>:<suffix>`. */
    val processNameSuffix: String,
    /** A different version replaces a running service of the same [id]. */
    val versionCode: Int = 1,
    val debuggable: Boolean = false,
    val lifetime: UserServiceLifetime = UserServiceLifetime.Daemon,
    /** Runs the service with the 32-bit app_process, where the device has one. */
    val use32BitAppProcess: Boolean = false,
) {
    public fun toBundle(start: UserServiceStart): Bundle =
        Bundle().apply {
            id.putInto(this)
            putInt(VERSION_CODE, versionCode)
            putString(PROCESS_NAME, processNameSuffix)
            putBoolean(DEBUGGABLE, debuggable)
            putBoolean(DAEMON, lifetime == UserServiceLifetime.Daemon)
            putBoolean(USE_32_BIT_APP_PROCESS, use32BitAppProcess)
            putBoolean(NO_CREATE, start == UserServiceStart.PeekOnly)
        }

    public data class Request(val options: UserServiceOptions, val start: UserServiceStart)

    public companion object {
        private const val VERSION_CODE = "shizuku:user-service-arg-version-code"
        private const val PROCESS_NAME = "shizuku:user-service-arg-process-name"
        private const val DEBUGGABLE = "shizuku:user-service-arg-debuggable"
        private const val DAEMON = "shizuku:user-service-arg-daemon"
        private const val USE_32_BIT_APP_PROCESS = "shizuku:user-service-arg-use-32-bit-app-process"
        private const val NO_CREATE = "shizuku:user-service-arg-no-create"

        /** The suffix for clients that send none, which upstream servers would have turned into `:null`. */
        private const val DEFAULT_PROCESS_NAME = "user_service"

        /** The request, or null when it names no component. Missing options take upstream's defaults. */
        public fun parse(bundle: Bundle): Request? {
            val id = UserServiceId.parse(bundle) ?: return null
            val options =
                UserServiceOptions(
                    id = id,
                    versionCode = bundle.getInt(VERSION_CODE, 1),
                    processNameSuffix = bundle.getString(PROCESS_NAME) ?: DEFAULT_PROCESS_NAME,
                    debuggable = bundle.getBoolean(DEBUGGABLE, false),
                    lifetime =
                        if (bundle.getBoolean(DAEMON, true)) UserServiceLifetime.Daemon
                        else UserServiceLifetime.WhileBound,
                    use32BitAppProcess = bundle.getBoolean(USE_32_BIT_APP_PROCESS, false),
                )
            val start = if (bundle.getBoolean(NO_CREATE, false)) UserServiceStart.PeekOnly else UserServiceStart.Start
            return Request(options, start)
        }
    }
}

public enum class UserServiceRemoval {
    /** Stop the service. */
    Stop,

    /** Only drop the caller's connection; the service keeps running. */
    Disconnect,
}

/** removeUserService's options. */
public data class UserServiceRemoveRequest(val id: UserServiceId, val removal: UserServiceRemoval) {
    public fun toBundle(): Bundle =
        Bundle().apply {
            id.putInto(this)
            putBoolean(REMOVE, removal == UserServiceRemoval.Stop)
        }

    public companion object {
        private const val REMOVE = "shizuku:user-service-remove"

        /**
         * The request, or null when it names no component. Clients before 13.1.4 send no removal and always meant
         * [UserServiceRemoval.Stop].
         */
        public fun parse(bundle: Bundle): UserServiceRemoveRequest? {
            val id = UserServiceId.parse(bundle) ?: return null
            val removal =
                if (bundle.getBoolean(REMOVE, true)) UserServiceRemoval.Stop else UserServiceRemoval.Disconnect
            return UserServiceRemoveRequest(id, removal)
        }
    }
}

/** attachUserService's options: the token the server gave the service's process when it started it. */
public data class UserServiceAttach(val token: String) {
    public fun toBundle(): Bundle = Bundle().apply { putString(TOKEN, token) }

    public companion object {
        private const val TOKEN = "shizuku:user-service-arg-token"

        public fun parse(bundle: Bundle): UserServiceAttach? = bundle.getString(TOKEN)?.let(::UserServiceAttach)
    }
}

/** What a started user service's process hands the manager: its binder, and the token of the record it is for. */
public class UserServiceHandover(public val binder: IBinder, public val attach: UserServiceAttach) {
    public fun toBundle(): Bundle = deliveryBundle(binder).apply { putAll(attach.toBundle()) }

    public companion object {
        public fun parse(bundle: Bundle): UserServiceHandover? {
            // The binder is read first: see deliveredBinder.
            val binder = bundle.deliveredBinder() ?: return null
            return UserServiceAttach.parse(bundle)?.let { UserServiceHandover(binder, it) }
        }
    }
}
