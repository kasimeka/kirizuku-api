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
import kirizuku.log.Log
import kirizuku.log.ServerEvent
import kotlin.concurrent.thread
import moe.shizuku.server.IShizukuServiceConnection
import rikka.hidden.compat.PackageManagerApis
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.Transactions
import rikka.shizuku.protocol.UserServiceAttach
import rikka.shizuku.protocol.UserServiceKey
import rikka.shizuku.protocol.UserServiceLifetime
import rikka.shizuku.protocol.UserServiceOptions
import rikka.shizuku.protocol.UserServiceRemoveRequest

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
    options: UserServiceOptions,
    /** The app that asked for it. */
    public val uid: Int,
    onConnectionsGone: (UserServiceRecord) -> Unit,
    onStartTimeout: (UserServiceRecord) -> Unit,
    private val removeFromRegistry: (UserServiceRecord) -> Unit,
) {
    public val key: UserServiceKey = options.id.key
    public val versionCode: Int = options.versionCode
    internal var lifetime: UserServiceLifetime = options.lifetime

    /** Removes the record if it is still kept: its service is destroyed, and its clients told. */
    public fun remove(): Unit = removeFromRegistry(this)

    public val token: String = "${UUID.randomUUID()}-${System.currentTimeMillis()}"

    internal sealed interface State {
        /** Its process is starting; [startTimeout] removes the record if the process never attaches. */
        data object Starting : State

        /** [descriptor] is asked for once, before the registry's lock: the app answers it, whenever it likes. */
        class Running(val service: IBinder, val descriptor: String, val death: IBinder.DeathRecipient) : State

        data object Removed : State
    }

    // Guarded by the registry's lock, as is lifetime; changed only by moveTo.
    internal var state: State = Starting
        private set

    /** The only way the state changes: Starting to Running, and either to Removed. */
    internal fun moveTo(next: State) {
        val legal =
            when (next) {
                Starting -> false
                is Running -> state == Starting
                Removed -> state != Removed
            }
        check(legal) { "$key: $state to $next" }
        state = next
    }

    internal val startTimeout = Runnable { onStartTimeout(this) }

    internal val connections =
        object : RemoteCallbackList<IShizukuServiceConnection>() {
            override fun onCallbackDied(callback: IShizukuServiceConnection) = onConnectionsGone(this@UserServiceRecord)
        }

    /** The service, if its process lives. Not a ping: a busy app would hold the lock, and every other app, up. */
    internal fun liveService(): IBinder? = (state as? Running)?.service?.takeIf { it.isBinderAlive }
}

/**
 * The user services of every app: started on demand as processes of their own, which hand their binder back to the
 * server, and kept until removed, replaced by a new version, or (when not daemons) left by every client.
 */
public class UserServiceRegistry(private val host: UserServiceHost, private val mainHandler: Handler) {
    /** The same app in two Android users has two services. */
    private data class RecordId(val userId: Int, val key: UserServiceKey)

    private val records = HashMap<RecordId, UserServiceRecord>() // guarded by this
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
            val existing = records[RecordId(Uids.userId(callingUid), requested.id.key)]
            return when (request.start) {
                PeekOnly -> {
                    existing?.connections?.register(connection)
                    val running = existing?.liveService()
                    if (running != null) connectTo(connection, running)
                    when {
                        running == null -> if (api.isV13) NOT_RUNNING_V13 else NOT_RUNNING_LEGACY
                        api.isV13 -> checkNotNull(existing).versionCode
                        else -> RUNNING_LEGACY
                    }
                }
                Start -> {
                    val record = reusable(existing, requested)
                    if (record == null) {
                        create(requested, packageInfo, callingUid, connection)
                    } else {
                        record.connections.register(connection)
                        record.liveService()?.let { connectTo(connection, it) }
                    }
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
            val record = records[RecordId(Uids.userId(callingUid), request.id.key)] ?: return NO_SUCH_SERVICE
            when (request.removal) {
                Stop -> removeLocked(record, TellDied)
                Disconnect -> connection?.let { record.connections.unregister(it) }
            }
        }
        return REMOVED
    }

