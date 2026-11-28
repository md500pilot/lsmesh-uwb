package com.lsmesh.uwbstaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MeshRangingClockTest {
    @Test fun authenticatesGrantForOnePreparedSessionAcrossFrameWrap() {
        val key = ByteArray(16) { it.toByte() }
        val original = MeshStartGrant(4, (248 + 24) % 256, 600)
        val packet = original.encode(123, key)
        assertEquals(original, MeshStartGrant.decode(packet, 123, key))
        assertNull(MeshStartGrant.decode(packet, 124, key))
        assertNull(MeshStartGrant.decode(packet, 123, ByteArray(16)))
        assertNull(MeshStartGrant.decode(packet, 123, key, 26, 22))
        packet[5] = 17
        assertNull(MeshStartGrant.decode(packet, 123, key))
    }
    @Test fun decodesEpochAndPredictsNextFrameFromTheBoardAge() {
        val bytes = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(0x74, 1, 6, 5, 7, -1))
            .putInt(870_000).putInt(750_000).array()
        val ref = checkNotNull(MeshRangingClock.decode(bytes, 1_000_000_000L))
        assertEquals(255, ref.frame)
        assertEquals(7, ref.epoch)
        assertEquals(1_520_000_000L, ref.nextFrameTargetNs(400))
        assertNull(ref.nextFrameTargetNs(870))
        bytes[3] = 22
        assertNull(MeshRangingClock.decode(bytes, 1_000_000_000L))
    }
}
