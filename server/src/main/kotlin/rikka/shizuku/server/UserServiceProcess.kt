package rikka.shizuku.server

import android.app.ActivityThread
import android.content.Context
import android.content.ContextHidden
import android.content.pm.PackageManager
import android.ddm.DdmHandleAppName
import android.os.IBinder
import android.os.UserHandle
import android.os.UserHandleHidden
import dev.rikka.tools.refine.Refine

/** The entry of a user service's own process: loads the app's class and makes its service. */
public object UserServiceProcess {
    private val LOGGER = Logger("UserServiceProcess")

    /** [service] is the app's, to be handed to the server with the token of [launch]. */
    public data class Started(val launch: UserServiceLaunch, val service: IBinder)

    /** The service [launch] names, or null when the app's class cannot be loaded or made. */
    @JvmStatic
    public fun start(launch: UserServiceLaunch): Started? {
        LOGGER.i("starting %s/%s", launch.packageName, launch.className)
        return try {
            val systemContext = ActivityThread.systemMain().systemContext
            DdmHandleAppName.setAppName(launch.processName, 0)
            val user = Refine.unsafeCast<UserHandle>(UserHandleHidden.of(Uids.userId(launch.uid)))
            val flags = Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
            val context =
                Refine.unsafeCast<ContextHidden>(systemContext)
                    .createPackageContextAsUser(launch.packageName, flags, user)
            Started(launch, instantiate(context.classLoader.loadClass(launch.className), context))
        } catch (e: ReflectiveOperationException) {
            LOGGER.e(e, "unable to start %s/%s", launch.packageName, launch.className)
            null
        } catch (e: PackageManager.NameNotFoundException) {
            LOGGER.e(e, "%s is not installed for user %d", launch.packageName, Uids.userId(launch.uid))
            null
        } catch (e: LinkageError) {
            LOGGER.e(e, "unable to load %s/%s", launch.packageName, launch.className)
            null
        } catch (e: ClassCastException) {
            LOGGER.e(e, "%s/%s is not a binder", launch.packageName, launch.className)
            null
        }
    }

    /** The service, made with its constructor that takes a [Context] if it has one, else with its no-argument one. */
    private fun instantiate(serviceClass: Class<*>, context: Context): IBinder {
        val withContext =
            serviceClass.constructors.find { it.parameterTypes.contentEquals(arrayOf(Context::class.java)) }
        val service = withContext?.newInstance(context) ?: serviceClass.getConstructor().newInstance()
        return service as IBinder
    }
}