    /** attachUserService: a started process hands over its service. */
    public fun attach(service: IBinder, options: Bundle) {
        val token = requireNotNull(UserServiceAttach.parse(options)) { "no token" }.token
        val descriptor =
            try {
                service.interfaceDescriptor.orEmpty()
            } catch (_: RemoteException) {
                // Its process died, which linkToDeath finds out below.
                ""
            }
        synchronized(this) {
            val record = records.values.find { it.token == token }
            if (record == null || record.state != Starting) {
                // A process for a record that timed out, was replaced or removed. A service without a destroy method
                // ignores the first; the exception ends its process, which waits for this answer.
                Log.event(ServerEvent.UserServiceUnexpected)
                destroy(service, descriptor)
                throw IllegalArgumentException("unable to find token $token")
            }
            mainHandler.removeCallbacks(record.startTimeout)
            val death = IBinder.DeathRecipient { remove(record) }
            try {
                service.linkToDeath(death, 0)
            } catch (_: RemoteException) {
                Log.event(ServerEvent.UserServiceDiedAttaching(record.key.packageName))
                removeLocked(record, TellDied)
                return
            }
            record.moveTo(UserServiceRecord.State.Running(service, descriptor, death))
            record.broadcast { it.connected(service) }
        }
    }

    @Synchronized
    private fun remove(record: UserServiceRecord) {
        removeLocked(record, TellDied)
    }

    /**
     * The last process of [uid]'s app is gone: a service that runs only while it is bound goes with it when no
     * connection of its own is left to tell of that, as after an unbind.
     */
    @Synchronized
    internal fun onLastClientDied(uid: Int) {
        records.values.filter { it.uid == uid }.forEach(::removeIfUnbound)
    }

    /**
     * Removes the services of every app [mustGo] says may no longer have one; how many went. The app holds the
     * service's own binder, so one that does not end when it is told to is killed.
     */
    @Synchronized
    public fun removeOwnedBy(mustGo: (uid: Int) -> Boolean): Int {
        val gone = records.values.filter { mustGo(it.uid) }
        gone.forEach { removeLocked(it, TellDied) }
        if (gone.isNotEmpty()) {
            thread(name = "UserService end", isDaemon = true) {
                Thread.sleep(CLEAN_UP_MILLIS)
                gone.forEach { MarkedProcesses.kill(it.token) }
            }
        }
        return gone.size
    }

    /** The existing record when it serves [options]: same version, and alive or starting. */
    private fun reusable(existing: UserServiceRecord?, options: UserServiceOptions): UserServiceRecord? {
        existing ?: return null
        val alive =
            when (existing.state) {
                Starting -> true
                is Running -> existing.liveService() != null
                Removed -> false
            }
        if (existing.versionCode != options.versionCode || !alive) {
            Log.event(ServerEvent.UserServiceReplaced(existing.key.packageName))
            // Clients bind with the same connection again, and let go of one that is told its service died.
            removeLocked(existing, KeepQuiet)
            return null
        }
        existing.lifetime = options.lifetime
        return existing
    }

    /** [connection] is there before anything can fail, to be told of it. */
    private fun create(
        options: UserServiceOptions,
        packageInfo: PackageInfo,
        callingUid: Int,
        connection: IShizukuServiceConnection,
    ) {
        val record =
            UserServiceRecord(
                options,
                callingUid,
                onConnectionsGone = ::onConnectionsGone,
                onStartTimeout = {
                    Log.event(ServerEvent.UserServiceStartTimeout(it.key.packageName))
                    remove(it)
                },
                removeFromRegistry = ::remove,
            )
        record.connections.register(connection)
        records[RecordId(Uids.userId(callingUid), record.key)] = record
        host.onRecordCreated(record, packageInfo)
        mainHandler.postDelayed(record.startTimeout, START_TIMEOUT_MILLIS)

        val launch =
            UserServiceLaunch(
                token = record.token,
                packageName = record.key.packageName,
                className = options.id.component.className,
                uid = callingUid,
                processName = "${record.key.packageName}:${options.processNameSuffix}",
                debug = if (options.debuggable) Debuggable else Off,
            )
        val appProcess =
            if (options.use32BitAppProcess && Build.SUPPORTED_32_BIT_ABIS.isNotEmpty()) AppProcess.ThirtyTwoBit
            else AppProcess.Default
        val command = MarkedProcesses.marked(record.token, host.startCommand(launch, appProcess))
        Log.event(ServerEvent.UserServiceStarting(record.key.packageName))
        try {
            launcher.execute { start(record, command) }
        } catch (_: RejectedExecutionException) {
            Log.event(ServerEvent.UserServiceQueueFull(record.key.packageName, MAX_PENDING_STARTS))
            removeLocked(record, TellDied)
        }
    }

