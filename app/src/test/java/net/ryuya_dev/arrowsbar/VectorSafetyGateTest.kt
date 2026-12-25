package net.ryuya_dev.arrowsbar

import net.ryuya_dev.arrowsbar.VectorSafetyState.*
import org.junit.Assert.*
import org.junit.Test

class VectorSafetyGateTest {
    private val gate = VectorSafetyGate
    private val initial = ServerGeneration(4, 1, 7100)
    private val daemon = VectorDaemon("d53997e5-b24c-4c26-b9ec-33692c81d751", 808, 912)
    private val healthy = VectorInspection(HEALTHY, daemon, initial)
    private val contaminated = healthy.copy(state = CONTAMINATED)

    private fun reload(
        current: ServerGeneration? = initial,
        result: VectorInspection? = null,
        running: VectorDaemon? = daemon,
        tripped: Boolean = false,
    ) = gate.allowsHotReload(initial, current, result, running, tripped)

    @Test fun nonRootCanScheduleAResetWithoutRestartingEitherHost() {
        assertTrue(gate.allowsGuardReset(NO_ROOT))
        assertFalse(gate.allowsHostRestart(NO_ROOT))
        assertTrue(gate.allowsGuardReset(HEALTHY))
        for (state in listOf(CONTAMINATED, UNKNOWN, RESTARTED)) {
            assertFalse(gate.allowsGuardReset(state))
        }
        val host = CrashLoopState().apply { stop("crash_loop", 1000) }
        host.observe(2000, 2, " ", mutableListOf())
        assertTrue(host.blocked)
        host.observe(3000, 2, "scheduled", mutableListOf())
        assertFalse(host.blocked)
        host.stop("crash_loop", 4000)
        host.observe(5000, 3, "scheduled", mutableListOf())
        assertTrue(host.blocked)
    }

    @Test fun firstBootAllowsNormalReloadButNotRootRestartWithoutEvidence() {
        assertEquals(UNKNOWN, gate.state(initial, initial, null, null))
        assertTrue(reload())
        assertFalse(reload(current = null))
        assertFalse(reload(tripped = true))
        assertTrue(reload(result = healthy))
        assertFalse(reload(result = healthy, tripped = true))
        assertFalse(reload(result = contaminated))
        for (state in VectorSafetyState.entries) {
            assertEquals(state == HEALTHY, gate.allowsHostRestart(state))
        }
    }

    @Test fun m08FirstBootSupportsRootlessReloadAndRecheck() {
        val m08 = ServerGeneration(4, 2, 131_659)
        for (current in listOf(initial, m08, m08.copy(startElapsed = 299_999))) {
            val baseline = gate.baseline(null, current)
            assertEquals(current, baseline)
            assertEquals(current, ServerGeneration.decode(baseline.encode()))
            assertEquals(NO_ROOT, gate.state(null, current, null, null, rootUnavailable = true))
            assertTrue(gate.allowsHotReload(baseline, current, null, null, false))
            val checked = healthy.copy(generation = current)
            assertTrue(gate.allowsHotReload(baseline, current, checked, null, false))
            assertFalse(gate.allowsHotReload(baseline, current, checked, null, true))
            assertEquals(HEALTHY, gate.state(baseline, current, checked, daemon))
        }
    }

    @Test fun firstObservationRejectsThirdStartOrFiveMinutesEvenWithHealthyProbe() {
        for (current in listOf(initial.copy(startCount = 3), initial.copy(startElapsed = 300_000))) {
            val verified = healthy.copy(generation = current)
            assertEquals(RESTARTED, gate.state(null, current, verified, daemon))
            assertEquals(RESTARTED, gate.state(current, current, null, null, rootUnavailable = true))
            assertFalse(gate.allowsHotReload(current, current, verified, null, false))
            assertFalse(gate.allowsHotReload(current, current, null, null, false))
        }
    }

