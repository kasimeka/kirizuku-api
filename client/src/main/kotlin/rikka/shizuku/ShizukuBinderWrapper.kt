package rikka.shizuku

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.io.FileDescriptor
import rikka.shizuku.protocol.Protocol
import rikka.shizuku.protocol.Transactions

/**
 * A system service's binder whose transactions the server makes on the app's behalf, with the server's identity:
 * `IPackageManager.Stub.asInterface(ShizukuBinderWrapper(SystemServices.get("package")))`.
 */
public class ShizukuBinderWrapper(private val original: IBinder) : IBinder {
    override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val forwarded = Parcel.obtain()
        try {
            forwarded.writeInterfaceToken(Protocol.DESCRIPTOR)
            forwarded.writeStrongBinder(original)
            forwarded.writeInt(code)
            forwarded.writeInt(flags)
            forwarded.appendFrom(data, 0, data.dataSize())
            Shizuku.call { it.asBinder().transact(Transactions.TRANSACT_REMOTE, forwarded, reply, 0) }
        } finally {
            forwarded.recycle()
        }
        return true
    }

    override fun getInterfaceDescriptor(): String? = original.interfaceDescriptor

    override fun pingBinder(): Boolean = original.pingBinder()

    override fun isBinderAlive(): Boolean = original.isBinderAlive

    // Never local, so that asInterface wraps this binder in a proxy whose calls go through transact above.
    override fun queryLocalInterface(descriptor: String): IInterface? = null

    override fun dump(fd: FileDescriptor, args: Array<out String>?): Unit = original.dump(fd, args)

    override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?): Unit = original.dumpAsync(fd, args)

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Unit =
        original.linkToDeath(recipient, flags)

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
        original.unlinkToDeath(recipient, flags)
}
