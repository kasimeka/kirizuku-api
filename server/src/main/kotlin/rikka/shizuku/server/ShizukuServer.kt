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
import kirizuku.kish.KishService
import kirizuku.log.Log
import kirizuku.log.ServerEvent
import kirizuku.log.ServerWhat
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
import rikka.shizuku.protocol.Grant
import rikka.shizuku.protocol.GrantDuration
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
    public val clients: Clients = Clients()
    private val kish = KishService(::enforceCallingPermission)

    private val uid = Os.getuid()
    private val pid = Os.getpid()
    private val seLinuxContext: String? =
        try {
            SELinux.getContext()
        } catch (
            // A device without SELinux, or one whose policy hides the context, has none to report.
            @Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            Log.event(ServerEvent.of(ServerWhat.SELINUX_CONTEXT_MISSING).withError(e))
            null
        }

    /** Lets the call through when it comes from the server, the manager, or a client with permission. */
    public fun enforceCallingPermission(func: String) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        val client = clients.find(callingUid, callingPid)
        val denial =
            when {
                callingUid == uid || host.isManager(callingUid) -> null
                client != null -> if (client.allowed) null else Denial.NoPermission
                host.hasRuntimePermission(callingUid, callingPid) -> null
                else -> Denial.NotClient
            }
        denial?.let { throw denied(func, callingUid, callingPid, it) }
    }

    /** Lets the call through when it comes from the server or the manager. */
    public fun enforceManagerPermission(func: String) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        if (callingPid == pid || host.isManager(callingUid)) return
        throw denied(func, callingUid, callingPid, Denial.NotManager)
    }

    private enum class Denial(val text: String, val what: ServerWhat) {
        NoPermission("requires permission", ServerWhat.CALL_DENIED_NO_PERMISSION),
        NotClient("is not an attached client", ServerWhat.CALL_DENIED_NOT_CLIENT),
        NotManager("is not the manager", ServerWhat.CALL_DENIED_NOT_MANAGER),
        NotOwner("does not own the package it names", ServerWhat.CALL_DENIED_NOT_OWNER),
    }

    private fun denied(func: String, uid: Int, pid: Int, why: Denial): SecurityException {
        Log.event(ServerEvent.of(why.what).withUid(uid))
        return SecurityException("Permission Denial: $func from uid=$uid, pid=$pid ${why.text}")
    }

    private fun requireClient(): Client {
        val callingUid = Binder.getCallingUid()
        val client = clients.find(callingUid, Binder.getCallingPid())
        if (client == null) Log.event(ServerEvent.of(ServerWhat.CALL_DENIED_NOT_CLIENT).withUid(callingUid))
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
        return SystemProperties.get(name, defaultValue)
    }

    override fun setSystemProperty(name: String?, value: String?) {
        enforceCallingPermission("setSystemProperty")
        SystemProperties.set(name, value)
    }

    override fun newProcess(cmd: Array<String>?, env: Array<String>?, dir: String?): IRemoteProcess {
        enforceCallingPermission("newProcess")
        val callingUid = Binder.getCallingUid()
        val process =
            try {
                Runtime.getRuntime().exec(requireNotNull(cmd) { "no command" }, env, dir?.let(::File))
            } catch (e: IOException) {
                // Binder carries only runtime exceptions back to the caller.
                throw IllegalStateException(e.message, e)
            }
        val owner = clients.find(callingUid, Binder.getCallingPid())?.application?.asBinder()
        return RemoteProcess(process, owner)
    }

    override fun addUserService(conn: IShizukuServiceConnection?, args: Bundle?): Int {
        enforceCallingPermission("addUserService")
        val api =
            clients.find(Binder.getCallingUid(), Binder.getCallingPid())?.api
                ?: ClientApi.Versioned(Protocol.SERVER_VERSION)
        return userServices.add(
            requireNotNull(conn) { "no connection" },
            requireNotNull(args) { "no options" },
            Binder.getCallingUid(),
            api,
        )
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
            client.allowed -> client.dispatchPermissionResult(requestCode, Grant.Allowed)
            host.storedGrant(client.id.uid) == Grant.Denied ->
                client.dispatchPermissionResult(requestCode, Grant.Denied)
            else -> host.showPermissionConfirmation(client, requestCode)
        }
    }

    override fun checkSelfPermission(): Boolean = callerIsServer() || requireClient().allowed

    override fun shouldShowRequestPermissionRationale(): Boolean {
        if (callerIsServer()) return true
        return host.storedGrant(requireClient().id.uid) == Grant.Denied
    }

    override fun attachApplication(application: IShizukuApplication?, args: Bundle?) {
        val request = args?.let(AttachRequest::parse) ?: return
        attach(application ?: return, request)
    }

    private fun attach(application: IShizukuApplication, request: AttachRequest) {
        val id = ClientId(Binder.getCallingUid(), Binder.getCallingPid())
        if (request.packageName !in PackageManagerApis.getPackagesForUidNoThrow(id.uid)) {
            throw denied("attachApplication", id.uid, id.pid, Denial.NotOwner)
        }
        val allowed = host.storedGrant(id.uid) == Grant.Allowed
        val client = clients.attach(id, request.packageName, request.api, application, allowed) ?: return
        Log.event(ServerEvent.of(ServerWhat.CLIENT_ATTACHED).withApp(request.packageName).withUid(id.uid))

        val isManager = request.packageName == host.managerPackageName
        host.onAttached(client)
        // Libraries from 12.2.0 wrap binders the API 13 way but attach the old way; a server that answers them as API
        // 13 then misreads their transactRemote, so they are told this is API 12.
        val version = if (request.api == ClientApi.Legacy) LEGACY_REPLY_VERSION else Protocol.SERVER_VERSION
        val permission = if (client.allowed) ClientPermission.Granted else ClientPermission.Undecided
        val reply =
            BindReply(
                ServerInfo(uid, version, Protocol.SERVER_PATCH_VERSION, seLinuxContext),
                permission.takeUnless { isManager },
            )
        try {
            application.bindApplication(reply.toBundle())
        } catch (e: android.os.RemoteException) {
            Log.event(
                ServerEvent.of(ServerWhat.CLIENT_BIND_FAILED).withApp(request.packageName).withUid(id.uid).withError(e)
            )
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
        val allowed = decision.grant == Grant.Allowed
        Log.event(ServerEvent.of(decided(decision)).withUid(requestUid))

        // A one-time decision is the asking process's alone; a permanent one is every process of the app.
        val attached = clients.ofUid(requestUid)
        attached.forEach { client ->
            if (client.id.pid == requestPid) {
                clients.setAllowed(client.id, allowed)
                client.dispatchPermissionResult(requestCode, decision.grant)
            } else if (decision.duration == GrantDuration.Permanent) {
                clients.setAllowed(client.id, allowed)
            }
        }
        if (decision.duration == GrantDuration.Permanent) {
            host.onPermanentDecision(requestUid, attached.map { it.packageName }, decision.grant)
        }
    }

    // Asked by anyone but the manager, these answer nothing rather than throw, as upstream's server does.
    override fun getFlagsForUid(uid: Int, mask: Int): Int = if (callerIsManager()) host.getFlagsForUid(uid, mask) else 0

    override fun updateFlagsForUid(uid: Int, mask: Int, value: Int) {
        if (callerIsManager()) host.updateFlagsForUid(uid, mask, value)
    }

    private fun callerIsManager(): Boolean =
        host.isManager(Binder.getCallingUid()).also {
            if (!it) Log.event(ServerEvent.of(ServerWhat.CALL_DENIED_NOT_MANAGER).withUid(Binder.getCallingUid()))
        }

    private fun decided(decision: PermissionDecision): ServerWhat =
        when (decision.grant) {
            Grant.Allowed ->
                if (decision.duration == GrantDuration.Permanent) ServerWhat.PERMISSION_ALLOWED
                else ServerWhat.PERMISSION_ALLOWED_ONCE
            Grant.Denied ->
                if (decision.duration == GrantDuration.Permanent) ServerWhat.PERMISSION_DENIED
                else ServerWhat.PERMISSION_DENIED_ONCE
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
                    attach(application, AttachRequest(packageName, ClientApi.Legacy))
                }
                reply?.writeNoException()
                true
            }
            else ->
                kish.onTransact(code, data, reply, flags) ||
                    host.onTransact(code, data, reply, flags) ||
                    super.onTransact(code, data, reply, flags)
        }

    /** Forwards a client's transaction to another binder, as the server. */
    private fun transactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        enforceCallingPermission("transactRemote")
        val target = requireNotNull(data.readStrongBinder()) { "no target binder" }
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
