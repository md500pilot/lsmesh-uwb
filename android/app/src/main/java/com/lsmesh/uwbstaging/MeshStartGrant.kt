package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class MeshStartGrant(val epoch: Int, val frame: Int, val deltaMs: Int,
                                   val controller: Int = 26, val responder: Int = 6) {
    fun encode(sessionId: Int, rangingKey: ByteArray): ByteArray {
        val bytes = ByteBuffer.allocate(RelayControl.PACKET_SIZE)
            .put(MARKER).put(1).put(controller.toByte()).put(responder.toByte())
            .put(epoch.toByte()).put(frame.toByte())
            .putShort(deltaMs.toShort()).putInt(sessionId).put(0).array()
        tag(bytes, rangingKey).copyInto(bytes, 13)
        return bytes
    }

    companion object {
        const val MARKER: Byte = 0x76
        fun decode(bytes: ByteArray, sessionId: Int, rangingKey: ByteArray,
                   controller: Int = 26, responder: Int = 6): MeshStartGrant? {
            if (bytes.size != RelayControl.PACKET_SIZE || bytes[0] != MARKER ||
                bytes[1] != 1.toByte() || bytes[2] != controller.toByte() || bytes[3] != responder.toByte() ||
                bytes[12] != 0.toByte()) return null
            val body = ByteBuffer.wrap(bytes)
            val delta = body.getShort(6).toInt() and 65535
            if (body.getInt(8) != sessionId || delta !in 200..10_000 ||
                !MessageDigest.isEqual(bytes.copyOfRange(13, bytes.size), tag(bytes, rangingKey))) return null
            return MeshStartGrant(bytes[4].toInt() and 255, bytes[5].toInt() and 255, delta, controller, responder)
        }

        private fun tag(bytes: ByteArray, rangingKey: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(rangingKey, "HmacSHA256"))
            val grantKey = mac.doFinal("LSMESH UWB mesh start grant v1".encodeToByteArray())
            try {
                mac.init(SecretKeySpec(grantKey, "HmacSHA256"))
                return mac.doFinal(bytes.copyOf(13)).copyOf(16)
            } finally { grantKey.fill(0) }
        }
    }
}
