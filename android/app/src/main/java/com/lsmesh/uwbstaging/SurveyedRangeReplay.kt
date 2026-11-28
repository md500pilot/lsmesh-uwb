package com.lsmesh.uwbstaging

import java.io.BufferedReader

/** Bench replay input. The caller supplies surveyed coordinates and calibrated range uncertainty. */
internal object SurveyedRangeReplay {
    const val HEADER = "window,anchor,frame,east_m,north_m,distance_m,sigma_m,confidence,callback_elapsed_ns"

    fun replay(reader: BufferedReader): List<IndoorPositionEnvelope> {
        require(reader.readLine()?.removePrefix("\uFEFF") == HEADER) { "Invalid surveyed range CSV header" }
        val windows = linkedMapOf<Long, MutableList<SurveyedRangeSolver.Observation>>()
        var count = 0
        reader.forEachLine { line ->
            count++
            require(count <= 2000) { "Replay limit is 2,000 anchor observations" }
            val fields = line.split(',')
            val window = fields.first().toLongOrNull()
            require(fields.size == 9 && window != null && window >= 0) { "Invalid row ${count + 1}" }
            val numbers = fields.subList(3, 8).map(String::toDoubleOrNull)
            val elapsed = fields[8].toLongOrNull()
            require(numbers.all { it != null && it.isFinite() } && elapsed != null && elapsed >= 0) {
                "Invalid measurement on row ${count + 1}"
            }
            val (east, north, distance, sigma, confidence) = numbers.map { requireNotNull(it) }
            windows.getOrPut(window) { mutableListOf() }.add(SurveyedRangeSolver.Observation(
                fields[1], fields[2], east, north, distance, sigma, confidence, elapsed))
        }
        require(windows.isNotEmpty()) { "No surveyed anchor observations" }
        val engine = IndoorFusionEngine()
        val replay = FusionInputReplay()
        return windows.values.mapIndexed { index, samples ->
            val latest = samples.maxBy { it.callbackNs }
            val frame = replay.onRange(FusionInputReplay.RangeConstraint(index + 1, latest.distanceMeters, latest.callbackNs))
            engine.process(frame, samples)
        }
    }
}
