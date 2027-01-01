package rikka.shizuku.server

import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.SELinux
import android.os.SystemProperties
import android.system.Os
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kirizuku.kish.KishService
import kirizuku.log.Log
import kirizuku.log.ServerEvent
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuService
import moe.shizuku.server.IShizukuServiceConnection
import rikka.hidden.compat.PackageManagerApis
import rikka.hidden.compat.PermissionManagerApis
import rikka.shizuku.protocol.AttachRequest
import rikka.shizuku.protocol.BindReply
import rikka.shizuku.protocol.ClientApi
import rikka.shizuku.protocol.ClientPermission
import rikka.shizuku.protocol.PermissionDecision
import rikka.shizuku.protocol.Protocol
import rikka.shizuku.protocol.ServerInfo
import rikka.shizuku.protocol.Transactions

/**
 * The Shizuku service, for apps built against any Shizuku-API from 11 on. What is particular to one server (its
 * manager, where it keeps permissions, how it starts user services) is the [host]'s.
 */
public class ShizukuServer(
    private val host: ServerHost,
    public val userServices: UserServiceRegistry,
) : IShizukuService.Stub() {
    private val kish = KishService(::enforceCallingPermission)
    public val clients: Clients = Clients(::onClientDied)

    /** Those that newProcess started and that still run. */
    private val processes = ConcurrentHashMap.newKeySet<RemoteProcess>()

    private val uid = Os.getuid()
    private val pid = Os.getpid()
    private val seLinuxContext: String? =
        try {
            SELinux.getContext()
        } catch (
            // A device without SELinux, or one whose policy hides the context, has none to report.
            @Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            Log.event(ServerEvent.SelinuxContextMissing(e))
            null
        }

    /** Lets the call through when it comes from the server, the manager, or a client with permission. */
    public fun enforceCallingPermission(func: String) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        if (callingUid == uid || host.isManager(callingUid)) return
        val denial =
            refusal(host.accessFor(callingUid))
                ?: refusalOf(clients.find(callingUid, callingPid), callingUid, callingPid)
        denial?.let { throw denied(func, callingUid, callingPid, it) }
    }

    /** [client] is found after the host was asked for access, which is what ends a grant whose time is over. */
    private fun refusalOf(client: Client?, callingUid: Int, callingPid: Int): Denial? =
        when {
            client != null -> if (client.allowed) null else Denial.NoPermission
            // The user's answer counts more than the platform's, which a failed revoke leaves behind.
            host.storedGrant(callingUid) != Denied && host.hasRuntimePermission(callingUid, callingPid) -> null
            else -> Denial.NotClient
        }

    private fun refusal(access: Access): Denial? =
        when (access) {
            Access.Open -> null
            Access.Paused -> Denial.Paused
            Access.UserBlocked -> Denial.UserBlocked
        }

    /** Allowed and not held back: what an app is told about its own permission. */
    private fun mayUse(client: ClientId): Boolean =
        host.accessFor(client.uid) == Access.Open && clients.find(client.uid, client.pid)?.allowed == true

    /**
     * The host changed who may use the server: what apps that may no longer have running here is stopped. The manager's
     * is kept, as kirizuku's own features run in it.
     */
    public fun onAccessChanged() {
        stopWorkOf(::isHeldBack)
    }

    private fun isHeldBack(owner: Int): Boolean =
        owner != uid && !host.isManager(owner) && host.accessFor(owner) != Access.Open

    /** Ends the user services, processes and shells of every app that [mustGo] names. */
    public fun stopWorkOf(mustGo: (uid: Int) -> Boolean) {
        val stopped = userServices.removeOwnedBy(mustGo)
        processes.filter { mustGo(it.uid) }.forEach { it.kill() }
        kish.terminateOwnedBy(mustGo)
        if (stopped > 0) Log.event(ServerEvent.UserServicesStopped(stopped))
    }

    /** For work that a call just started: access may have been taken back before it was there to be stopped. */
    private fun stopIfRefusedSince(callingUid: Int, callingPid: Int) {
        if (callingUid == uid || host.isManager(callingUid)) return
        val isAllowed =
            host.accessFor(callingUid) == Access.Open &&
                // The app's own process may be gone by now, and a grant for a time never has the platform's permission.
                (host.storedGrant(callingUid) == Allowed ||
                    clients.ofUid(callingUid).any { it.allowed } ||
                    refusalOf(null, callingUid, callingPid) == null)
        if (!isAllowed) stopWorkOf { it == callingUid }
    }

    private fun onClientDied(id: ClientId) {
        kish.onClientDied(id.uid, id.pid)
        if (clients.ofUid(id.uid).isEmpty()) userServices.onLastClientDied(id.uid)
    }

    /** Lets the call through when it comes from the server or the manager. */
    public fun enforceManagerPermission(func: String) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        if (callingPid == pid || host.isManager(callingUid)) return
        throw denied(func, callingUid, callingPid, NotManager)
    }

    private enum class Denial(val text: String, val event: (uid: Int) -> ServerEvent) {
        NoPermission("requires permission", ServerEvent::CallDeniedNoPermission),
        NotClient("is not an attached client", ServerEvent::CallDeniedNotClient),
        NotManager("is not the manager", ServerEvent::CallDeniedNotManager),
        NotOwner("does not own the package it names", ServerEvent::CallDeniedNotOwner),
        Paused("is held back: app access is paused", ServerEvent::CallDeniedPaused),
        UserBlocked("runs in a user or profile that is not served", ServerEvent::CallDeniedUserBlocked),
        ToServer("may not be forwarded to the server itself", ServerEvent::CallDeniedToServer),
    }

    private fun denied(func: String, uid: Int, pid: Int, why: Denial): SecurityException {
        Log.event(why.event(uid))
        return SecurityException("Permission Denial: $func from uid=$uid, pid=$pid ${why.text}")
    }

    private fun requireClient(): Client {
        val callingUid = Binder.getCallingUid()
        val client = clients.find(callingUid, Binder.getCallingPid())
        if (client == null) Log.event(ServerEvent.CallDeniedNotClient(callingUid))
        return checkNotNull(client) { "Not an attached client" }
    }

    private fun callerIsServer() = Binder.getCallingUid() == uid || Binder.getCallingPid() == pid

    override fun getVersion(): Int {
        enforceCallingPermission("getVersion")
        return Protocol.SERVER_VERSION
    }

    override fun getUid(): Int {
        enforceCallingPermission("getUid")
        return uid
    }

    override fun checkPermission(permission: String?): Int {
        enforceCallingPermission("checkPermission")
        return PermissionManagerApis.checkPermission(permission, uid)
    }

    override fun getSELinuxContext(): String? {
        enforceCallingPermission("getSELinuxContext")
        return checkNotNull(seLinuxContext) { "no SELinux context" }
    }

    override fun getSystemProperty(name: String?, defaultValue: String?): String? {
        enforceCallingPermission("getSystemProperty")
        return carried { SystemProperties.get(name, defaultValue) }
    }

    override fun setSystemProperty(name: String?, value: String?) {
        enforceCallingPermission("setSystemProperty")
        carried { SystemProperties.set(name, value) }
    }

    /**
     * A refused property is a bare RuntimeException, which binder drops: the caller would read it as done. Upstream's
     * server answers with this one.
     */
    private inline fun <T> carried(call: () -> T): T =
        try {
            call()
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            throw IllegalStateException(e.message, e)
        }

    override fun newProcess(cmd: Array<String>?, env: Array<String>?, dir: String?): IRemoteProcess {
        enforceCallingPermission("newProcess")
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        val process =
            try {
                Runtime.getRuntime().exec(requireNotNull(cmd) { "no command" }, env, dir?.let(::File))
            } catch (e: IOException) {
                // Binder carries only runtime exceptions back to the caller.
                throw IllegalStateException(e.message, e)
            }
        val owner = clients.find(callingUid, callingPid)?.application?.asBinder()
        return RemoteProcess(
                process,
                callingUid,
                owner,
                onExit = {
                    val _ = processes.remove(it)
                },
            )
            .also {
                val _ = processes.add(it)
                it.watch()
                stopIfRefusedSince(callingUid, callingPid)
            }
    }

    override fun addUserService(conn: IShizukuServiceConnection?, args: Bundle?): Int {
        enforceCallingPermission("addUserService")
        val api =
            clients.find(Binder.getCallingUid(), Binder.getCallingPid())?.api
                ?: ClientApi.Versioned(Protocol.SERVER_VERSION)
        return userServices
            .add(
                requireNotNull(conn) { "no connection" },
                requireNotNull(args) { "no options" },
                Binder.getCallingUid(),
                api,
            )
            .also { stopIfRefusedSince(Binder.getCallingUid(), Binder.getCallingPid()) }
    }

    override fun removeUserService(conn: IShizukuServiceConnection?, args: Bundle?): Int {
        enforceCallingPermission("removeUserService")
        return userServices.remove(conn, requireNotNull(args) { "no options" }, Binder.getCallingUid())
    }

    override fun attachUserService(binder: IBinder?, options: Bundle?) {
        enforceManagerPermission("attachUserService")
        userServices.attach(requireNotNull(binder) { "no binder" }, requireNotNull(options) { "no options" })
    }

    override fun requestPermission(requestCode: Int) {
        if (callerIsServer()) return
        val client = requireClient()
        when {
            // Held back, it is not asked: the answer would be one it cannot act on.
            host.accessFor(client.id.uid) != Access.Open -> client.dispatchPermissionResult(requestCode, Denied)
            mayUse(client.id) -> client.dispatchPermissionResult(requestCode, Allowed)
            host.storedGrant(client.id.uid) == Denied -> client.dispatchPermissionResult(requestCode, Denied)
            else -> host.showPermissionConfirmation(client, requestCode)
        }
    }

    override fun checkSelfPermission(): Boolean = callerIsServer() || mayUse(requireClient().id)

    override fun shouldShowRequestPermissionRationale(): Boolean {
        if (callerIsServer()) return true
        return host.storedGrant(requireClient().id.uid) == Denied
    }

    override fun attachApplication(application: IShizukuApplication?, args: Bundle?) {
        val request = args?.let(AttachRequest::parse) ?: return
        attach(application ?: return, request)
    }

    private fun attach(application: IShizukuApplication, request: AttachRequest) {
        val id = ClientId(Binder.getCallingUid(), Binder.getCallingPid())
        if (request.packageName !in PackageManagerApis.getPackagesForUidNoThrow(id.uid)) {
            throw denied("attachApplication", id.uid, id.pid, NotOwner)
        }
        if (!host.isManager(id.uid) && host.accessFor(id.uid) == Access.UserBlocked) {
            throw denied("attachApplication", id.uid, id.pid, Denial.UserBlocked)
        }
        val allowed = host.storedGrant(id.uid) == Allowed
        val attached = clients.attach(id, request.packageName, request.api, application, allowed) ?: return
        // Decided since it was read, while this client was not listed yet to be told.
        val isAllowedNow = host.storedGrant(id.uid) == Allowed
        if (isAllowedNow != allowed) {
            val _ = clients.setAllowed(id, isAllowedNow)
        }
        val client = if (isAllowedNow == allowed) attached else attached.copy(allowed = isAllowedNow)
        Log.event(ServerEvent.ClientAttached(request.packageName, id.uid))

        val isManager = request.packageName == host.managerPackageName
        host.onAttached(client)
        // Libraries from 12.2.0 wrap binders the API 13 way but attach the old way; a server that answers them as API
        // 13 then misreads their transactRemote, so they are told this is API 12.
        val version = if (request.api == Legacy) LEGACY_REPLY_VERSION else Protocol.SERVER_VERSION
        val permission = if (mayUse(client.id)) ClientPermission.Granted else ClientPermission.Undecided
        val reply =
            BindReply(
                ServerInfo(uid, version, Protocol.SERVER_PATCH_VERSION, seLinuxContext),
                permission.takeUnless { isManager },
            )
        try {
            application.bindApplication(reply.toBundle())
        } catch (e: android.os.RemoteException) {
            Log.event(ServerEvent.ClientBindFailed(request.packageName, id.uid, e))
        }
    }

    override fun exit() {
        enforceManagerPermission("exit")
        host.exit()
    }

    override fun dispatchPermissionConfirmationResult(
        requestUid: Int,
        requestPid: Int,
        requestCode: Int,
        data: Bundle?,
    ) {
        if (!callerIsManager()) return
        val decision = PermissionDecision.parse(data ?: return)
        Log.event(decided(decision, requestUid))
        var grant = decision.grant

        // For every process of the app that runs: one may ask on screen for another that works in the background.
        if (decision.duration == Permanent) {
            // First, so that a process that attaches meanwhile reads it.
            val packages = clients.ofUid(requestUid).map { it.packageName }
            if (!host.onPermanentDecision(requestUid, packages, grant)) grant = Denied
        } else if (host.storedGrant(requestUid) == Allowed) {
            // Allowed for good elsewhere while the question was open.
            grant = Allowed
        }
        clients.ofUid(requestUid).forEach { client ->
            clients.setAllowed(client.id, grant == Allowed)
            if (client.id.pid == requestPid) client.dispatchPermissionResult(requestCode, grant)
        }
        // What an earlier yes for once had started.
        if (grant == Denied) stopWorkOf { it == requestUid }
    }

    // Asked by anyone but the manager, these answer nothing rather than throw, as upstream's server does.
    override fun getFlagsForUid(uid: Int, mask: Int): Int = if (callerIsManager()) host.getFlagsForUid(uid, mask) else 0

    override fun updateFlagsForUid(uid: Int, mask: Int, value: Int) {
        if (callerIsManager()) host.updateFlagsForUid(uid, mask, value)
    }

    private fun callerIsManager(): Boolean =
        host.isManager(Binder.getCallingUid()).also {
            if (!it) Log.event(ServerEvent.CallDeniedNotManager(Binder.getCallingUid()))
        }

    private fun decided(decision: PermissionDecision, uid: Int): ServerEvent =
        when (decision.grant) {
            Allowed ->
                if (decision.duration == Permanent) ServerEvent.PermissionAllowed(uid)
                else ServerEvent.PermissionAllowedOnce(uid)
            Denied ->
                if (decision.duration == Permanent) ServerEvent.PermissionDenied(uid)
                else ServerEvent.PermissionDeniedOnce(uid)
        }

    // The calls only upstream Sui makes; this server is not Sui.
    override fun dispatchPackageChanged(intent: Intent?): Unit = Unit

    override fun isHidden(uid: Int): Boolean = false

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        when (code) {
            Transactions.TRANSACT_REMOTE -> {
                data.enforceInterface(Protocol.DESCRIPTOR)
                transactRemote(data, reply, flags)
                true
            }
            Transactions.ATTACH_APPLICATION_V11 -> {
                data.enforceInterface(Protocol.DESCRIPTOR)
                val application = IShizukuApplication.Stub.asInterface(data.readStrongBinder())
                val packageName = data.readString()
                if (application != null && packageName != null) {
                    attach(application, AttachRequest(packageName, Legacy))
                }
                reply?.writeNoException()
                true
            }
            else ->
                onKishTransact(code, data, reply, flags) ||
                    host.onTransact(code, data, reply, flags) ||
                    super.onTransact(code, data, reply, flags)
        }

    private fun onKishTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val caller = ClientId(Binder.getCallingUid(), Binder.getCallingPid())
        val wasAttached = clients.find(caller.uid, caller.pid) != null
        if (!kish.onTransact(code, data, reply, flags)) return false
        stopIfRefusedSince(caller.uid, caller.pid)
        // It died while its shell was being made, before there was one for its death to end.
        if (wasAttached && clients.find(caller.uid, caller.pid) == null) kish.onClientDied(caller.uid, caller.pid)
        return true
    }

    /** Forwards a client's transaction to another binder, as the server. */
    private fun transactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        enforceCallingPermission("transactRemote")
        val target = requireNotNull(data.readStrongBinder()) { "no target binder" }
        // A binder of this process: the call would come from the server, which may do what only the manager may, and
        // what it starts would be nobody's to stop.
        if (target is Binder) {
            throw denied("transactRemote", Binder.getCallingUid(), Binder.getCallingPid(), ToServer)
        }
        val code = data.readInt()
        val client = clients.find(Binder.getCallingUid(), Binder.getCallingPid())
        // API 13 clients send their own flags, and the transaction to the server is synchronous; older ones send the
        // flags they meant as this transaction's.
        val targetFlags = if (client?.api?.isV13 == true) data.readInt() else flags

        val forwarded = Parcel.obtain()
        val identity = Binder.clearCallingIdentity()
        try {
            forwarded.appendFrom(data, data.dataPosition(), data.dataAvail())
            target.transact(code, forwarded, reply, targetFlags)
        } finally {
            Binder.restoreCallingIdentity(identity)
            forwarded.recycle()
        }
    }

    private companion object {
        const val LEGACY_REPLY_VERSION = 12
    }
}
