package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test

class RelayPoseTest {
    @Test fun gpsLocalFrameIsRelayableAndExpiresWithoutAReference() {
        val replay = FusionInputReplay()
        val engine = IndoorFusionEngine()
        val t = 5_000_000_000L
        val fix = FusionInputReplay.Sample(FusionInputReplay.Stream.LOCATION, 1, t, t,
            42.1, -71.2, null, "gps", "deg/deg/m", 3.0)
        replay.offer(fix)
        val first = engine.process(replay.onRange(FusionInputReplay.RangeConstraint(1, 2.0, t)))
        val pose = requireNotNull(RelayPose.fromEstimate(first))
        assertEquals(IndoorPositionEnvelope.Quality.GPS_REFERENCED, first.quality)
        assertEquals(pose, RelayPose.decode(pose.encode()))
        assertEquals(6.0, requireNotNull(pose.accuracyBudgetM), 0.001)
        assertFalse(pose.toDashboardJson().contains("-71.2"))
        val held = pose.copy(sourceElapsedNs = t + 7_000_000_000L, inputAgeNs = 7_000_000_000L)
        assertNull(RelayPose.decode(held.encode()))
        assertEquals(held, RelayPose.decode(held.encode(), allowHeld = true))
        assertTrue(held.toDashboardJson(peerReference = true).contains("PEER_GPS_REFERENCE"))
        val later = engine.process(replay.onRange(FusionInputReplay.RangeConstraint(2, 2.0, t + 3_000_000_000L)))
        val missing = requireNotNull(RelayPose.fromEstimate(later))
        assertEquals(missing, RelayPose.decode(missing.encode()))
        assertNull(missing.eastM)
        assertNull(missing.frame)
    }
}