    /** Runs [command], which starts the process in the background and returns at once. */
    private fun start(record: UserServiceRecord, command: String) {
        // Removed while it waited for its turn: a process for it would have nobody to attach to.
        if (synchronized(this) { record.state != Starting }) return
        val exitCode = runShell(command)
        if (exitCode != 0) {
            // Null was recorded where it was decided: the shell could not run, or did not finish.
            exitCode?.let { Log.event(ServerEvent.UserServiceShellFailed(record.key.packageName, it)) }
            remove(record)
        }
    }

    /** The shell's exit code, or null when it could not run or did not return in time. */
    private fun runShell(command: String): Int? =
        try {
            // No output is read, so none is kept: the service's process would block on a full pipe.
            awaitShell(Runtime.getRuntime().exec(arrayOf(SHELL, "-c", "exec </dev/null >/dev/null 2>&1; $command")))
        } catch (e: IOException) {
            Log.event(ServerEvent.UserServiceShellUnavailable(e))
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
        Log.event(ServerEvent.UserServiceShellTimedOut)
        return null
    }

    private fun onConnectionsGone(record: UserServiceRecord) {
        synchronized(this) { removeIfUnbound(record) }
    }

    private fun removeIfUnbound(record: UserServiceRecord) {
        if (record.lifetime == WhileBound && record.connections.registeredCallbackCount == 0) {
            Log.event(ServerEvent.UserServiceUnbound(record.key.packageName))
            removeLocked(record, TellDied)
        }
    }

    /** What the clients of a removed service hear from the server. */
    private enum class Farewell {
        TellDied,

        /** Nothing: its death, if they watch it, is all that upstream's server lets them know. */
        KeepQuiet,
    }

    private fun removeLocked(record: UserServiceRecord, farewell: Farewell) {
        val state = record.state
        if (state == Removed) return
        records.remove(RecordId(Uids.userId(record.uid), record.key), record)
        record.moveTo(Removed)
        when (state) {
            Starting -> mainHandler.removeCallbacks(record.startTimeout)
            is Running -> {
                state.service.unlinkToDeath(state.death, 0)
                destroy(state.service, state.descriptor)
            }
            Removed -> Unit
        }
        if (farewell == TellDied) record.broadcast { it.died() }
        record.connections.kill()
        host.onRecordRemoved(record)
        Log.event(ServerEvent.UserServiceRemoved(record.key.packageName))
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
                } catch (_: RemoteException) {
                    // A connection that died is dropped by the callback list itself.
                }
            }
        } finally {
            connections.finishBroadcast()
        }
    }

    private fun connectTo(connection: IShizukuServiceConnection, service: IBinder) {
        try {
            connection.connected(service)
        } catch (_: RemoteException) {
            // It died before it was connected: the callback list drops it.
        }
    }

    private companion object {
        const val SHELL = "/system/bin/sh"
        const val SHELL_TIMEOUT_MILLIS = 10_000L
        const val SHELL_POLL_MILLIS = 20L
        const val MAX_PENDING_STARTS = 32
        const val START_TIMEOUT_MILLIS = 30_000L

        /** What a service has to clean up in once its app may no longer have it. */
        const val CLEAN_UP_MILLIS = 1_000L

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

/** Tells a user service to clean up and exit, as removing it does. One way, so that it waits for no app. */
internal fun destroy(service: IBinder, descriptor: String) {
    val data = Parcel.obtain()
    try {
        // A user service's binder carries its AIDL descriptor; the app's stub checks it before destroy.
        data.writeInterfaceToken(descriptor)
        service.transact(Transactions.USER_SERVICE_DESTROY, data, null, Binder.FLAG_ONEWAY)
    } catch (_: RemoteException) {
        // It died already, which is what destroy asks of it.
    } finally {
        data.recycle()
    }
}
