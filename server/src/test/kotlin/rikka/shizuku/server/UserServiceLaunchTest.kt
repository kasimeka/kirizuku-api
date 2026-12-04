package rikka.shizuku.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UserServiceLaunchTest {
    private val launch =
        UserServiceLaunch(
            token = "t",
            packageName = "com.example",
            className = "com.example.Service",
            uid = 1_010_123,
            processName = "com.example:it's",
            debug = UserServiceDebug.Debuggable,
        )

    @Test
    fun argumentsAreQuotedEvenAgainstAQuote() {
        assertEquals(
            "'--token=t' '--package=com.example' '--class=com.example.Service' '--uid=1010123' " +
                "'--debug-name=com.example:it'\\''s'",
            launch.shellArguments(),
        )
    }

    @Test
    fun aLaunchReadsBackFromItsArguments() {
        val args = arrayOf("--token=t", "--package=com.example", "--class=com.example.Service", "--uid=1010123")
        assertEquals(
            launch.copy(processName = "com.example:user_service", debug = UserServiceDebug.Off),
            UserServiceLaunch.parse(args),
        )
        assertEquals(launch, UserServiceLaunch.parse(args + "--debug-name=com.example:it's"))
    }

    @Test
    fun aLaunchWithoutItsTokenIsNone() {
        assertNull(UserServiceLaunch.parse(arrayOf("--package=a", "--class=b", "--uid=1")))
    }

    @Test
    fun uidsSplitIntoUserAndApp() {
        assertEquals(10, Uids.userId(1_010_123))
        assertEquals(10_123, Uids.appId(1_010_123))
    }
}
