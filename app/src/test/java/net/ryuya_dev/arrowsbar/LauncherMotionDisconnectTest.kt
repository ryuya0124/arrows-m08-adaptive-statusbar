package net.ryuya_dev.arrowsbar

import android.os.DeadObjectException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherMotionDisconnectTest {
    @Test fun deadBinderAndRefusedTransactionAreDisconnects() {
        assertTrue(isEndpointDisconnect(DeadObjectException()))
        checkEndpointTransaction(true)
        val refused = assertThrows(IllegalStateException::class.java) { checkEndpointTransaction(false) }
        assertTrue(isEndpointDisconnect(refused))
    }

    @Test fun unrelatedFailuresAreNotDisconnects() {
        assertFalse(isEndpointDisconnect(IllegalStateException("Motion endpoint disconnected")))
        assertFalse(isEndpointDisconnect(SecurityException()))
    }
}