    @Test fun changedServerCannotBeClearedByHealthyProbeOrReopeningTheApp() {
        for (current in listOf(initial.copy(startCount = 2), initial.copy(startElapsed = 8200),
            initial.copy(startElapsed = 5000))) {
            val baseline = gate.baseline(ServerGeneration.decode(initial.encode()), current)
            assertEquals(initial, baseline)
            assertFalse(gate.sameServer(initial, current))
            assertEquals(RESTARTED, gate.state(baseline, current, null, null, rootUnavailable = true))
            assertFalse(reload(current, healthy))
            assertFalse(reload(current))
            val verified = healthy.copy(generation = current)
            assertFalse(reload(current, verified))
            assertFalse(reload(current, verified, null))
            assertEquals(RESTARTED, gate.state(baseline, current, verified, daemon))
        }
        val next = initial.copy(bootSession = 5, startCount = 2)
        assertEquals(next, gate.baseline(initial, next))
        assertTrue(gate.sameServer(initial, initial.copy(bootSession = 5)))
    }

    @Test fun deniedRootIsDistinctFromPendingOrBrokenProbe() {
        assertTrue(gate.isReadableReport(null, 4))
        assertTrue(gate.isReadableReport("4 NO_ROOT", 4))
        assertTrue(gate.isReadableReport("3 UNKNOWN", 4))
        assertTrue(gate.isReadableReport(healthy.encode(), 4))
        for (value in listOf("4 UNKNOWN", "4 HEALTHY", "4 NO_ROOT extra", "-1 NO_ROOT", "garbage")) {
            assertFalse(gate.isReadableReport(value, 4))
        }
    }

    @Test fun contaminatedSurvivesRecoveryFailedReadsAndSoftRestart() {
        val restarted = initial.copy(startCount = 2, startElapsed = 9800)
        val policy = HealthPolicy()
        policy.observe(HealthSample(exhausted = true), 0)
        assertTrue(policy.stopped)
        val normal = HealthSample(1024 * 1024L, descriptors = 100, descriptorLimit = 1000, heapRatio = .4)
        policy.observe(normal, 100)
        policy.observe(normal, 100_000)
        assertFalse(policy.stopped)
        var stored = VectorInspection.decode(contaminated.encode())
        for (result in listOf(null, healthy, healthy.copy(generation = restarted), null)) {
            stored = gate.record(stored, result)
            assertEquals(CONTAMINATED, stored?.state)
            assertEquals(daemon, stored?.daemon)
            assertEquals(CONTAMINATED, gate.state(initial, restarted, stored, daemon))
            assertFalse(reload(restarted, stored, tripped = policy.stopped))
        }
    }

    @Test fun onlyADifferentKernelClearsContamination() {
        for (other in listOf(daemon.copy(pid = 910), daemon.copy(startTime = 999))) {
            assertEquals(UNKNOWN, gate.state(initial, initial, healthy, other))
            assertFalse(reload(result = healthy, running = other))
            val fresh = healthy.copy(daemon = other, generation = initial.copy(bootSession = 5))
            val stored = gate.record(contaminated, fresh)
            assertEquals(CONTAMINATED, stored?.state)
            assertFalse(reload(result = stored, running = other))
            assertFalse(reload(result = stored, running = null))
            assertEquals(CONTAMINATED, gate.state(null, null, stored, null, rootUnavailable = true))
        }
        val newBoot = daemon.copy(bootId = "366c9b64-2c3e-4783-98f5-31b7ecc74b90")
        val fresh = healthy.copy(daemon = newBoot)
        assertEquals(contaminated, gate.record(contaminated, null, daemon.bootId))
        assertNull(gate.record(contaminated, null, newBoot.bootId))
        assertEquals(fresh, gate.record(contaminated, fresh))
        assertTrue(reload(result = fresh, running = newBoot))
        assertFalse(reload(result = healthy, running = newBoot))
        assertTrue(reload(result = healthy, running = null))
        assertFalse(reload(initial.copy(bootSession = 5), healthy))
        assertNull(gate.record(healthy, null))
    }

    @Test fun malformedOrPartialProbeNeverConfirmsHealth() {
        val value = healthy.encode()
        assertEquals(healthy, VectorInspection.decode(value))
        for (invalid in listOf(null, "", "UNKNOWN root", value.dropLast(5), "$value extra",
            value.replace("808", "-1"), value.replace("HEALTHY", "RESTARTED"), value.replace(daemon.bootId, "x"))) {
            assertNull(VectorInspection.decode(invalid))
        }
    }
}
