package com.lsmesh.uwbstaging

import androidx.core.uwb.RangingCapabilities
import androidx.core.uwb.RangingPosition
import org.json.JSONObject

internal fun RangingPosition.antennaAngles(
    capabilities: RangingCapabilities, disabled: Boolean, receivedNs: Long
): JSONObject? {
    if (!BuildConfig.AOA_BENCH || disabled || elapsedRealtimeNanos !in 1..receivedNs ||
        receivedNs - elapsedRealtimeNanos > 2_000_000_000L) return null
    val az = azimuth?.value?.takeIf { capabilities.isAzimuthalAngleSupported && it in -180f..180f }
    val el = elevation?.value?.takeIf { capabilities.isElevationAngleSupported && it in -90f..90f }
    if (az == null && el == null) return null
    return JSONObject()
        .put("source", "androidx-uwb")
        .put("frame", "antenna-boresight")
        .put("measurementNs", elapsedRealtimeNanos)
        .put("azimuthValid", az != null)
        .put("elevationValid", el != null)
        .put("azimuthDeg", az?.toDouble())
        .put("elevationDeg", el?.toDouble())
}

internal fun angleSummary(angles: JSONObject?): String {
    if (angles == null) return ""
    val text = listOfNotNull(
        angles.optDouble("azimuthDeg").takeIf(Double::isFinite)?.let { "az %.1f°".format(java.util.Locale.US, it) },
        angles.optDouble("elevationDeg").takeIf(Double::isFinite)?.let { "el %.1f°".format(java.util.Locale.US, it) }
    ).joinToString(" · ")
    return if (text.isEmpty()) "" else " · Android UWB $text"
}
