package rikka.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UidTest {
    private val own = checkNotNull(Uid.of(10_123))

    @Test
    fun rootTheShellAndTheAppItselfMayExchangeTheBinder() {
        listOf(
                0 to true,
                2000 to true,
                10_123 to true,
                1000 to false,
                1_010_123 to false,
                10_124 to false,
                99_000 to false,
                2001 to false,
            )
            .forEach { (caller, allowed) ->
                assertEquals("uid $caller", allowed, mayExchangeBinder(checkNotNull(Uid.of(caller)), own))
            }
    }

    @Test
    fun aNegativeUidIsNoUid() {
        assertNull(Uid.of(-1))
    }
}
