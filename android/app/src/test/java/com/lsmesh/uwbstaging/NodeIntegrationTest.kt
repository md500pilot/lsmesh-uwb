package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.hypot

class NodeIntegrationTest {
    // Produced by telemetry::seal and telemetry::aged from V2 v7.30.51 SF6 telemetry_wire.h.
    private val fresh = fixture("4701fe2a0f674523f1faff1100480006ff9c0140420f00807be1ff31d4000001fe2a0f")
    private val aged = fixture("4701fe2a19674523f1faff1100d01306ff9c0140420f00807be1ff31d4000001fe2a9e")

    @Test fun firmwareSnapshotArrivesInGattFragments() {
        val receiver = NodeTelemetryReceiver()
        val now = 2_000_000_000L
        assertNull(receiver.acceptNotification(fragment(fresh, 0, 16), now))
        assertNull(receiver.acceptNotification(fragment(fresh, 16, 16), now + 1))
        val value = requireNotNull(receiver.acceptNotification(fragment(fresh, 32, 3), now + 2))
        assertEquals(42, value.nodeId)
        assertEquals(0xF1234567L, value.localFrame?.bootId)
        assertEquals(65530, value.frameCounter)
        assertEquals(17, value.sequence)
        assertEquals(42, value.confidenceCode)
        assertEquals(-250, value.offset?.eastCentimeters)
        assertEquals(412, value.offset?.northCentimeters)
        assertEquals(54321, value.altitudeCentimeters)
        assertEquals(-2, value.floor)
        assertEquals(now + 2, value.receivedElapsedNs)
        assertEquals(82L, value.minimumAgeMs(now + 10_000_002))
        assertNotNull(value.freshOffset(now + 10_000_002, 82))
        assertNull(value.freshOffset(now + 10_000_002, 81))
    }

    @Test fun badFragmentsCrcAndHeldValuesDoNotBecomeFixes() {
        val receiver = NodeTelemetryReceiver()
        assertNull(receiver.acceptNotification(fragment(fresh, 0, 16), 1))
        assertNull(receiver.acceptNotification(fragment(fresh, 32, 3), 2))
        assertNull(receiver.acceptNotification(fragment(fresh, 16, 16), 3))
        assertNull(receiver.acceptNotification(fragment(fresh, 0, 16), 4))
        receiver.reset()
        assertNull(receiver.acceptNotification(fragment(fresh, 16, 16), 5))
        val malformed = fresh.copyOf().also { it[17] = 0 }
        assertNull(NodeTelemetryReceiver.decodeSnapshot(malformed, 6))
        val held = requireNotNull(NodeTelemetryReceiver.decodeSnapshot(aged, 6))
        assertTrue(held.held)
        assertEquals(5072, held.reportedAgeMs)
        assertNull(held.freshOffset(6, 8000))
    }

    @Test fun weightedLocalFixRequiresFreshIndependentGeometry() {
        val now = 2_000_000_000L
        val anchors = listOf(0.0 to 0.0, 5.0 to 0.0, 0.0 to 5.0, 5.0 to 5.0).mapIndexed { index, (x, y) ->
            SurveyedRangeSolver.Observation("A$index", "bench-floor-1", x, y, hypot(x - 2, y - 3),
                0.1, 0.9, now - index * 10_000_000L)
        }
        val range = FusionInputReplay.RangeConstraint(1, anchors.first().distanceMeters, now)
        val frame = FusionInputReplay().onRange(range)
        val result = IndoorFusionEngine().process(frame, anchors)
        assertEquals(IndoorPositionEnvelope.Quality.ESTIMATED, result.quality)
        assertEquals("bench-floor-1", result.coordinateFrameId)
        assertEquals(2.0, result.positionMeters!!.x, 0.0001)
        assertEquals(3.0, result.positionMeters.y, 0.0001)
        assertTrue(result.uncertainty!!.horizontalMeters > 0)
        assertEquals(30_000_000L, result.oldestInputAgeNs)
        assertNull(SurveyedRangeSolver.solve(anchors.take(2), now))
        assertNull(SurveyedRangeSolver.solve(anchors.map { it.copy(northMeters = 0.0) }, now))
        assertNull(SurveyedRangeSolver.solve(anchors, now + 300_000_000))
        assertNull(SurveyedRangeSolver.solve(anchors.mapIndexed { i, anchor ->
            if (i == 0) anchor.copy(frameId = "different-floor") else anchor
        }, now))
        assertNull(SurveyedRangeSolver.solve(anchors.mapIndexed { i, anchor ->
            if (i == 0) anchor.copy(distanceMeters = 15.0) else anchor
        }, now))
        val lowConfidenceOutlier = anchors.last().copy(anchorId = "optional", distanceMeters = 5.0,
            confidence = 0.05, sigmaMeters = 3.0)
        val weighted = requireNotNull(SurveyedRangeSolver.solve(anchors + lowConfidenceOutlier, now))
        assertEquals(2.0, weighted.eastMeters, 0.01)
        assertEquals(3.0, weighted.northMeters, 0.01)
    }

    @Test fun surveyCsvReplayProducesEstimateAndSuppressesSingleRange() {
        val csv = listOf(SurveyedRangeReplay.HEADER,
            "1,A,bench-floor-1,0,0,3.605551275464,0.1,0.9,1000000000",
            "1,B,bench-floor-1,5,0,4.242640687119,0.1,0.9,1010000000",
            "1,C,bench-floor-1,0,5,2.828427124746,0.1,0.9,1020000000",
            "2,A,bench-floor-1,0,0,3.605551275464,0.1,0.9,2000000000").joinToString("\n")
        val results = SurveyedRangeReplay.replay(csv.reader().buffered())
        assertEquals(2, results.size)
        assertEquals(2.0, results[0].positionMeters!!.x, 0.0001)
        assertEquals(3.0, results[0].positionMeters!!.y, 0.0001)
        assertEquals(20_000_000L, results[0].oldestInputAgeNs)
        assertTrue(results[0].toCsvRow().endsWith(",ESTIMATED"))
        assertNull(results[1].positionMeters)
        assertTrue(results[1].toCsvRow().endsWith(",INSUFFICIENT_SPATIAL_REFERENCE"))
    }

    private fun fixture(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun fragment(data: ByteArray, offset: Int, length: Int) =
        byteArrayOf(0xA7.toByte(), 5, offset.toByte(), 35) + data.copyOfRange(offset, offset + length)
}
