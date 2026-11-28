package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Version 1 payloads carried inside the authenticated Fusion mesh envelope. */
internal object RelayDashboardPayload {
    fun range(source: Int, peer: Int, meters: Float, capturedNs: Long, nowNs: Long, sequence: Int): ByteArray? {
        val age = ageMs(capturedNs, nowNs) ?: return null
        if (source !in setOf(6, 22, 26) || peer !in setOf(6, 22, 26) || source == peer ||
            !meters.isFinite() || meters !in 0f..<654.9995f) return null
        return ByteBuffer.allocate(29).put(0x78).put(1).put(peer.toByte()).putLong(capturedNs)
            .putInt((meters * 1000).roundToInt()).putInt(sequence).putShort(age).array()
    }

    fun syntheticGps(
        latitudeE7: Int, longitudeE7: Int, altitudeMm: Int, uncertaintyCm: Int,
        createdNs: Long, nowNs: Long, sequence: Int
    ): ByteArray? {
        val age = ageMs(createdNs, nowNs) ?: return null
        if (latitudeE7 !in -900_000_000..900_000_000 || longitudeE7 !in -1_800_000_000..1_800_000_000 ||
            uncertaintyCm !in 1..65_535 || sequence !in 0..65_535) return null
        return ByteBuffer.allocate(29).put(0x79).put(1).put(1).putLong(createdNs)
            .putInt(latitudeE7).putInt(longitudeE7).putShort(age).putInt(altitudeMm)
            .putShort(uncertaintyCm.toShort()).putShort(sequence.toShort()).array()
    }

    private fun ageMs(timestamp: Long, now: Long): Short? {
        if (timestamp <= 0 || now < timestamp) return null
        val elapsed = now - timestamp
        return if (elapsed >= 5_001_000_000L) null else (elapsed / 1_000_000).toShort()
    }
}
