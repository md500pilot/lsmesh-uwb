package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class RelayControlTest {
    @Test fun retransmissionCompletesConfigurationWithMissingFragments() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val sender = RelayControl(key, true)
        val receiver = RelayControl(key, false)
        val config = ByteArray(104) { it.toByte() }
        val packets = sender.encode(RelayControl.Type.CONFIG, config)
        assertTrue(listOf(1, 2, 4, 5).mapNotNull { receiver.offer(packets[it]) }.isEmpty())
        val recovered = listOf(0, 1, 3).mapNotNull { receiver.offer(packets[it]) }.single()
        assertArrayEquals(config, recovered.payload)
    }

    @Test fun responderRecoveryUsesAuthenticatedResponderDirection() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val controller = RelayControl(key, true)
        val responder = RelayControl(key, false)
        val context = controller.token() + responder.token()
        val wire = responder.encode(RelayControl.Type.RECOVER, context)
        val received = wire.mapNotNull(controller::offer).single()
        assertEquals(RelayControl.Type.RECOVER, received.type)
        assertArrayEquals(context, received.payload)
        assertTrue(wire.mapNotNull(responder::offer).isEmpty())
    }

    @Test fun exchangeRejectsTamperingAndWrongKey() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val controller = RelayControl(key, true)
        val responder = RelayControl(key, false)
        val config = ByteArray(104) { it.toByte() }
        val packets = controller.encode(RelayControl.Type.CONFIG, config)
        assertEquals(6, packets.size)
        assertTrue(packets.all { it.size == RelayControl.PACKET_SIZE })
        assertArrayEquals(config, packets.mapNotNull(responder::offer).single().payload)
        val corrupted = packets.map { it.copyOf() }
        corrupted[2][8] = (corrupted[2][8].toInt() xor 1).toByte()
        assertTrue(corrupted.mapNotNull(responder::offer).isEmpty())
        assertTrue(packets.drop(1).mapNotNull(responder::offer).isEmpty())
        val wrong = RelayControl(SecretKeySpec(ByteArray(32), "AES"), false)
        assertTrue(packets.mapNotNull(wrong::offer).isEmpty())
        assertTrue(packets.mapNotNull(controller::offer).isEmpty())
        val context = ByteArray(24)
        val ready = responder.encode(RelayControl.Type.READY, context)
        assertArrayEquals(context, ready.mapNotNull(controller::offer).single().payload)
        assertFalse(
            ready.zip(responder.encode(RelayControl.Type.READY, context)).all { (a, b) -> a.contentEquals(b) }
        )
    }
}
