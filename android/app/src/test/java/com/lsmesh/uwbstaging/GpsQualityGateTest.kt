package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test

class GpsQualityGateTest {
    @Test fun rejectedFixesDoNotReplacePriorAndReacquisitionRecordsIt() {
        val gate = GpsQualityGate()
        val first = GpsQualityGate.Fix(1_000_000_000L, 0.0, 179.99998, 4.0)
        assertEquals(GpsQualityGate.Status.ACCEPTED, gate.offer(first, first.elapsedNs) {})
        val second = first.copy(elapsedNs = 2_000_000_000L, longitude = -179.99998)
        assertEquals(GpsQualityGate.Status.STALE, gate.offer(second, 5_000_000_000L) {})
        assertEquals(GpsQualityGate.Status.INACCURATE, gate.offer(second.copy(accuracyM = 30.0), second.elapsedNs) {})
        assertEquals(GpsQualityGate.Status.OUT_OF_ORDER, gate.offer(first, second.elapsedNs) {})
        assertEquals(GpsQualityGate.Status.INCONSISTENT,
            gate.offer(second.copy(latitude = 30.0), second.elapsedNs) {})
        val reacquisition = second.copy(elapsedNs = 7_000_000_000L)
        assertEquals(GpsQualityGate.Status.ACCEPTED, gate.offer(reacquisition, reacquisition.elapsedNs) {
            assertTrue(it.reacquired)
            assertEquals(first, it.previous)
            assertEquals(4.45, requireNotNull(it.residualM), 0.1)
        })
    }
}
