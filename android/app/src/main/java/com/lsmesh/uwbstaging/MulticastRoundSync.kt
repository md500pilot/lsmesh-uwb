package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Sparse observed-round checkpoints, carried by the existing addressed mesh route. */
internal class MulticastRoundSync(private val sessionId: Int, key: ByteArray) {
    private val signingKey = SecretKeySpec(mac(key, "LSMESH multicast observed rounds v1".encodeToByteArray()), "HmacSHA256")
    private val samples = ArrayDeque<Long>()
    var observed = 0
        private set
    private var lastAccepted = 0
    private var candidate: Match? = null

    data class Match(val round: Int, val localIndex: Int, val measurementNs: Long)

    fun observe(timestampNs: Long): Boolean {
        if (timestampNs <= (samples.lastOrNull() ?: 0L)) return false
        if (samples.size == 128) samples.removeFirst()
        samples.addLast(timestampNs)
        observed++
        return true
    }

    fun checkpoint(target: Int): ByteArray? {
        if (observed !in 9..65535 || target !in setOf(6, 22)) return null
        val fingerprint = fingerprint(samples.size - 1)
        val bytes = ByteBuffer.allocate(RelayControl.PACKET_SIZE)
            .put(MeshStartGrant.MARKER).put(1).put(26).put(target.toByte())
            .putShort(observed.toShort()).putShort((0x8000 or fingerprint).toShort())
            .putInt(sessionId).put(0).array()
        tag(bytes).copyInto(bytes, 13)
        return bytes
    }

    fun receive(packet: ByteArray, node: Int, nowNs: Long): Match? {
        if (node !in setOf(6, 22) || packet.size != RelayControl.PACKET_SIZE ||
            packet[0] != MeshStartGrant.MARKER || packet[1] != 1.toByte() ||
            packet[2] != 26.toByte() || packet[3] != node.toByte() || packet[12] != 0.toByte()) return null
        val body = ByteBuffer.wrap(packet)
        val round = body.getShort(4).toInt() and 65535
        val signature = body.getShort(6).toInt() and 65535
        if (round < 9 || round <= lastAccepted || signature < 0x8000 || body.getInt(8) != sessionId ||
            !MessageDigest.isEqual(tag(packet), packet.copyOfRange(13, 29))) return null
        val matches = (8 until samples.size).filter {
            nowNs - samples[it] in 0L..9_000_000_000L && fingerprint(it) == (signature and 0x7fff)
        }
        val index = matches.singleOrNull() ?: return null
        val match = Match(round, observed - samples.size + index + 1, samples[index])
        val previous = candidate
        if (previous != null && (round <= previous.round || match.localIndex <= previous.localIndex)) return null
        candidate = match
        if (previous == null || match.localIndex - previous.localIndex > round - previous.round) return null
        lastAccepted = round
        return match
    }

    private fun fingerprint(index: Int): Int {
        var hash = 1
        for (i in index - 7..index) {
            val gap = (samples[i] - samples[i - 1] + 20_000_000L) / 40_000_000L
            hash = (hash xor gap.toInt()) * 16_777_619
        }
        return (hash xor (hash ushr 16)) and 0x7fff
    }

    private fun tag(bytes: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(signingKey)
        doFinal(bytes.copyOf(13)).copyOf(16)
    }

    private fun mac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }
}
