package rikka.shizuku.protocol

import android.os.BadParcelableException
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Bundles as they arrive over binder: unparcelled with no class loader, which falls back to the boot one. */
class BundleParcelTest {
    private val binder = Binder()

    @Test
    fun handoverSurvivesBinder() {
        val handover =
            UserServiceHandover.parse(received(UserServiceHandover(binder, UserServiceAttach(TOKEN)).toBundle()))
        assertSame(binder, handover?.binder)
        assertEquals(TOKEN, handover?.attach?.token)
    }

    @Test
    fun deliveredBinderSurvivesBinder() {
        assertSame(binder, received(deliveryBundle(binder)).deliveredBinder())
    }

    /** Why the binder is read first: Android 13 to 16 fix every entry's class loader at the first read. */
    @Test
    fun readingAnythingFirstLosesTheBinder() {
        assumeTrue(Build.VERSION.SDK_INT in Build.VERSION_CODES.TIRAMISU..Build.VERSION_CODES.BAKLAVA)
        val bundle = received(UserServiceHandover(binder, UserServiceAttach(TOKEN)).toBundle())
        UserServiceAttach.parse(bundle)
        assertThrows(BadParcelableException::class.java) { bundle.deliveredBinder() }
    }

    private fun received(bundle: Bundle): Bundle {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(bundle)
            parcel.setDataPosition(0)
            return checkNotNull(parcel.readBundle())
        } finally {
            parcel.recycle()
        }
    }

    private companion object {
        const val TOKEN = "token"
    }
}
