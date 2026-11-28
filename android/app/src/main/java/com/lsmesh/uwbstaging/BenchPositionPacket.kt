package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

internal data class BenchPositionPacket(
    val phoneId: Int,
    val frameId: Int,
    val sequence: Int,
    val sourceElapsedMs: Long,
    val eastCm: Int,
    val northCm: Int,
    val upCm: Int,
    val horizontalUncertaintyCm: Int,
    val verticalUncertaintyCm: Int
) {
    private fun bounded() = phoneId == 22 && frameId > 0 && sequence > 0 &&
        sourceElapsedMs in 0 until (1L shl 48) &&
        listOf(eastCm, northCm, upCm).all { it in -5000..5000 } &&
        horizontalUncertaintyCm in 1..2000 && verticalUncertaintyCm in 1..2000

    fun encode(): ByteArray {
        require(bounded()) { "Synthetic relay sample outside bench bounds" }
        val wire = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        wire.put('J'.code.toByte()).put(1).put(0xFD.toByte()).put(1)
        wire.putInt(phoneId).putInt(frameId).putInt(sequence).putLong(sourceElapsedMs)
        wire.putShort(eastCm.toShort()).putShort(northCm.toShort()).putShort(upCm.toShort())
        wire.putShort(horizontalUncertaintyCm.toShort()).putShort(verticalUncertaintyCm.toShort())
        wire.put(crc(wire.array()))
        return wire.array()
    }

    companion object {
        val INGRESS: UUID = UUID.fromString("4b4100e1-5253-4849-454c-440000000000")
        val EGRESS: UUID = UUID.fromString("4b4100e2-5253-4849-454c-440000000000")
        const val SIZE = 35

        fun decode(data: ByteArray): BenchPositionPacket? {
            if (data.size != SIZE || data[0] != 'J'.code.toByte() ||
                data[1] != 1.toByte() || data[2] != 0xFD.toByte() || data[3] != 1.toByte() ||
                crc(data) != data.last()) return null
            val wire = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            wire.position(4)
            return BenchPositionPacket(wire.int, wire.int, wire.int, wire.long,
                wire.short.toInt(), wire.short.toInt(), wire.short.toInt(),
                wire.short.toInt() and 0xFFFF, wire.short.toInt() and 0xFFFF).takeIf { it.bounded() }
        }

        private fun crc(bytes: ByteArray): Byte {
            var value = 0
            for (i in 0 until bytes.lastIndex) {
                value = value xor (bytes[i].toInt() and 255)
                repeat(8) { value = ((value shl 1) xor (if (value and 128 != 0) 7 else 0)) and 255 }
            }
            return value.toByte()
        }
    }
}
