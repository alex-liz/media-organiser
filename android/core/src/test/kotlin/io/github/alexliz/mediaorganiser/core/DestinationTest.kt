package io.github.alexliz.mediaorganiser.core

import org.junit.Assert.assertEquals
import org.junit.Test

class DestinationTest {
    private fun check(expected: DestinationCheck, id: String, authority: String? = EXTERNAL_STORAGE_AUTHORITY) =
        assertEquals(id, expected, checkDestination(authority, id, setOf("EB7C-1E0C")))

    @Test
    fun `AC-13 destinations`() {
        check(DestinationCheck.IS_PHONE, "primary:Documents")
        check(DestinationCheck.IS_PHONE, "primary:")
        check(DestinationCheck.IS_PHONE, "home:Backup")
        check(DestinationCheck.OK, "1A2B-3C4D:")
        check(DestinationCheck.OK, "1A2B-3C4D:Backups/Phone")
        check(DestinationCheck.ASK_USER, "EB7C-1E0C:Documents")
        check(DestinationCheck.ASK_USER, "eb7c-1e0c:Documents")
        check(DestinationCheck.OK, "EB7C-1E0C:")
        check(DestinationCheck.UNSUPPORTED, "1A2B-3C4D:", "com.google.android.apps.docs.storage")
        check(DestinationCheck.UNSUPPORTED, "1A2B-3C4D:", null)
        check(DestinationCheck.UNSUPPORTED, "")
        check(DestinationCheck.UNSUPPORTED, "msd")
    }
}
