package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class MeshRangingClock(
    val node: Int,
    val epoch: Int,
    val frame: Int,
    val periodUs: Int,
    val ageUs: Int,
    val arrivalNs: Long
) {
    fun nextFrameTargetNs(deltaMs: Int): Long? {
        if (deltaMs < 0 || deltaMs.toLong() * 1000 >= periodUs) return null
        return arrivalNs + (periodUs - ageUs) * 1000L + deltaMs * 1_000_000L
    }

    companion object {
        fun decode(bytes: ByteArray, arrivalNs: Long): MeshRangingClock? {
            if (bytes.size != 14 || bytes[0] != 0x74.toByte() || bytes[1] != 1.toByte() ||
                bytes[3] != 5.toByte()) return null
            fun unsigned(index: Int) = bytes[index].toInt() and 255
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val period = buffer.getInt(6)
            val age = buffer.getInt(10)
            if (unsigned(2) !in listOf(6, 22, 26) || period !in 100_000..10_000_000 || age !in 0 until period) return null
            return MeshRangingClock(unsigned(2), unsigned(4), unsigned(5), period, age, arrivalNs)
        }
    }
}
