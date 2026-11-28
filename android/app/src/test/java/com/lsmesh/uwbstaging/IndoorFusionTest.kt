package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test

class IndoorFusionTest {
    private fun sample(sequence: Int, acquisitionMs: Long, callbackMs: Long) =
        FusionInputReplay.Sample(FusionInputReplay.Stream.GYROSCOPE, sequence,
            acquisitionMs * 1_000_000, callbackMs * 1_000_000, 1.0, 2.0, 3.0, "sensor", "rad/s")

    @Test fun replayRejectsDuplicateStaleAndOutOfOrderInputs() {
        val replay = FusionInputReplay()
        assertEquals(FusionInputReplay.Decision.ACCEPTED, replay.offer(sample(1, 100, 110)))
        assertEquals(FusionInputReplay.Decision.DUPLICATE, replay.offer(sample(1, 110, 120)))
        assertEquals(FusionInputReplay.Decision.OUT_OF_ORDER, replay.offer(sample(2, 90, 120)))
        assertEquals(FusionInputReplay.Decision.STALE, replay.offer(sample(3, 150, 401)))
        val range = FusionInputReplay.RangeConstraint(1, 0.83, 350_000_000L)
        val input = replay.onRange(range).inputs.getValue(FusionInputReplay.Stream.GYROSCOPE)
        assertEquals(250_000_000L, input.ageNs)
        assertEquals(FusionInputReplay.Decision.ACCEPTED, input.decision)
        assertEquals(FusionInputReplay.Decision.STALE, replay.onRange(range.copy(callbackNs = 350_000_001L))
            .inputs.getValue(FusionInputReplay.Stream.GYROSCOPE).decision)
    }

    @Test fun oneRangeDoesNotProduceAnAbsolutePosition() {
        val replay = FusionInputReplay()
        replay.offer(sample(1, 100, 120))
        val frame = replay.onRange(FusionInputReplay.RangeConstraint(1, 0.83, 110_000_000L))
        assertEquals(FusionInputReplay.Decision.MISSING, frame.inputs.getValue(FusionInputReplay.Stream.GYROSCOPE).decision)
        val result = IndoorFusionEngine().process(frame)
        assertEquals(IndoorPositionEnvelope.Quality.INSUFFICIENT_SPATIAL_REFERENCE, result.quality)
        assertEquals(110_000_000L, result.estimateElapsedNs)
        assertNull(result.positionMeters)
        assertNull(result.coordinateFrameId)
    }
}
