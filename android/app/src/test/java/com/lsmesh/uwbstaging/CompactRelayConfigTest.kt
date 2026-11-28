package com.lsmesh.uwbstaging

import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class CompactRelayConfigTest {
    @Test fun fitsThreeFragmentsAndBindsBothChallenges() {
        val context = ByteArray(24) { it.toByte() }
        val config = "C/12:ab/9/11/125/0123456789abcdef0123456789abcdef"
        val key = SecretKeySpec(ByteArray(16), "AES")
        val payload = CompactRelayConfig.encode(context, config)
        val packets = RelayControl(key, true).encode(RelayControl.Type.COMPACT_CONFIG, payload)
        assertEquals(3, packets.size)
        val responder = RelayControl(key, false)
        val received = packets.mapNotNull(responder::offer).single()
        assertEquals(config, CompactRelayConfig.decode(context, received.payload)?.decodeToString())
        val changedResponderChallenge = context.copyOf().apply { this[23] = 1 }
        assertNull(CompactRelayConfig.decode(changedResponderChallenge, received.payload))
    }
}
