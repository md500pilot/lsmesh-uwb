package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

class BluetoothPairingWireTest {
    @Test fun controllerAndResponderMessagesRoundTripAcrossTwoFreshRuns() {
        val responderCode = "R/C0:03"
        val firstControllerCode = "C/A0:12/9/10/7/" + "01".repeat(16)
        val secondControllerCode = "C/A0:12/9/11/8/" + "12".repeat(16)
        for (controllerCode in listOf(firstControllerCode, secondControllerCode)) {
            val controllerWire = encode(PairingWire.Message.CONTROLLER to controllerCode)
            val responderWire = encode(PairingWire.Message.RESPONDER to responderCode, PairingWire.Message.READY to "")
            assertEquals(controllerCode, reader(controllerWire).receive(PairingWire.Message.CONTROLLER))
            val receiver = reader(responderWire)
            assertEquals(responderCode, receiver.receive(PairingWire.Message.RESPONDER))
            assertEquals("", receiver.receive(PairingWire.Message.READY))
        }
        assertNotEquals(firstControllerCode, secondControllerCode)
    }

    @Test fun rejectsWrongRolesUnknownMessagesAndMalformedCodes() {
        assertThrows(IllegalArgumentException::class.java) { encode(PairingWire.Message.RESPONDER to "R/INVALID") }
        assertThrows(IllegalArgumentException::class.java) { encode(PairingWire.Message.READY to "unexpected") }
        val encoded = encode(PairingWire.Message.RESPONDER to "R/C0:03")
        assertThrows(IOException::class.java) { reader(encoded).receive(PairingWire.Message.READY) }
        encoded[5] = 127
        assertThrows(IOException::class.java) { reader(encoded).receive(PairingWire.Message.RESPONDER) }
        assertThrows(IOException::class.java) {
            reader(encode(PairingWire.Message.RESPONDER to "R/C0:03").dropLast(2).toByteArray())
                .receive(PairingWire.Message.RESPONDER)
        }
    }

    @Test fun permitsExtendedUwbAddresses() {
        val code = "R/AA:BB:CC:DD:EE:FF:00:11"
        assertEquals(code, reader(encode(PairingWire.Message.RESPONDER to code)).receive(PairingWire.Message.RESPONDER))
    }

    private fun encode(vararg frames: Pair<PairingWire.Message, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        val writer = PairingWire(DataInputStream(ByteArrayInputStream(byteArrayOf())), DataOutputStream(bytes))
        frames.forEach { (message, value) -> writer.send(message, value) }
        return bytes.toByteArray()
    }

    private fun reader(bytes: ByteArray) =
        PairingWire(DataInputStream(ByteArrayInputStream(bytes)), DataOutputStream(ByteArrayOutputStream()))
}
