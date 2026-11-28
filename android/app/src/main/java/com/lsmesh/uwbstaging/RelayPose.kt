package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.roundToInt

/** Local-frame control message. It never includes the GPS origin. */
internal data class RelayPose(
    val frame: UUID?,
    val sequence: Long,
    val sourceElapsedNs: Long,
    val inputAgeNs: Long?,
    val eastM: Double?,
    val northM: Double?,
    val accuracyBudgetM: Double?
) {
    fun encodeGatewayRecord(nowNs: Long): ByteArray? {
        if (frame == null) {
            return ByteBuffer.allocate(RelayControl.PACKET_SIZE)
                .put(0x72).putLong(0).putLong(0).putShort(sequence.toShort())
                .putLong(0).putShort((sourceElapsedNs / 1_000_000_000).toShort()).array()
        }
        val frameId = frame
        val age = inputAgeNs ?: return null
        if (nowNs < sourceElapsedNs || age < 0) return null
        val ageMs = (age + nowNs - sourceElapsedNs) / 1_000_000
        val east = eastM?.takeIf { it.isFinite() && it in -327.68..327.67 } ?: return null
        val north = northM?.takeIf { it.isFinite() && it in -327.68..327.67 } ?: return null
        val accuracy = accuracyBudgetM?.takeIf { it.isFinite() && it in 0.01..30.0 } ?: return null
        if (ageMs !in 0..5000) return null
        return ByteBuffer.allocate(RelayControl.PACKET_SIZE)
            .put(0x72)
            .putLong(frameId.mostSignificantBits)
            .putLong(frameId.leastSignificantBits)
            .putShort(sequence.toShort())
            .putShort(ageMs.toShort())
            .putShort((east * 100).roundToInt().toShort())
            .putShort((north * 100).roundToInt().toShort())
            .putShort((accuracy * 100).roundToInt().toShort())
            .putShort((sourceElapsedNs / 1_000_000_000).toShort())
            .array()
    }

    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).apply {
        put(if (frame == null) 0 else 1)
        putLong(frame?.mostSignificantBits ?: 0L)
        putLong(frame?.leastSignificantBits ?: 0L)
        putLong(sequence)
        putLong(sourceElapsedNs)
        putLong(inputAgeNs ?: -1L)
        putDouble(eastM ?: 0.0)
        putDouble(northM ?: 0.0)
        putDouble(accuracyBudgetM ?: 0.0)
    }.array()

    fun toDashboardJson(peerReference: Boolean = false): String {
        val source = if (peerReference) "V2 22" else "V2 26"
        val quality = when {
            frame == null -> "UNAVAILABLE"
            peerReference -> "PEER_GPS_REFERENCE"
            else -> "GPS_REFERENCED"
        }
        return """{"source":"$source","quality":"$quality","frame":${frame?.let { "\"$it\"" }},"sequence":"$sequence","sourceElapsedNs":"$sourceElapsedNs","inputAgeNs":$inputAgeNs,"eastM":$eastM,"northM":$northM,"accuracyBudgetM":$accuracyBudgetM}"""
    }

    companion object {
        private const val SIZE = 65

        fun fromEstimate(value: IndoorPositionEnvelope): RelayPose? {
            if (value.quality == IndoorPositionEnvelope.Quality.ESTIMATED) return null
            val frame = value.coordinateFrameId?.removePrefix("gps-")?.let(UUID::fromString)
            return RelayPose(frame, value.sequence, value.estimateElapsedNs, value.oldestInputAgeNs,
                value.positionMeters?.x, value.positionMeters?.y, value.uncertainty?.horizontalMeters)
        }

        fun decode(bytes: ByteArray, allowHeld: Boolean = false): RelayPose? {
            if (bytes.size != SIZE) return null
            val buffer = ByteBuffer.wrap(bytes)
            val kind = buffer.get().toInt()
            if (kind !in 0..1) return null
            val frame = UUID(buffer.long, buffer.long)
            val sequence = buffer.long
            val time = buffer.long
            val age = buffer.long
            val east = buffer.double
            val north = buffer.double
            val accuracy = buffer.double
            if (sequence <= 0 || time <= 0 || age >= time) return null
            if (kind == 0) return if (frame == UUID(0L, 0L) && age == -1L && east == 0.0 &&
                north == 0.0 && accuracy == 0.0) RelayPose(null, sequence, time, null, null, null, null) else null
            val ageLimit = if (allowHeld) 86_400_000_000_000L else GpsQualityGate.MAX_AGE_NS
            if (age !in 0..ageLimit || !east.isFinite() ||
                !north.isFinite() || accuracy !in 0.0..30.0 || accuracy == 0.0 || frame == UUID(0L, 0L)) return null
            return RelayPose(frame, sequence, time, age, east, north, accuracy)
        }
    }
}
