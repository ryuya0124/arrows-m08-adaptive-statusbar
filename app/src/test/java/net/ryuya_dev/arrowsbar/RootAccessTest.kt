package net.ryuya_dev.arrowsbar

import org.junit.Assert.*
import org.junit.Test

class RootAccessTest {
    @Test fun deniedCommandsOnlySelectLocalizedMessages() {
        for (raw in listOf("", "Cannot run program \"su\"", "exit=1", "Permission denied", "PROBE_STARTED\nUNKNOWN root")) {
            val result = RootResult.parse(1, raw)
            assertEquals(R.string.root_denied, result.access.message)
            assertTrue(result.report.isEmpty())
        }
        assertEquals(R.string.root_timeout, RootAccess.TIMEOUT.message)
        assertEquals(R.string.root_unknown, RootResult.parse(0, "unexpected").access.message)
    }

    @Test fun verifiedUidAndProbeVerdictAreIndependent() {
        assertEquals(R.string.root_granted, RootResult.parse(0, "PROBE_STARTED\n").access.message)
        val failed = RootResult.parse(1, "PROBE_STARTED\nUNKNOWN descriptors")
        assertEquals(R.string.root_granted, failed.access.message)
        assertEquals("UNKNOWN descriptors", failed.report)
        val checked = RootResult.parse(0, "PROBE_STARTED\nHEALTHY details")
        assertEquals(R.string.root_granted, checked.access.message)
        assertEquals("HEALTHY details", checked.report)
        assertEquals(R.string.root_unknown, RootResult.parse(0, "uid=0(root)").access.message)
    }
}
