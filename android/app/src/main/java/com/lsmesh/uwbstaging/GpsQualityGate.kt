package com.lsmesh.uwbstaging

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal class GpsQualityGate {
    data class Fix(val elapsedNs: Long, val latitude: Double, val longitude: Double, val accuracyM: Double?)
    enum class Status { ACCEPTED, INVALID, STALE, INACCURATE, OUT_OF_ORDER, INCONSISTENT }
    data class Evaluation(
        val status: Status,
        val ageNs: Long?,
        val previous: Fix? = null,
        val residualM: Double? = null,
        val limitM: Double? = null,
        val reacquired: Boolean = false
    )

    private var accepted: Fix? = null

    fun clear() { accepted = null }

    fun offer(candidate: Fix, callbackNs: Long, beforeCommit: (Evaluation) -> Unit): Status {
        val evaluation = evaluate(candidate, callbackNs)
        beforeCommit(evaluation)
        if (evaluation.status == Status.ACCEPTED) accepted = candidate
        return evaluation.status
    }

    private fun evaluate(fix: Fix, callbackNs: Long): Evaluation {
        if (fix.elapsedNs <= 0 || callbackNs < fix.elapsedNs ||
            fix.latitude !in -90.0..90.0 || fix.longitude !in -180.0..180.0) {
            return Evaluation(Status.INVALID, null)
        }
        val age = callbackNs - fix.elapsedNs
        if (age > MAX_AGE_NS) return Evaluation(Status.STALE, age)
        val accuracy = fix.accuracyM
        if (accuracy == null || accuracy <= 0.0 || accuracy > 15.0 || !accuracy.isFinite()) {
            return Evaluation(Status.INACCURATE, age)
        }
        val prior = accepted ?: return Evaluation(Status.ACCEPTED, age)
        val elapsed = fix.elapsedNs - prior.elapsedNs
        if (elapsed <= 0L) return Evaluation(Status.OUT_OF_ORDER, age, prior)
        val residual = separationMeters(prior, fix)
        val limit = 2.0 * (accuracy + checkNotNull(prior.accuracyM)) + 12.0 * elapsed / 1e9
        val status = if (residual <= limit) Status.ACCEPTED else Status.INCONSISTENT
        return Evaluation(status, age, prior, residual, limit,
            reacquired = status == Status.ACCEPTED && elapsed >= 5_000_000_000L)
    }

    private fun separationMeters(first: Fix, second: Fix): Double {
        val firstLat = Math.toRadians(first.latitude)
        val secondLat = Math.toRadians(second.latitude)
        val halfLongitudeDelta = Math.toRadians(second.longitude - first.longitude) / 2.0
        val a = sin((secondLat - firstLat) / 2.0).let { it * it } +
            cos(firstLat) * cos(secondLat) * sin(halfLongitudeDelta).let { it * it }
        return 12_742_000.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    companion object {
        const val MAX_AGE_NS = 2_000_000_000L
    }
}
