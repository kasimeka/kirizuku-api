package rikka.shizuku

import android.os.IBinder
import android.os.ServiceManager

public object SystemServices {
    /** The system service registered as [name] ("package" for IPackageManager), or null when there is none. */
    @JvmStatic public fun get(name: String): IBinder? = ServiceManager.getService(name)
}
