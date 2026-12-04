package moe.shizuku.api

import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable

/**
 * A binder inside a Bundle. Its class name is part of the protocol: the server writes it into the Bundle it hands to
 * apps built against upstream Shizuku-API, whose own copy of this class reads it back.
 */
public class BinderContainer(@JvmField public val binder: IBinder?) : Parcelable {
    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int): Unit = dest.writeStrongBinder(binder)

    public companion object {
        @JvmField
        public val CREATOR: Parcelable.Creator<BinderContainer> =
            object : Parcelable.Creator<BinderContainer> {
                override fun createFromParcel(source: Parcel): BinderContainer =
                    BinderContainer(source.readStrongBinder())

                override fun newArray(size: Int): Array<BinderContainer?> = arrayOfNulls(size)
            }
    }
}
