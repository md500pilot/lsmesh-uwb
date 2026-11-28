package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Shorter controller setup message for the narrow gateway control queue. */
internal object CompactRelayConfig {
    private const val PREFIX = 12
    private const val SIZE = PREFIX + 24

    fun encode(context: ByteArray, code: String): ByteArray {
        val parts = code.split('/')
        require(parts.size == 6 && parts[0] == "C")
        val address = parts[1].replace(":", "").bytes()
        val key = parts[5].bytes()
        require(address.size == 2 && key.size == 16)
        return ByteBuffer.allocate(SIZE).put(prefix(context)).put(address)
            .put(parts[2].toInt().toByte()).put(parts[3].toInt().toByte())
            .putInt(parts[4].toInt()).put(key).array()
    }

    fun decode(context: ByteArray, payload: ByteArray): ByteArray? {
        if (payload.size != SIZE ||
            !MessageDigest.isEqual(payload.copyOf(PREFIX), prefix(context))) return null
        val reader = ByteBuffer.wrap(payload)
        reader.position(PREFIX)
        val address = "%02x:%02x".format(reader.get().toInt() and 255, reader.get().toInt() and 255)
        val channel = reader.get().toInt() and 255
        val preamble = reader.get().toInt() and 255
        val id = reader.int
        val key = ByteArray(16)
        reader.get(key)
        return "C/$address/$channel/$preamble/$id/${key.joinToString("") { "%02x".format(it.toInt() and 255) }}".encodeToByteArray()
    }

    fun commitToken(context: ByteArray): ByteArray =
        prefix("LSMESH preflight commit".encodeToByteArray() + context)

    private fun prefix(context: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(context).copyOf(PREFIX)

    private fun String.bytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
