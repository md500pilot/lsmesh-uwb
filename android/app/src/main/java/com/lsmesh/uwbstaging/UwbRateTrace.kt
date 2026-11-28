package com.lsmesh.uwbstaging

internal class UwbRateTrace(val mode: String, val startedNs: Long) {
    private val rows = ArrayList<String>()

    fun range(callbackNs: Long, nativeNs: Long, valid: Boolean, peerIndex: Int) {
        if (rows.size < 4096) rows += "range,$callbackNs,$nativeNs,${if (valid) 1 else 0},,,,,$peerIndex"
    }

    fun clock(ref: MeshRangingClock) {
        if (rows.size < 4096) {
            rows += "clock,${ref.arrivalNs},,,${ref.epoch},${ref.frame},${ref.periodUs},${ref.ageUs},"
        }
    }

    fun snapshot(): String =
        "type,arrival_ns,native_measurement_ns,valid,epoch,frame,period_us,board_age_us,peer_index\n" + rows.joinToString("\n")
}
