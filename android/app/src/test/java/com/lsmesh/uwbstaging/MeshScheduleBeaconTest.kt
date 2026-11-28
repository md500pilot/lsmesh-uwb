package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class MeshScheduleBeaconTest {
    private val key = ByteArray(16) { 5 }
    private val beacon = MeshScheduleBeacon(51, 7, 255, 100, 2)

    private fun clock(node: Int, frame: Int, elapsedMs: Long, epoch: Int = 7) =
        MeshRangingClock(node, epoch, frame, 870_000, 700_000, elapsedMs * 1_000_000)

    @Test fun addressedEnvelopeAcceptsOnlyItsAuthenticatedTarget() {
        val packet = ByteBuffer.allocate(29).put(MeshStartGrant.MARKER).put(1).put(26).put(22)
            .put(7).put(255.toByte()).putShort((0x4000 or 1024 or 100).toShort())
            .putInt(51).put(0).array()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update("LSMESH schedule beacon fanout v1".encodeToByteArray())
        mac.doFinal(packet.copyOf(13)).copyOf(16).copyInto(packet, 13)
        assertEquals(beacon, MeshScheduleBeacon.decodeAddressed(packet, 22, key))
        assertNull(MeshScheduleBeacon.decodeAddressed(packet, 6, key))
        assertNull(MeshStartGrant.decode(packet, 51, key, 26, 22))
    }

    @Test fun oneBeaconArmsAllThreeWithNoAcknowledgements() {
        val packet = beacon.encode(key)
        val leases = listOf(26, 22, 6).associateWith { MeshScheduleLease(50) }
        for ((node, lease) in leases) {
            assertTrue(lease.accept(checkNotNull(MeshScheduleBeacon.decode(packet, key)), clock(node, 253, 1000)))
            assertFalse(lease.accept(beacon, clock(node, 253, 1000)))
            lease.observe(clock(node, 254, 1870))
            assertNull(lease.activeAt(2_139_999_999))
            assertEquals(listOf(26, 22, 6), lease.activeAt(2_140_000_000)?.controllers)
            lease.observe(clock(node, 255, 2740))
            assertEquals(beacon, lease.activeAt(3_400_000_000))
            lease.observe(clock(node, 0, 3610))
            assertNull(lease.activeAt(3_610_000_000))
        }
    }

    @Test fun aMissedBeaconAndClockLossFailSilent() {
        val missing = MeshScheduleLease()
        val received = MeshScheduleLease()
        assertTrue(received.accept(beacon, clock(22, 253, 1000)))
        received.observe(clock(22, 254, 1870))
        assertNull(missing.activeAt(2_140_000_000))
        assertEquals(beacon, received.activeAt(2_140_000_000))
        assertNull(received.activeAt(3_500_000_000))
        assertFalse(received.accept(beacon, clock(22, 253, 4000)))
        assertFalse(MeshScheduleLease(beacon.generation).accept(beacon, clock(22, 253, 4000)))
    }

    @Test fun aLengthenedFrameBeforeActivationDoesNotDiscardTheLease() {
        val lease = MeshScheduleLease()
        assertTrue(lease.accept(beacon, clock(6, 252, 1000)))
        lease.observe(clock(6, 253, 1900))
        assertNull(lease.activeAt(3_510_000_000))
        assertTrue(lease.pendingOrActive)
        lease.observe(clock(6, 254, 3520))
        assertEquals(beacon, lease.activeAt(3_790_000_000))
        assertNull(lease.activeAt(5_200_000_000))
    }

    @Test fun rejectsTamperingWrongEpochLateArrivalAndMissingStartReference() {
        val packet = beacon.encode(key)
        packet[12] = 3
        assertNull(MeshScheduleBeacon.decode(packet, key))
        assertNull(MeshScheduleBeacon.decode(beacon.encode(key), ByteArray(16)))
        val lease = MeshScheduleLease()
        assertFalse(lease.accept(beacon, clock(6, 253, 1000, 8)))
        assertFalse(lease.accept(beacon, clock(6, 254, 1000)))
        assertTrue(lease.accept(beacon, clock(6, 253, 1000)))
        lease.observe(clock(6, 255, 2740))
        assertNull(lease.activeAt(2_800_000_000))
        assertFalse(lease.accept(beacon, clock(6, 253, 3000)))
    }
}
