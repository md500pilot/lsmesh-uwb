package com.lsmesh.uwbstaging

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One signed lease for the ordered controller plan, carried without per-turn mesh traffic. */
internal data class MeshScheduleBeacon(
    val generation: Int, val epoch: Int, val frame: Int, val deltaMs: Int, val leaseFrames: Int
) {
    init {
        require(generation > 0 && epoch in 0..255 && frame in 0..255 &&
            deltaMs in 0..649 && leaseFrames in 1..8)
    }

    val controllers get() = CONTROLLERS

    fun encode(key: ByteArray): ByteArray {
        val packet = ByteBuffer.allocate(29)
            .put(MARKER).put(1).put(26).put(epoch.toByte()).put(frame.toByte())
            .putShort(deltaMs.toShort()).putInt(generation).put(1).put(leaseFrames.toByte()).array()
        tag(packet, key).copyInto(packet, 13)
        return packet
    }

    companion object {
        const val MARKER: Byte = 0x77
        private val CONTROLLERS = listOf(26, 22, 6)

        fun decode(packet: ByteArray, key: ByteArray): MeshScheduleBeacon? {
            if (packet.size != 29 || packet[0] != MARKER || packet[1] != 1.toByte() ||
                packet[2] != 26.toByte() || packet[11] != 1.toByte() ||
                !MessageDigest.isEqual(packet.copyOfRange(13, 29), tag(packet, key))) return null
            val reader = ByteBuffer.wrap(packet)
            return runCatching {
                MeshScheduleBeacon(reader.getInt(7), packet[3].toInt() and 255,
                    packet[4].toInt() and 255, reader.getShort(5).toInt(), packet[12].toInt())
            }.getOrNull()
        }

        // Legacy benches route addressed 0x76 packets. The high bit in the
        // delta field makes this distinct from their start grants and checkpoints.
        fun decodeAddressed(packet: ByteArray, target: Int, key: ByteArray): MeshScheduleBeacon? {
            if (packet.size != 29 || packet[0] != MeshStartGrant.MARKER || packet[1] != 1.toByte() ||
                packet[2] != 26.toByte() || packet[3] != target.toByte() ||
                target !in listOf(6, 22) || packet[12] != 0.toByte() ||
                !MessageDigest.isEqual(packet.copyOfRange(13, 29),
                    tag(packet, key, "LSMESH schedule beacon fanout v1"))) return null
            val reader = ByteBuffer.wrap(packet)
            val options = reader.getShort(6).toInt() and 65535
            if (options and 0xe000 != 0x4000) return null
            return runCatching {
                MeshScheduleBeacon(reader.getInt(8), packet[4].toInt() and 255,
                    packet[5].toInt() and 255, options and 1023, ((options shr 10) and 7) + 1)
            }.getOrNull()
        }

        private fun tag(packet: ByteArray, key: ByteArray, context: String = "LSMESH schedule beacon v1"): ByteArray {
            require(key.size >= 16)
            return Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                update(context.encodeToByteArray())
                doFinal(packet.copyOf(13)).copyOf(16)
            }
        }
    }
}

/** Caller supplies a durable generation floor and persists higher accepted generations. */
internal class MeshScheduleLease(private var generationFloor: Int = 0) {
    private var schedule: MeshScheduleBeacon? = null
    private var activationNs: Long? = null
    private var lastClock: MeshRangingClock? = null
    val pendingOrActive get() = schedule != null

    fun accept(beacon: MeshScheduleBeacon, clock: MeshRangingClock): Boolean {
        val lead = (beacon.frame - clock.frame) and 255
        // Do not switch generation during a live lease or accept a late copy.
        if (schedule != null || beacon.generation <= generationFloor ||
            beacon.epoch != clock.epoch || lead !in 2..32) return false
        generationFloor = beacon.generation
        schedule = beacon
        lastClock = clock
        return true
    }

    fun observe(clock: MeshRangingClock) {
        val beacon = schedule ?: return
        val previous = lastClock ?: return
        if (clock.arrivalNs <= previous.arrivalNs) return
        val step = (clock.frame - previous.frame) and 255
        if (clock.node != previous.node || clock.epoch != beacon.epoch || step !in 0..3) {
            clear()
            return
        }
        if (step == 0) return
        lastClock = clock
        if (((beacon.frame - clock.frame) and 255) == 1 && activationNs == null) {
            activationNs = clock.nextFrameTargetNs(beacon.deltaMs)
        }
        val age = (clock.frame - beacon.frame) and 255
        if (age in beacon.leaseFrames..127 || (age < beacon.leaseFrames && activationNs == null)) clear()
    }

    fun activeAt(nowNs: Long): MeshScheduleBeacon? {
        val beacon = schedule ?: return null
        val reference = lastClock ?: return null
        // If the clock disappears, cap the permission with a conservative local deadline.
        val activation = activationNs
        val freshnessNs = (2_000L * reference.periodUs + 250_000_000L)
            .coerceIn(1_500_000_000L, 3_500_000_000L)
        if (nowNs < reference.arrivalNs || nowNs - reference.arrivalNs > freshnessNs ||
            (activation != null && nowNs - activation >= beacon.leaseFrames * 650_000_000L)) {
            clear()
            return null
        }
        return if (activation != null && nowNs >= activation) beacon else null
    }

    private fun clear() {
        schedule = null
        activationNs = null
        lastClock = null
    }
}
