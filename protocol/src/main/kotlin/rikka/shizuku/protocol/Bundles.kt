package rikka.shizuku.protocol

import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import moe.shizuku.api.BinderContainer

/**
 * The binder a [BinderContainer] under [BinderDelivery.EXTRA_BINDER] carries, if any. Call it before any other read of
 * a received Bundle: the first read unparcels every entry with the class loader set at that moment.
 */
public fun Bundle.deliveredBinder(): IBinder? {
    classLoader = BinderContainer::class.java.classLoader
    return parcelable(BinderDelivery.EXTRA_BINDER, BinderContainer::class.java)?.binder
}

/** A Bundle carrying [binder] under [BinderDelivery.EXTRA_BINDER], as servers and providers send it. */
public fun deliveryBundle(binder: IBinder): Bundle =
    Bundle().apply { putParcelable(BinderDelivery.EXTRA_BINDER, BinderContainer(binder)) }

internal fun Bundle.componentName(key: String): ComponentName? = parcelable(key, ComponentName::class.java)

private fun <T> Bundle.parcelable(key: String, type: Class<T>): T? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelable(key, type)
    } else {
        // The typed overload is API 33; below it the untyped one is all there is, so its result is type-checked here.
        @Suppress("DEPRECATION") getParcelable<android.os.Parcelable>(key)?.takeIf(type::isInstance)?.let(type::cast)
    }
