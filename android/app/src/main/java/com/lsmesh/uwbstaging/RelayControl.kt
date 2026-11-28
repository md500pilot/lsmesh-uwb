package com.lsmesh.uwbstaging

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Phone-only payload protection. Board queues carry fixed-size opaque fragments. */
internal class RelayControl(private val key: SecretKey, private val controller: Boolean) {
    enum class Type(val fromController: Boolean) {
        HELLO(true), CHALLENGE(false), CONFIG(true), READY(false), STOP(true), STOPPED(false), POSE(true), KEEPALIVE(true),
        PEER_REFERENCE(false), RESPONDER_KEEPALIVE(false), RECOVER(false), COMPACT_CONFIG(true), PREPARE_CONFIG(true), PREPARED(false), COMMIT(true)
    }

    data class Message(val type: Type, val payload: ByteArray)

    private val random = SecureRandom()
    private var incoming: Assembly? = null

    fun token(): ByteArray = ByteArray(TOKEN_SIZE).also(random::nextBytes)

    fun encode(type: Type, payload: ByteArray): List<ByteArray> {
        require(type.fromController == controller && payload.size <= MAX_PAYLOAD)
        val nonce = ByteArray(12).also(random::nextBytes)
        val header = byteArrayOf(type.ordinal.toByte(), payload.size.toByte())
        val encrypted = cipher(Cipher.ENCRYPT_MODE, nonce, header).doFinal(payload)
        val wire = header + nonce + encrypted
        val id = random.nextInt(65_536)
        val count = (wire.size + CHUNK - 1) / CHUNK
        return List(count) { index ->
            val start = index * CHUNK
            ByteArray(PACKET_SIZE).also {
                it[0] = MARKER
                it[1] = (id ushr 8).toByte()
                it[2] = id.toByte()
                it[3] = index.toByte()
                it[4] = count.toByte()
                wire.copyInto(it, HEADER, start, minOf(start + CHUNK, wire.size))
            }
        }
    }

    fun offer(packet: ByteArray): Message? {
        if (packet.size != PACKET_SIZE || packet[0] != MARKER) return null
        val id = (packet[1].toInt() and 255) * 256 + (packet[2].toInt() and 255)
        val index = packet[3].toInt()
        val count = packet[4].toInt()
        if (count !in 2..6 || index !in 0 until count) return null
        if (incoming?.id != id && (incoming == null || index == 0)) incoming = Assembly(id, count)
        val assembly = incoming ?: return null
        if (id != assembly.id || count != assembly.count || assembly.received[index]) return null
        packet.copyInto(assembly.bytes, index * CHUNK, HEADER)
        assembly.received[index] = true
        if (!assembly.received.all { it }) return null
        incoming = null
        return open(assembly.bytes, count)
    }

    private fun open(wire: ByteArray, fragments: Int): Message? {
        val type = Type.entries.getOrNull(wire[0].toInt()) ?: return null
        val size = wire[1].toInt() and 255
        if (type.fromController == controller || size > MAX_PAYLOAD ||
            (30 + size + CHUNK - 1) / CHUNK != fragments) return null
        return try {
            val plaintext = cipher(Cipher.DECRYPT_MODE, wire.copyOfRange(2, 14), wire.copyOfRange(0, 2))
                .doFinal(wire, 14, size + 16)
            Message(type, plaintext)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun cipher(mode: Int, nonce: ByteArray, header: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD("LSMESH-V2-22-26-UWB-1".encodeToByteArray())
            updateAAD(header)
        }

    private class Assembly(val id: Int, val count: Int) {
        val bytes = ByteArray(count * CHUNK)
        val received = BooleanArray(count)
    }

    companion object {
        const val TOKEN_SIZE = 12
        const val PACKET_SIZE = 29
        private const val MAX_PAYLOAD = 114
        private const val MARKER: Byte = 0x71
        private const val HEADER = 5
        private const val CHUNK = PACKET_SIZE - HEADER
        val WRITE: UUID = UUID.fromString("4b4100e3-5253-4849-454c-440000000000")
        val NOTIFY: UUID = UUID.fromString("4b4100e4-5253-4849-454c-440000000000")
    }
}
