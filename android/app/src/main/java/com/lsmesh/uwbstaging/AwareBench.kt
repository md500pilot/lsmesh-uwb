package com.lsmesh.uwbstaging

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class AwareBench(private val context: Context, private val status: (String) -> Unit,
                          private val mesh: BenchMesh? = null) {
    data class Range(val peer: Int, val millimeters: Int, val measurementNs: Long)
    data class MappedTime(val keeper: Int, val localNs: Long, val keeperNs: Long, val uncertaintyNs: Long)
    private data class ClockSample(val delta: Long, val uncertainty: Long, val observed: Long)
    class BenchMesh(val node: Int, key: ByteArray,
                    val battery: () -> Int,
                    val ranges: () -> List<Range>,
                    val received: (Int, Range, MappedTime?) -> Unit) {
        private val secret = SecretKeySpec(key, "AES")
        private val random = SecureRandom()
        fun challenge() = random.nextLong()
        fun seal(type: Int, nonce: Long, range: Range? = null, keeper: Int = 0, receivedNs: Long = 0): ByteArray {
            val iv = ByteArray(12).also(random::nextBytes)
            val clear = ByteBuffer.allocate(41).put(type.toByte()).put(node.toByte()).putLong(nonce)
                .put((range?.peer ?: 0).toByte()).putInt(range?.millimeters ?: 0)
                .put(battery().coerceIn(0, 100).toByte()).put(keeper.toByte())
                .putLong(range?.measurementNs ?: 0).putLong(receivedNs)
                .putLong(SystemClock.elapsedRealtimeNanos()).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, iv))
            return iv + cipher.doFinal(clear)
        }
        fun open(message: ByteArray): ByteBuffer? {
            if (message.size != 69) return null
            return runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, message.copyOf(12)))
                ByteBuffer.wrap(cipher.doFinal(message, 12, message.size - 12))
            }.getOrNull()
        }
    }

    private var session: WifiAwareSession? = null
    private var closed = false
    private val election = mesh?.let { HandsetElection(it.node) }
    private var lastKeeper: Int? = null
    private val clocks = mutableMapOf<Int, ClockSample>()
    private val handler = Handler(Looper.getMainLooper())
    private val peers = LinkedHashMap<PeerHandle, Pair<Long, Long>>()
    private var subscriber: SubscribeDiscoverySession? = null
    private var messageId = 0
    private val poll = object : Runnable {
        override fun run() {
            val identity = mesh ?: return
            val link = subscriber ?: return
            val keeper = election?.update(SystemClock.elapsedRealtime(), identity.battery())
            if (keeper != lastKeeper) {
                lastKeeper = keeper
                android.util.Log.i("LSMeshAware", "Election node=${identity.node} keeper=${keeper ?: 0}")
            }
            for (peer in peers.keys.toList()) {
                val nonce = identity.challenge()
                peers[peer] = nonce to SystemClock.elapsedRealtimeNanos()
                link.sendMessage(peer, ++messageId, identity.seal(1, nonce))
            }
            if (!closed) handler.postDelayed(this, 1500)
        }
    }
    private val knownNodes = setOf(6, 21, 22, 26)

    @SuppressLint("MissingPermission")
    fun start() {
        val manager = context.getSystemService(WifiAwareManager::class.java)
        if (manager?.isAvailable != true) {
            status("Wi-Fi Aware is unavailable")
            return
        }
        manager.attach(object : AttachCallback() {
            override fun onAttachFailed() {
                if (!closed) status("Wi-Fi Aware could not start")
            }

            override fun onAttached(attached: WifiAwareSession) {
                if (closed) {
                    attached.close()
                    return
                }
                session = attached
                status("Wi-Fi Aware active · looking for phones")
                val service = if (mesh == null) "lsmesh-bench" else "lsmesh-fusion-range-v4"
                attached.publish(PublishConfig.Builder().setServiceName(service).build(),
                    object : DiscoverySessionCallback() {
                        private var publisher: PublishDiscoverySession? = null
                        private val lastTarget = mutableMapOf<Int, Int>()
                        override fun onPublishStarted(discovery: PublishDiscoverySession) {
                            publisher = discovery
                        }
                        override fun onMessageReceived(peer: PeerHandle, message: ByteArray) {
                            val arrive = SystemClock.elapsedRealtimeNanos()
                            if (closed) return
                            val identity = mesh
                            if (identity != null) {
                                val packet = identity.open(message) ?: return
                                val type = packet.get().toInt()
                                val source = packet.get().toInt()
                                if (type != 1 || source == identity.node || source !in knownNodes) return
                                val nonce = packet.long
                                val ranges = identity.ranges()
                                val previous = lastTarget[source] ?: 0
                                val range = ranges.firstOrNull { it.peer > previous } ?: ranges.firstOrNull()
                                if (range != null) lastTarget[source] = range.peer
                                publisher?.sendMessage(peer, ++messageId,
                                    identity.seal(2, nonce, range, lastKeeper ?: 0, arrive))
                                return
                            }
                            if (!closed && message.contentEquals(probe)) {
                                publisher?.sendMessage(peer, 1, reply)
                                status("Wi-Fi Aware · received a peer probe")
                            }
                        }
                        override fun onSessionConfigFailed() {
                            if (!closed) status("Wi-Fi Aware advertising failed")
                        }
                    }, null)
                attached.subscribe(SubscribeConfig.Builder().setServiceName(service).build(),
                    object : DiscoverySessionCallback() {
                        override fun onSubscribeStarted(discovery: SubscribeDiscoverySession) {
                            subscriber = discovery
                            if (mesh != null) handler.post(poll)
                        }
                        override fun onServiceDiscovered(peer: PeerHandle, info: ByteArray, filter: List<ByteArray>) {
                            if (closed) return
                            if (mesh == null) subscriber?.sendMessage(peer, 1, probe)
                            else if (peers.size < 12) peers.putIfAbsent(peer, 0L to 0L)
                        }
                        override fun onServiceLost(peer: PeerHandle, reason: Int) {
                            peers.remove(peer)
                        }
                        override fun onMessageReceived(peer: PeerHandle, message: ByteArray) {
                            val arrive = SystemClock.elapsedRealtimeNanos()
                            if (closed) return
                            val identity = mesh
                            if (identity != null) {
                                val pending = peers[peer] ?: return
                                if (arrive - pending.second !in 0..1_500_000_000L) return
                                val packet = identity.open(message) ?: return
                                val type = packet.get().toInt()
                                val source = packet.get().toInt()
                                if (type != 2 || source == identity.node || source !in knownNodes ||
                                    packet.long != pending.first) return
                                peers[peer] = 0L to 0L
                                val target = packet.get().toInt()
                                val mm = packet.int
                                election?.observe(source, packet.get().toInt(), packet.get().toInt(),
                                    SystemClock.elapsedRealtime())
                                val measurement = packet.long
                                val remoteReceived = packet.long
                                val remoteSent = packet.long
                                val lower = pending.second - remoteReceived
                                val upper = arrive - remoteSent
                                if (remoteReceived > 0 && remoteSent >= remoteReceived && upper >= lower) {
                                    val sample = ClockSample(lower + (upper - lower) / 2,
                                        (upper - lower + 1) / 2, arrive)
                                    val old = clocks[source]
                                    if (old == null || arrive - old.observed > 5_000_000_000L ||
                                        sample.uncertainty < old.uncertainty) clocks[source] = sample
                                    if (source == lastKeeper)
                                        android.util.Log.i("LSMeshAware", "Timekeeper clock node=${identity.node} keeper=$source delta_ns=${sample.delta} bound_ns=${sample.uncertainty}")
                                }
                                status("Direct handset Wi-Fi · node $source · timekeeper ${lastKeeper ?: "pending"}")
                                if (target in knownNodes && target != source && mm in 0..654999) {
                                    val mapping = mapTime(identity.node, source, measurement, arrive)
                                    identity.received(source, Range(target, mm, measurement), mapping)
                                    android.util.Log.i("LSMeshAware", "Authenticated range source=$source target=$target mm=$mm measurement_ns=$measurement keeper=${mapping?.keeper ?: 0} bound_ns=${mapping?.uncertaintyNs ?: -1}")
                                }
                                return
                            }
                            if (!closed && message.contentEquals(reply)) {
                                status("Wi-Fi Aware · peer exchange verified")
                                android.util.Log.i("LSMeshAware", "Peer exchange verified")
                            }
                        }
                        override fun onSessionConfigFailed() {
                            if (!closed) status("Wi-Fi Aware discovery failed")
                        }
                    }, null)
            }
        }, null)
    }

    private fun mapTime(self: Int, source: Int, nativeNs: Long, now: Long): MappedTime? {
        if (nativeNs <= 0) return null
        val keeper = lastKeeper ?: return null
        val sourceClock = clocks[source]?.takeIf { now - it.observed in 0..5_000_000_000L } ?: return null
        val keeperClock = if (keeper == self) ClockSample(0, 0, now)
            else clocks[keeper]?.takeIf { now - it.observed in 0..5_000_000_000L } ?: return null
        val local = nativeNs + sourceClock.delta
        val margin = 1_000_000L + (now - sourceClock.observed + now - keeperClock.observed) / 10_000
        val uncertainty = if (keeper == source) sourceClock.uncertainty + margin
            else sourceClock.uncertainty + keeperClock.uncertainty + margin
        if (local - uncertainty > now || now - local > 5_000_000_000L) return null
        return MappedTime(keeper, local, local - keeperClock.delta, uncertainty)
    }

    fun close() {
        closed = true
        handler.removeCallbacks(poll)
        peers.clear()
        session?.close()
        session = null
    }

    private companion object {
        val probe = "lsmesh-probe".toByteArray()
        val reply = "lsmesh-reply".toByteArray()
    }
}
