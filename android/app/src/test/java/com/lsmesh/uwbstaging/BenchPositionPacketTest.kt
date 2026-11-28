package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test

class BenchPositionPacketTest {
    @Test fun matchesTheHostReferenceVector() {
        val sample = BenchPositionPacket(22, 100, 1, 123000, 125, -250, 37, 40, 70)
        val golden = "4a01fd0116000000640000000100000078e00100000000007d0006ff2500280046009b"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(golden, sample.encode())
        assertEquals(sample, BenchPositionPacket.decode(golden))
        val corrupt = golden.copyOf().also { it[24] = 0 }
        assertNull(BenchPositionPacket.decode(corrupt))
        assertNull(BenchPositionPacket.decode(golden.copyOf(34)))
        assertThrows(IllegalArgumentException::class.java) { sample.copy(eastCm = 5001).encode() }
    }
}
