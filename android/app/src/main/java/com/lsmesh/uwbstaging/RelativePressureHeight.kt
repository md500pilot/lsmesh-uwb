package com.lsmesh.uwbstaging

import kotlin.math.pow

/** Relative pressure height for the capture bench. A floor label needs a separate seed. */
internal class RelativePressureHeight {
    private var baselineHpa: Double? = null

    fun reset() {
        baselineHpa = null
    }

    fun update(pressureHpa: Double): Double? {
        if (!pressureHpa.isFinite() || pressureHpa <= 0.0) return null
        val reference = baselineHpa ?: pressureHpa.also { baselineHpa = it }
        return 44330.0 * (1.0 - (pressureHpa / reference).pow(0.1903))
    }
}
