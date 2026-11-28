package com.lsmesh.uwbstaging

import kotlin.math.hypot
import kotlin.math.sqrt

/** Local 2D range solver. The surveyed anchor frame fixes translation, rotation and scale. */
internal object SurveyedRangeSolver {
    data class Observation(
        val anchorId: String,
        val frameId: String,
        val eastMeters: Double,
        val northMeters: Double,
        val distanceMeters: Double,
        val sigmaMeters: Double,
        val confidence: Double,
        val callbackNs: Long
    )

    data class Estimate(val frameId: String, val eastMeters: Double, val northMeters: Double,
                        val horizontalSigmaMeters: Double, val sourceAgeNs: Long)

    private val frameIdPattern = Regex("[A-Za-z0-9_.-]+")
    private const val MAX_AGE_NS = 250_000_000L

    fun solve(observations: Collection<Observation>, callbackNs: Long): Estimate? {
        if (callbackNs < 0) return null
        val fresh = observations.filter { sample ->
            sample.anchorId.isNotBlank() && frameIdPattern.matches(sample.frameId) && sample.confidence in 0.01..1.0 &&
                sample.callbackNs in 0..callbackNs && callbackNs - sample.callbackNs <= MAX_AGE_NS &&
                sample.eastMeters.isFinite() && sample.northMeters.isFinite() &&
                sample.distanceMeters.isFinite() && sample.distanceMeters > 0 &&
                sample.sigmaMeters.isFinite() && sample.sigmaMeters in 0.01..100.0
        }
        val frame = fresh.firstOrNull()?.frameId ?: return null
        if (fresh.any { it.frameId != frame }) return null
        val samples = fresh.groupBy { it.anchorId }.values.map { values -> values.maxBy { it.callbackNs } }
        if (samples.size < 3) return null

        // Seed from an anchor-relative linear solve. Refinement below uses all range residuals.
        val reference = samples.first()
        val seed = NormalEquations()
        for (sample in samples.drop(1)) {
            val x = sample.eastMeters - reference.eastMeters
            val y = sample.northMeters - reference.northMeters
            val residual = (x * x + y * y + reference.distanceMeters * reference.distanceMeters -
                sample.distanceMeters * sample.distanceMeters) / 2
            seed.add(x, y, residual, sample.weight())
        }
        val initial = seed.step() ?: return null
        var east = reference.eastMeters + initial.first
        var north = reference.northMeters + initial.second

        repeat(12) {
            val normal = linearize(samples, east, north)
            val (dx, dy) = normal.step() ?: return null
            if (hypot(dx, dy) < 0.0001) {
                val uncertainty = normal.horizontalSigma() ?: return null
                val weightedRms = sqrt(normal.sumSquared / normal.totalWeight)
                // Independent ranges must corroborate the estimate. Large residuals reject the frame.
                if (!weightedRms.isFinite() || normal.sumSquared > 9.0 * samples.size ||
                    uncertainty > 100.0) return null
                return Estimate(frame, east, north, hypot(uncertainty, weightedRms),
                    callbackNs - samples.minOf { it.callbackNs })
            }
            east += dx
            north += dy
        }
        return null
    }

    private fun Observation.weight() = confidence / (sigmaMeters * sigmaMeters)

    private fun linearize(samples: List<Observation>, east: Double, north: Double): NormalEquations {
        val normal = NormalEquations()
        for (sample in samples) {
            val x = east - sample.eastMeters
            val y = north - sample.northMeters
            val prediction = hypot(x, y)
            val scale = prediction.coerceAtLeast(1e-9)
            normal.add(x / scale, y / scale, sample.distanceMeters - prediction, sample.weight())
        }
        return normal
    }

    private class NormalEquations {
        private var xx = 0.0
        private var xy = 0.0
        private var yy = 0.0
        private var xr = 0.0
        private var yr = 0.0
        var totalWeight = 0.0
            private set
        var sumSquared = 0.0
            private set

        fun add(x: Double, y: Double, residual: Double, weight: Double) {
            xx += x * x * weight
            xy += x * y * weight
            yy += y * y * weight
            xr += x * residual * weight
            yr += y * residual * weight
            totalWeight += weight
            sumSquared += residual * residual * weight
        }

        private fun determinant(): Double? {
            val determinant = xx * yy - xy * xy
            val trace = xx + yy
            return determinant.takeIf { it.isFinite() && it > 1e-6 * trace * trace }
        }

        fun step(): Pair<Double, Double>? {
            val determinant = determinant() ?: return null
            return Pair((yy * xr - xy * yr) / determinant, (xx * yr - xy * xr) / determinant)
        }

        fun horizontalSigma(): Double? {
            val determinant = determinant() ?: return null
            return sqrt((xx + yy) / determinant)
        }
    }
}
