package rikka.shizuku.server

import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteCallbackList
import android.os.RemoteException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import moe.shizuku.server.IShizukuServiceConnection
import rikka.hidden.compat.PackageManagerApis
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.Transactions
import rikka.shizuku.protocol.UserServiceAttach
import rikka.shizuku.protocol.UserServiceKey
import rikka.shizuku.protocol.UserServiceLifetime
import rikka.shizuku.protocol.UserServiceOptions
import rikka.shizuku.protocol.UserServiceRemoval
import rikka.shizuku.protocol.UserServiceRemoveRequest
import rikka.shizuku.protocol.UserServiceStart

/** What the server that embeds the registry decides about user services: how their processes start. */
public interface UserServiceHost {
    /**
     * The shell command that starts [launch]'s process in the background. It runs as the server, so every part that
     * comes from the client must be quoted (UserServiceLaunch.shellArguments does).
     */
    public fun startCommand(launch: UserServiceLaunch, appProcess: AppProcess): String

    /** A record was made for an app's service; [UserServiceRecord.remove] removes it. */
    public fun onRecordCreated(record: UserServiceRecord, packageInfo: PackageInfo)

    public fun onRecordRemoved(record: UserServiceRecord)
}

/** Which app_process a user service runs in. */
public enum class AppProcess {
    /** The device's own, 64-bit where it can be. */
    Default,

    /** The 32-bit one, which the app asked for and the device has. */
    ThirtyTwoBit,
}

/** One user service the server keeps, from the moment it is asked for until it is removed. */
public class UserServiceRecord
internal constructor(
    public val key: UserServiceKey,
    public val versionCode: Int,
    internal var lifetime: UserServiceLifetime,
    onConnectionsGone: (UserServiceRecord) -> Unit,
    onStartTimeout: (UserServiceRecord) -> Unit,
    private val removeFromRegistry: (UserServiceRecord) -> Unit,
) {
    /** Removes the record if it is still kept: its service is destroyed, and its clients told. */
    public fun remove(): Unit = removeFromRegistry(this)

    public val token: String = "${UUID.randomUUID()}-${System.currentTimeMillis()}"

    internal sealed interface State {
        /** Its process is starting; [startTimeout] removes the record if the process never attaches. */
        data object Starting : State

        class Running(val service: IBinder, val death: IBinder.DeathRecipient) : State

        data object Removed : State
    }

    // Guarded by the registry's lock, as is lifetime; changed only by moveTo.
    internal var state: State = State.Starting
        private set

    /** The only way the state changes: Starting to Running, and either to Removed. */
    internal fun moveTo(next: State) {
        val legal =
            when (next) {
                State.Starting -> false
                is State.Running -> state == State.Starting
                State.Removed -> state != State.Removed
            }
        check(legal) { "$key: $state to $next" }
        state = next
    }

    internal val startTimeout = Runnable { onStartTimeout(this) }

    internal val connections =
        object : RemoteCallbackList<IShizukuServiceConnection>() {
            override fun onCallbackDied(callback: IShizukuServiceConnection) = onConnectionsGone(this@UserServiceRecord)
        }

    /** The service, if it runs and answers a ping (a binder call). */
    internal fun pingService(): IBinder? = (state as? State.Running)?.service?.takeIf { it.pingBinder() }
}

/**
 * The user services of every app: started on demand as processes of their own, which hand their binder back to the
 * server, and kept until removed, replaced by a new version, or (when not daemons) left by every client.
 */
