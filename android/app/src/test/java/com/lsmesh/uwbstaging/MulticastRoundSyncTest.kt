package com.lsmesh.uwbstaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MulticastRoundSyncTest {
    @Test fun authenticCheckpointsKeepControllerIdsAcrossResponderLoss() {
        val key = ByteArray(16) { it.toByte() }
        val sender = MulticastRoundSync(42, key)
        val receiver = MulticastRoundSync(42, key)
        var time = 700_000_000L
        val history = listOf(80, 120, 200, 80, 160, 120, 320, 80, 200, 120, 440,
            80, 160, 240, 120, 80, 320, 120, 80, 240, 160, 80, 120, 200, 40, 320)
        history.forEachIndexed { index, gap ->
            time += gap * 1_000_000L
            sender.observe(time)
            if (index != 12) receiver.observe(time + 200_000_000L)
            if (index == 9) {
                val first = checkNotNull(sender.checkpoint(22))
                assertNull(receiver.receive(first, 6, time + 400_000_000L))
                val altered = first.copyOf().apply { this[13] = (this[13].toInt() xor 1).toByte() }
                assertNull(receiver.receive(altered, 22, time + 400_000_000L))
                assertNull(receiver.receive(first, 22, time + 400_000_000L))
            }
        }
        val packet = checkNotNull(sender.checkpoint(22))
        val match = receiver.receive(packet, 22, time + 400_000_000L)
        assertEquals(26, match?.round)
        assertEquals(25, match?.localIndex)
        assertNull(receiver.receive(packet, 22, time + 400_000_000L))
        assertNull(MulticastRoundSync(43, key).receive(packet, 22, time + 400_000_000L))
    }

    @Test fun repeatedTimingPatternIsAmbiguous() {
        val key = ByteArray(16)
        val sender = MulticastRoundSync(42, key)
        val receiver = MulticastRoundSync(42, key)
        for (index in 1..25) {
            val timestamp = index * 120_000_000L
            sender.observe(timestamp)
            receiver.observe(timestamp)
        }
        val packet = checkNotNull(sender.checkpoint(6))
        assertNull(receiver.receive(packet, 6, 3_010_000_000))
    }
}
