package com.lsmesh.uwbstaging

import java.util.UUID
import kotlin.math.cos

/** Pure Kotlin input alignment. Feed records in callback order, on one phone's monotonic clock. */
internal class FusionInputReplay(private val maxAgeNs: Long = 250_000_000L) {
    init { require(maxAgeNs >= 0) }

    enum class Stream { ACCELEROMETER, GYROSCOPE, MAGNETOMETER, PRESSURE, LOCATION }
    enum class Decision { ACCEPTED, STALE, DUPLICATE, OUT_OF_ORDER, MISSING }

    data class Sample(
        val stream: Stream,
        val sequence: Int,
        val acquisitionNs: Long,
        val callbackNs: Long,
        val x: Double,
        val y: Double?,
        val z: Double?,
        val provider: String,
        val units: String,
        val horizontalAccuracyM: Double? = null
    )

    data class RangeConstraint(val sequence: Int, val distanceMeters: Double, val callbackNs: Long)
    data class AlignedInput(val decision: Decision, val ageNs: Long?, val sample: Sample?)
    data class InputFrame(val range: RangeConstraint, val inputs: Map<Stream, AlignedInput>)

    private val latest = mutableMapOf<Stream, Sample>()

    fun clear() = latest.clear()

    fun offer(sample: Sample): Decision {
        val previous = latest[sample.stream]
        val decision = when {
            previous != null && sample.sequence == previous.sequence -> Decision.DUPLICATE
            sample.callbackNs < sample.acquisitionNs ||
                (previous != null && (sample.sequence < previous.sequence ||
                    sample.acquisitionNs < previous.acquisitionNs ||
                    sample.callbackNs < previous.callbackNs)) -> Decision.OUT_OF_ORDER
            sample.callbackNs - sample.acquisitionNs > maxAge(sample.stream) -> Decision.STALE
            else -> Decision.ACCEPTED
        }
        if (decision == Decision.ACCEPTED) latest[sample.stream] = sample
        return decision
    }

    fun onRange(range: RangeConstraint): InputFrame = InputFrame(range, Stream.entries.associateWith { stream ->
        val sample = latest[stream]
        if (sample == null || sample.callbackNs > range.callbackNs) {
            AlignedInput(Decision.MISSING, null, null)
        } else {
            val age = range.callbackNs - sample.acquisitionNs
            if (age > maxAge(stream)) AlignedInput(Decision.STALE, age, null)
            else AlignedInput(Decision.ACCEPTED, age, sample)
        }
    })

    private fun maxAge(stream: Stream): Long =
        if (stream == Stream.LOCATION) GpsQualityGate.MAX_AGE_NS else maxAgeNs
}

/** Application output model. A node adapter will map this to the confirmed BLE protocol. */
internal data class IndoorPositionEnvelope(
    val sequence: Long,
    val estimateElapsedNs: Long,
    val coordinateFrameId: String?,
    val positionMeters: PositionMeters?,
    val uncertainty: PositionUncertainty?,
    val quality: Quality,
    val timing: NodeTiming? = null,
    val oldestInputAgeNs: Long? = null
) {
    enum class Quality { INSUFFICIENT_SPATIAL_REFERENCE, ESTIMATED, GPS_REFERENCED }
    data class PositionMeters(val x: Double, val y: Double, val z: Double?)
    data class PositionUncertainty(val horizontalMeters: Double, val verticalMeters: Double?)
    data class NodeTiming(
        val timekeeperEpoch: String,
        val frameCounter: Long,
        val slot: Int?,
        val clockOffsetNs: Long?,
        val clockDriftPpm: Double?,
        val clockUncertaintyNs: Long?
    )

    fun toCsvRow(): String = listOf(sequence, estimateElapsedNs, coordinateFrameId,
        positionMeters?.x, positionMeters?.y, uncertainty?.horizontalMeters,
        oldestInputAgeNs, quality.name).joinToString(",") { it?.toString().orEmpty() }

    companion object {
        const val CSV_HEADER = "sequence,estimate_elapsed_ns,frame,east_m,north_m,horizontal_sigma_m,oldest_input_age_ns,quality"
    }

    init {
        require((quality != Quality.INSUFFICIENT_SPATIAL_REFERENCE) == (positionMeters != null))
        if (positionMeters != null) require(coordinateFrameId?.matches(Regex("[A-Za-z0-9_.-]+")) == true && uncertainty != null)
    }
}

/** One peer range is a constraint. Surveyed, independent ranges can produce a local fix. */
internal class IndoorFusionEngine {
    private var outputSequence = 0L
    private data class GpsOrigin(val id: String, val latitude: Double, val longitude: Double, val accuracyM: Double)
    private var origin: GpsOrigin? = null

    fun resetGpsFrame() { origin = null }

    fun process(
        frame: FusionInputReplay.InputFrame,
        surveyedRanges: Collection<SurveyedRangeSolver.Observation> = emptyList()
    ): IndoorPositionEnvelope {
        val estimate = SurveyedRangeSolver.solve(surveyedRanges, frame.range.callbackNs)
        val gps = frame.inputs[FusionInputReplay.Stream.LOCATION]?.sample
        val gpsAccuracy = gps?.horizontalAccuracyM?.takeIf { it.isFinite() && it > 0.0 }
        if (estimate == null && gps != null && gps.y != null && gpsAccuracy != null) {
            val reference = origin ?: GpsOrigin("gps-${UUID.randomUUID()}", gps.x, gps.y, gpsAccuracy)
                .also { origin = it }
            val deltaLongitude = (gps.y - reference.longitude + 540.0) % 360.0 - 180.0
            val east = Math.toRadians(deltaLongitude) * cos(Math.toRadians(reference.latitude)) * 6_371_000.0
            val north = Math.toRadians(gps.x - reference.latitude) * 6_371_000.0
            return IndoorPositionEnvelope(++outputSequence, frame.range.callbackNs, reference.id,
                IndoorPositionEnvelope.PositionMeters(east, north, null),
                IndoorPositionEnvelope.PositionUncertainty(gpsAccuracy + reference.accuracyM, null),
                IndoorPositionEnvelope.Quality.GPS_REFERENCED, oldestInputAgeNs = frame.range.callbackNs - gps.acquisitionNs)
        }
        return IndoorPositionEnvelope(
            sequence = ++outputSequence,
            estimateElapsedNs = frame.range.callbackNs,
            coordinateFrameId = estimate?.frameId,
            positionMeters = estimate?.let { IndoorPositionEnvelope.PositionMeters(it.eastMeters, it.northMeters, null) },
            uncertainty = estimate?.let { IndoorPositionEnvelope.PositionUncertainty(it.horizontalSigmaMeters, null) },
            quality = if (estimate == null) IndoorPositionEnvelope.Quality.INSUFFICIENT_SPATIAL_REFERENCE
                else IndoorPositionEnvelope.Quality.ESTIMATED,
            oldestInputAgeNs = estimate?.sourceAgeNs
        )
    }
}