public class UserServiceRegistry(private val host: UserServiceHost, private val mainHandler: Handler) {
    private val records = HashMap<UserServiceKey, UserServiceRecord>() // guarded by this
    private val launcher =
        ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(MAX_PENDING_STARTS)) {
            Thread(it, "UserServiceLauncher")
        }

    /** addUserService: the answer a client of [api] expects. */
    public fun add(connection: IShizukuServiceConnection, options: Bundle, callingUid: Int, api: ClientApi): Int {
        val request = requireNotNull(UserServiceOptions.parse(options)) { "no component" }
        val requested = request.options
        val packageInfo = requireOwnPackage(requested.id.component.packageName, callingUid)
        synchronized(this) {
            val existing = records[requested.id.key]
            return when (request.start) {
                UserServiceStart.PeekOnly -> {
                    existing?.connections?.register(connection)
                    val running = existing?.pingService()
                    if (running != null) connectTo(connection, running)
                    when {
                        running == null -> if (api.isV13) NOT_RUNNING_V13 else NOT_RUNNING_LEGACY
                        api.isV13 -> checkNotNull(existing).versionCode
                        else -> RUNNING_LEGACY
                    }
                }
                UserServiceStart.Start -> {
                    val record = reusable(existing, requested) ?: create(requested, packageInfo, callingUid)
                    record.connections.register(connection)
                    record.pingService()?.let { connectTo(connection, it) }
                    STARTED
                }
            }
        }
    }

    /** removeUserService: 0, or 1 when there is no such service. */
    public fun remove(connection: IShizukuServiceConnection?, options: Bundle, callingUid: Int): Int {
        val request = requireNotNull(UserServiceRemoveRequest.parse(options)) { "no component" }
        requireOwnPackage(request.id.component.packageName, callingUid)
        synchronized(this) {
            val record = records[request.id.key] ?: return NO_SUCH_SERVICE
            when (request.removal) {
                UserServiceRemoval.Stop -> removeLocked(record)
                UserServiceRemoval.Disconnect -> connection?.let { record.connections.unregister(it) }
            }
        }
        return REMOVED
    }

    /** attachUserService: a started process hands over its service. */
    public fun attach(service: IBinder, options: Bundle) {
        val token = requireNotNull(UserServiceAttach.parse(options)) { "no token" }.token
        synchronized(this) {
            val record = records.values.find { it.token == token }
            if (record == null || record.state != UserServiceRecord.State.Starting) {
                // A process for a record that timed out, was replaced or removed: it is told what it would have been.
                LOGGER.w("no record is waiting for token %s; destroying the service", token)
                destroy(service)
                return
            }
            mainHandler.removeCallbacks(record.startTimeout)
            val death = IBinder.DeathRecipient { remove(record) }
            try {
                service.linkToDeath(death, 0)
            } catch (_: RemoteException) {
                LOGGER.w("the service for %s died while attaching", record.key)
                removeLocked(record)
                return
            }
            record.moveTo(UserServiceRecord.State.Running(service, death))
            record.broadcast { it.connected(service) }
        }
    }

    @Synchronized
    private fun remove(record: UserServiceRecord) {
        removeLocked(record)
    }

    @Synchronized
    public fun removeForPackage(packageName: String) {
        records.values.filter { it.key.packageName == packageName }.forEach(::removeLocked)
    }

    /** The existing record when it serves [options]: same version, and alive or starting. */
    private fun reusable(existing: UserServiceRecord?, options: UserServiceOptions): UserServiceRecord? {
        existing ?: return null
        val alive =
            when (existing.state) {
                UserServiceRecord.State.Starting -> true
                is UserServiceRecord.State.Running -> existing.pingService() != null
                UserServiceRecord.State.Removed -> false
            }
        if (existing.versionCode != options.versionCode || !alive) {
            LOGGER.i("replacing %s (version %d, alive %b)", existing.key, existing.versionCode, alive)
            removeLocked(existing)
            return null
        }
        existing.lifetime = options.lifetime
        return existing
    }

    private fun create(options: UserServiceOptions, packageInfo: PackageInfo, callingUid: Int): UserServiceRecord {
        val record =
            UserServiceRecord(
                options.id.key,
                options.versionCode,
                options.lifetime,
                onConnectionsGone = ::onConnectionsGone,
                onStartTimeout = {
                    LOGGER.w("%s did not start in %d ms", it.key, START_TIMEOUT_MILLIS)
                    remove(it)
                },
                removeFromRegistry = ::remove,
            )
        records[record.key] = record
        host.onRecordCreated(record, packageInfo)
        mainHandler.postDelayed(record.startTimeout, START_TIMEOUT_MILLIS)

        val launch =
            UserServiceLaunch(
                token = record.token,
                packageName = record.key.packageName,
                className = options.id.component.className,
                uid = callingUid,
                processName = "${record.key.packageName}:${options.processNameSuffix}",
                debug = if (options.debuggable) UserServiceDebug.Debuggable else UserServiceDebug.Off,
            )
        val appProcess =
            if (options.use32BitAppProcess && Build.SUPPORTED_32_BIT_ABIS.isNotEmpty()) AppProcess.ThirtyTwoBit
            else AppProcess.Default
        val command = host.startCommand(launch, appProcess)
        LOGGER.i("starting %s (version %d, %s)", record.key, record.versionCode, record.lifetime)
        try {
            launcher.execute { start(record, command) }
        } catch (_: RejectedExecutionException) {
            LOGGER.e("%d user services are starting already; not starting %s", MAX_PENDING_STARTS, record.key)
            removeLocked(record)
        }
        return record
    }

    /** Runs [command], which starts the process in the background and returns at once. */
    private fun start(record: UserServiceRecord, command: String) {
        val exitCode = runShell(command)
        if (exitCode != 0) {
            LOGGER.e("the shell starting %s failed (exit code %s)", record.key, exitCode)
            remove(record)
        }
    }

    /** The shell's exit code, or null when it could not run or did not return in time. */
    private fun runShell(command: String): Int? =
        try {
            // No output is read, so none is kept: the service's process would block on a full pipe.
            awaitShell(Runtime.getRuntime().exec(arrayOf(SHELL, "-c", "exec </dev/null >/dev/null 2>&1; $command")))
        } catch (e: IOException) {
            LOGGER.e(e, "could not run the shell")
            null
        }

    private fun awaitShell(sh: Process): Int? {
        sh.outputStream.close()
        sh.inputStream.close()
        sh.errorStream.close()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHELL_TIMEOUT_MILLIS)
        while (System.nanoTime() < deadline) {
            try {
                return sh.exitValue()
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(SHELL_POLL_MILLIS)
            }
        }
        sh.destroy()
        return null
    }

    private fun onConnectionsGone(record: UserServiceRecord) {
        synchronized(this) {
            if (record.lifetime == UserServiceLifetime.WhileBound && record.connections.registeredCallbackCount == 0) {
                LOGGER.i("%s is not a daemon and every client is gone", record.key)
                removeLocked(record)
            }
        }
    }

    private fun removeLocked(record: UserServiceRecord) {
        val state = record.state
        if (state == UserServiceRecord.State.Removed) return
        records.remove(record.key, record)
        record.moveTo(UserServiceRecord.State.Removed)
        when (state) {
            UserServiceRecord.State.Starting -> mainHandler.removeCallbacks(record.startTimeout)
            is UserServiceRecord.State.Running -> {
                state.service.unlinkToDeath(state.death, 0)
                destroy(state.service)
            }
            UserServiceRecord.State.Removed -> Unit
        }
        record.broadcast { it.died() }
        record.connections.kill()
        host.onRecordRemoved(record)
        LOGGER.i("removed %s", record.key)
    }

    /** The package [packageName] if it belongs to [callingUid]'s app; throws otherwise. */
    private fun requireOwnPackage(packageName: String, callingUid: Int): PackageInfo {
        val info =
            PackageManagerApis.getPackageInfoNoThrow(packageName, MATCH_UNINSTALLED_PACKAGES, Uids.userId(callingUid))
        val appUid = info?.applicationInfo?.uid ?: throw SecurityException("unable to find package $packageName")
        if (Uids.appId(appUid) != Uids.appId(callingUid)) {
            throw SecurityException("package $packageName is not owned by ${Uids.appId(callingUid)}")
        }
        return info
    }

    private fun UserServiceRecord.broadcast(call: (IShizukuServiceConnection) -> Unit) {
        val count = connections.beginBroadcast()
        try {
            repeat(count) { i ->
                try {
                    call(connections.getBroadcastItem(i))
                } catch (e: RemoteException) {
                    LOGGER.d("a connection to %s died: %s", key, e.message)
                }
            }
        } finally {
            connections.finishBroadcast()
        }
    }

    private fun connectTo(connection: IShizukuServiceConnection, service: IBinder) {
        try {
            connection.connected(service)
        } catch (e: RemoteException) {
            LOGGER.d("a connection died before it was connected: %s", e.message)
        }
    }

    private companion object {
        val LOGGER = Logger("UserServices")

        const val SHELL = "/system/bin/sh"
        const val SHELL_TIMEOUT_MILLIS = 10_000L
        const val SHELL_POLL_MILLIS = 20L
        const val MAX_PENDING_STARTS = 32
        const val START_TIMEOUT_MILLIS = 30_000L

        // PackageManager.MATCH_UNINSTALLED_PACKAGES, which the hidden API's int flags overload takes.
        const val MATCH_UNINSTALLED_PACKAGES = 0x00002000L

        const val STARTED = 0
        const val REMOVED = 0
        const val NO_SUCH_SERVICE = 1
        const val RUNNING_LEGACY = 0
        const val NOT_RUNNING_LEGACY = 1
        const val NOT_RUNNING_V13 = -1
    }
}

/** Tells a user service to clean up and exit, as removing it does. */
internal fun destroy(service: IBinder) {
    if (!service.pingBinder()) return
    val data = Parcel.obtain()
    try {
        // A user service's binder carries its AIDL descriptor; the app's stub checks it before destroy.
        data.writeInterfaceToken(service.interfaceDescriptor.orEmpty())
        service.transact(Transactions.USER_SERVICE_DESTROY, data, null, Binder.FLAG_ONEWAY)
    } catch (e: RemoteException) {
        Logger("UserServices").d("destroy: the service already died: %s", e.message)
    } finally {
        data.recycle()
    }
}
