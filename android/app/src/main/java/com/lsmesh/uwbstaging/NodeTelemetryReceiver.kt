package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Read-only receiver for the Telemetry V1 GATT notifications in V2 v7.30.51 SF6. */
internal class NodeTelemetryReceiver {
    private var partial: Partial? = null

    private class Partial(val message: Int, val startedNs: Long) {
        val payload = ByteArray(SNAPSHOT_BYTES)
        var length = 0
    }

    data class GeographicOrigin(val latitudeMicrodegrees: Int, val longitudeMicrodegrees: Int)

    data class LocalFrame(val nodeId: Int, val bootId: Long, val origin: GeographicOrigin)
    data class Offset(val eastCentimeters: Int, val northCentimeters: Int)

    data class Observation(
        val nodeId: Int,
        val bootId: Long,
        val frameCounter: Int,
        val sequence: Int,
        val origin: GeographicOrigin?,
        val offset: Offset?,
        val altitudeCentimeters: Int?,
        val floor: Int?,
        val confidenceCode: Int,
        val reportedAgeMs: Int,
        val held: Boolean,
        val ageSaturated: Boolean,
        val receivedElapsedNs: Long
    ) {
        val localFrame get() = origin?.let { LocalFrame(nodeId, bootId, it) }

        // V1 carries age, rather than the source's absolute monotonic clock or BLE transit delay.
        fun minimumAgeMs(nowElapsedNs: Long): Long? = if (nowElapsedNs < receivedElapsedNs) null
            else reportedAgeMs + (nowElapsedNs - receivedElapsedNs) / 1_000_000

        fun freshOffset(nowElapsedNs: Long, maximumAgeMs: Long): Offset? {
            require(maximumAgeMs >= 0)
            val age = minimumAgeMs(nowElapsedNs) ?: return null
            return offset.takeIf { confidenceCode > 0 && !held && !ageSaturated && age <= maximumAgeMs }
        }
    }

    fun reset() {
        partial = null
    }

    /** Call reset at each disconnect. The argument timestamp comes from the phone clock. */
    fun acceptNotification(data: ByteArray, receivedElapsedNs: Long): Observation? {
        if (data.size !in 5..(SNAPSHOT_BYTES + 4) || unsigned(data[0]) != 0xA7 ||
            unsigned(data[3]) != SNAPSHOT_BYTES || receivedElapsedNs < 0) {
            reset()
            return null
        }
        val message = unsigned(data[1])
        val offset = unsigned(data[2])
        val size = data.size - 4
        if (offset == 0) partial = Partial(message, receivedElapsedNs)
        val current = partial ?: return null
        if (message != current.message || offset != current.length || offset + size > SNAPSHOT_BYTES ||
            receivedElapsedNs < current.startedNs || receivedElapsedNs - current.startedNs > MAX_ASSEMBLY_NS) {
            reset()
            return null
        }
        data.copyInto(current.payload, offset, 4)
        current.length += size
        if (current.length != SNAPSHOT_BYTES) return null
        reset()
        return decodeSnapshot(current.payload, receivedElapsedNs)
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("4b410001-5253-4849-454c-440000000000")
        val NOTIFY_UUID: UUID = UUID.fromString("4b41000a-5253-4849-454c-440000000000")
        private const val SNAPSHOT_BYTES = 35
        private const val MAX_ASSEMBLY_NS = 30_000_000_000L
        private const val ORIGIN = 1
        private const val POSITION = 2
        private const val ALTITUDE = 4
        private const val FLOOR = 8
        private const val HELD = 16
        private const val AGE_SATURATED = 32

        fun decodeSnapshot(data: ByteArray, receivedElapsedNs: Long): Observation? {
            if (data.size != SNAPSHOT_BYTES || receivedElapsedNs < 0 ||
                unsigned(data[0]) != 'G'.code || unsigned(data[1]) != 1 || unsigned(data[2]) != 0xFE ||
                crc8(data) != unsigned(data.last())) return null
            val wire = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val node = unsigned(data[3])
            val flags = unsigned(data[4])
            val boot = wire.getInt(5).toLong() and 0xFFFFFFFFL
            val frame = wire.getShort(9).toInt() and 0xFFFF
            val sequence = wire.getShort(11).toInt() and 0xFFFF
            val ageMs = wire.getShort(13).toInt() and 0xFFFF
            val confidence = unsigned(data[33])
            val hasPosition = flags and POSITION != 0
            val hasAltitude = flags and ALTITUDE != 0
            val saturated = flags and AGE_SATURATED != 0
            val origin = if (flags and ORIGIN != 0) GeographicOrigin(wire.getInt(19), wire.getInt(23)) else null
            if (node !in 1..254 || boot == 0L || confidence > 63 || flags and 0xC0 != 0 ||
                (hasPosition && origin == null) ||
                (origin != null && (origin.latitudeMicrodegrees !in -90_000_000..90_000_000 ||
                    origin.longitudeMicrodegrees !in -180_000_000..180_000_000)) ||
                (hasAltitude && unsigned(data[31]) != 1) ||
                ((hasPosition || hasAltitude) && (saturated || ageMs > 5000))) return null
            val offset = if (hasPosition) Offset(wire.getShort(15).toInt(), wire.getShort(17).toInt()) else null
            return Observation(node, boot, frame, sequence, origin, offset,
                wire.getInt(27).takeIf { hasAltitude }, data[32].toInt().takeIf { flags and FLOOR != 0 },
                confidence, ageMs, flags and HELD != 0, saturated, receivedElapsedNs)
        }

        private fun unsigned(value: Byte) = value.toInt() and 0xFF

        private fun crc8(bytes: ByteArray): Int {
            var crc = 0
            for (index in 0 until bytes.lastIndex) {
                crc = crc xor unsigned(bytes[index])
                repeat(8) { crc = ((crc shl 1) xor (if (crc and 0x80 != 0) 0x07 else 0)) and 0xFF }
            }
            return crc
        }
    }
}
