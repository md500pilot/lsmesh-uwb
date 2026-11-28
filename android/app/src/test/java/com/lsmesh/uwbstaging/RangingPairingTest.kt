package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test

class RangingPairingTest {
    @Test fun stopKeepsCodesButNeverReusesTheAndroidSession() {
        val pairing = RangingPairing<String>()
        pairing.prepare("scope-1", "local-1")
        assertEquals("scope-1", pairing.readySession)
        pairing.start("peer-1")
        assertNull(pairing.readySession)
        pairing.stop()
        pairing.stop()
        assertEquals(RangingPairing.Phase.SPENT, pairing.phase)
        assertEquals("local-1", pairing.localCode)
        assertEquals("peer-1", pairing.peerCode)
        assertNull(pairing.readySession)
        assertThrows(IllegalStateException::class.java) { pairing.start("peer-1") }
    }

    @Test fun resetRequiresFreshNegotiationBeforeRestart() {
        val pairing = RangingPairing<String>()
        pairing.prepare("scope-1", "local-1")
        pairing.start("peer-1")
        pairing.stop()
        assertThrows(IllegalStateException::class.java) { pairing.prepare("scope-2", "local-2") }
        pairing.reset()
        assertNull(pairing.localCode)
        assertNull(pairing.peerCode)
        pairing.prepare("scope-2", "local-2")
        assertEquals("scope-2", pairing.readySession)
        pairing.start("peer-2")
        assertEquals("local-2", pairing.localCode)
        assertEquals("peer-2", pairing.peerCode)
    }
}
