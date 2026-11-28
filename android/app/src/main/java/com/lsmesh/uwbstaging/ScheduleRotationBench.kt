package com.lsmesh.uwbstaging

import android.os.SystemClock
import android.util.Log
import androidx.core.uwb.RangingParameters
import androidx.core.uwb.RangingResult
import androidx.core.uwb.UwbClientSessionScope
import androidx.core.uwb.UwbComplexChannel
import androidx.core.uwb.UwbDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import java.io.File

/** Debug bench only. ADB provisions once through app-private storage; turns run inside Android. */
internal class ScheduleRotationBench(
    private val root: File,
    private val node: Int,
    private val scope: CoroutineScope,
    private val clock: () -> MeshRangingClock?,
    private val create: suspend (String) -> Pair<UwbClientSessionScope, String>,
    private val render: (String) -> Unit,
    private val send: suspend (ByteArray) -> Unit,
    private val showRunning: (Boolean) -> Unit,
    private val prepareDemo: suspend (controller: Boolean) -> String,
    private val armDemo: (String, Boolean, Boolean) -> Unit,
    private val startDemo: () -> Unit,
    private val stopDemo: suspend () -> Unit,
    private val publishRanges: suspend (Long, Int, Boolean, List<RangeSnapshot>) -> Unit
) {
    private var order = listOf(26, 22, 6)
    private var standby = emptyList<UwbClientSessionScope>()
    private var turns: List<PreloadedMulticastRotation.Turn> = emptyList()
    private var key: ByteArray? = null
    private data class DualScope(val role: String, val scope: UwbClientSessionScope)
    private val dualScopes = mutableMapOf<Int, DualScope>()
    private val dualJobs = mutableMapOf<Int, Job>()
    private val dualReadings = mutableMapOf<Int, RangeSnapshot>()
    private var dualPublishedAt = 0L
    private var lease = MeshScheduleLease()
    private var armed = false
    private var running: Job? = null
    private var preparedAtNs = 0L
    private data class PeerReading(val meters: Float, val receivedNs: Long, val samples: Int,
                                   val measurementNs: Long, val aoa: org.json.JSONObject?)
    data class RangeSnapshot(val name: String, val meters: Float, val samples: Int, val receivedMs: Long,
                             val measurementNs: Long = 0L, val aoa: org.json.JSONObject? = null)

    fun poll() = scope.launch {
        root.mkdirs()
        while (true) {
            delay(50)
            try {
                val command = File(root, "command")
                if (command.isFile) {
                    val lines = command.readLines()
                    if (command.delete()) handle(lines)
                }
                if (running == null && preparedAtNs != 0L &&
                    SystemClock.elapsedRealtimeNanos() - preparedAtNs >= 120_000_000_000L) {
                    stop()
                }
                if (armed) {
                    val now = SystemClock.elapsedRealtimeNanos()
                    clock()?.let(lease::observe)
                    val plan = lease.activeAt(now)
                    if (plan != null && running == null) {
                        armed = false
                        showRunning(true)
                        running = scope.launch {
                            val readings = mutableMapOf<Int, PeerReading>()
                            var activeController: Int? = null
                            fun show() {
                                val now = SystemClock.elapsedRealtimeNanos()
                                val heading = activeController?.let { "Controller ${name(it)}" }
                                    ?: "Schedule active · waiting for initial ranges"
                                val peers = order.filter { it != node }.joinToString("\n") { peer ->
                                    val reading = readings[peer]
                                    if (reading == null) "${name(peer)} · waiting"
                                    else {
                                        val age = (now - reading.receivedNs) / 1_000_000_000.0
                                        val distance = "%.2f m · %.1f s old".format(java.util.Locale.US, reading.meters, age)
                                        "${name(peer)} · $distance${if (age >= 2.0) " · stale" else ""}"
                                    }
                                }
                                render("$heading\n$peers")
                            }
                            show()
                            val refresh = launch {
                                while (true) {
                                    delay(250)
                                    show()
                                    if (node == 26 || node == 22) {
                                        val now = SystemClock.elapsedRealtimeNanos()
                                        publishRanges(now, plan.generation, order.size == 2, readings.mapNotNull { (peer, reading) ->
                                            if (now - reading.receivedNs > 2_000_000_000L) null
                                            else RangeSnapshot(name(peer), reading.meters, reading.samples,
                                                reading.receivedNs / 1_000_000, reading.measurementNs, reading.aoa)
                                        })
                                    }
                                }
                            }
                            val runner = PreloadedMulticastRotation(node, order, turns, ::leaseActive) { id, peer, meters, ns, received, aoa ->
                                readings[peer] = PeerReading(meters, received,
                                    (readings[peer]?.samples ?: 0) + 1, if (ns in 1..received) ns else received, aoa)
                                show()
                                Log.i(TAG, "READ node=$node controller=$id peer=$peer native_ns=$ns")
                            }
                            try {
                                val success = runner.run(1800) { controller ->
                                    activeController = controller
                                    show()
                                    Log.i(TAG, "TURN_READY node=$node controller=$controller")
                                }
                                Log.i(TAG, "DONE node=$node success=$success")
                            } finally {
                                refresh.cancel()
                                render("Schedule stopped")
                                clearPreparation()
                                running = null
                                showRunning(false)
                            }
                        }
                    }
                    if (armed && !lease.pendingOrActive) {
                        armed = false
                        clearPreparation()
                        showRunning(false)
                        Log.i(TAG, "LEASE_DROPPED node=$node cause=clock_or_expiry")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "SETUP_REJECTED node=$node error=${e.javaClass.simpleName}")
            }
        }
    }

    fun stop(): Boolean {
        if (!armed && running == null) {
            clearPreparation()
            return false
        }
        armed = false
        running?.cancel()
        if (running == null) {
            clearPreparation()
            render("Schedule stopped")
            showRunning(false)
        }
        return true
    }

    private fun clearPreparation() {
        turns = emptyList()
        standby = emptyList()
        key?.fill(0)
        key = null
        preparedAtNs = 0L
        File(root, "addresses").delete()
    }

    fun offer(packet: ByteArray) {
        if (order.size != 3) return
        val secret = key ?: return
        val reference = clock() ?: return
        val plan = MeshScheduleBeacon.decode(packet, secret)
            ?: MeshScheduleBeacon.decodeAddressed(packet, node, secret) ?: return
        lease.observe(reference)
        lease.activeAt(SystemClock.elapsedRealtimeNanos())
        if (turns.isEmpty() || running != null || !lease.accept(plan, reference)) return
        armed = true
        showRunning(true)
        val route = if (packet[0] == MeshScheduleBeacon.MARKER) "native" else "mesh-addressed"
        Log.i(TAG, "BEACON node=$node generation=${plan.generation} epoch=${plan.epoch} frame=${plan.frame} route=$route")
    }

    private fun leaseActive(): Boolean {
        clock()?.let(lease::observe)
        return lease.activeAt(SystemClock.elapsedRealtimeNanos()) != null
    }

    private suspend fun handle(lines: List<String>) {
        when (lines.firstOrNull()) {
            "dual-prepare" -> {
                val slot = lines[1].toInt()
                val role = lines[2]
                require(slot in 0..2 && role in listOf("controller", "responder"))
                check(dualJobs[slot]?.isActive != true)
                val started = SystemClock.elapsedRealtimeNanos()
                val (session, code) = create(role)
                dualScopes[slot] = DualScope(role, session)
                File(root, "dual-$slot").writeText(code)
                Log.i("LSMeshDual", "prepared node=$node slot=$slot role=$role ns=${SystemClock.elapsedRealtimeNanos() - started}")
            }
            "dual-start" -> {
                val slot = lines[1].toInt()
                val prepared = checkNotNull(dualScopes.remove(slot))
                val controller = lines[2].split('/')
                require(controller.size == 6 && controller[0] == "C")
                val peer = lines[3].toInt()
                val address = lines[4].replace(":", "")
                val sessionId = controller[4].toInt()
                val config = RangingParameters(RangingParameters.CONFIG_PROVISIONED_UNICAST_DS_TWR,
                    sessionId, 0, hex(controller[5]), null,
                    if (prepared.role == "controller") null
                    else UwbComplexChannel(controller[2].toInt(), controller[3].toInt()),
                    listOf(UwbDevice.createForAddress(hex(address))),
                    RangingParameters.RANGING_UPDATE_RATE_FREQUENT,
                    slotDurationMillis = RangingParameters.RANGING_SLOT_DURATION_2_MILLIS)
                File(root, "dual-$slot").delete()
                dualJobs[slot] = scope.launch {
                    val start = SystemClock.elapsedRealtimeNanos()
                    Log.i("LSMeshDual", "start node=$node slot=$slot peer=$peer sid=$sessionId role=${prepared.role} ns=$start")
                    try {
                        prepared.scope.prepareSession(config).collect { result ->
                            val callback = SystemClock.elapsedRealtimeNanos()
                            when (result) {
                                is RangingResult.RangingResultPosition -> {
                                    val meters = result.position.distance?.value
                                    if (meters != null && meters.isFinite() && meters in 0f..<655f) {
                                        Log.i("LSMeshDual", "range node=$node slot=$slot peer=$peer sid=$sessionId " +
                                            "measurement=${result.position.elapsedRealtimeNanos} callback=$callback m=$meters")
                                        dualReadings[slot] = RangeSnapshot(name(peer), meters,
                                            (dualReadings[slot]?.samples ?: 0) + 1, callback / 1_000_000,
                                            result.position.elapsedRealtimeNanos)
                                        if (callback - dualPublishedAt >= 250_000_000L) {
                                            dualPublishedAt = callback
                                            publishRanges(callback, 0, false, dualReadings.toSortedMap().values.filter {
                                                callback / 1_000_000 - it.receivedMs <= 2000
                                            })
                                        }
                                    }
                                }
                                is RangingResult.RangingResultFailure ->
                                    Log.i("LSMeshDual", "failure node=$node slot=$slot peer=$peer sid=$sessionId reason=${result.reason}")
                                is RangingResult.RangingResultPeerDisconnected ->
                                    Log.i("LSMeshDual", "disconnected node=$node slot=$slot peer=$peer sid=$sessionId reason=${result.reason}")
                                else -> Unit
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.i("LSMeshDual", "error node=$node slot=$slot peer=$peer sid=$sessionId type=${e.javaClass.simpleName}")
                    } finally {
                        dualReadings.remove(slot)
                        Log.i("LSMeshDual", "closed node=$node slot=$slot sid=$sessionId ns=${SystemClock.elapsedRealtimeNanos()}")
                    }
                }
            }
            "dual-stop" -> {
                val slot = lines[1].toInt()
                dualJobs.remove(slot)?.cancelAndJoin()
                dualScopes.remove(slot)
                File(root, "dual-$slot").delete()
            }
            "demo-prepare", "pair-demo-prepare", "demo-prepare-controller", "demo-prepare-responder" -> {
                check(running == null && !armed)
                clearPreparation()
                val pair = lines.first() == "pair-demo-prepare"
                check(!pair || node in listOf(6, 22))
                val controller = when (lines.first()) {
                    "demo-prepare-controller" -> true
                    "demo-prepare-responder" -> false
                    else -> if (pair) node == 22 else node == 26
                }
                File(root, "addresses").writeText(prepareDemo(controller))
                Log.i("LSMeshTiming", "bench prepared role=${if (controller) "controller" else "responder"}")
            }
            "demo-arm", "pair-demo-arm", "demo-arm-once" -> {
                check(running == null && !armed)
                File(root, "addresses").delete()
                armDemo(lines[1], lines.first() == "pair-demo-arm", lines.first() == "demo-arm-once")
            }
            "demo-start" -> startDemo()
            "demo-stop" -> stopDemo()
            "prepare", "prepare-pair" -> {
                check(running == null && !armed)
                val cycles = lines[1].toInt()
                require(cycles in 1..3)
                order = if (lines.first() == "prepare-pair") listOf(22, 6) else listOf(26, 22, 6)
                require(node in order)
                val local = List(cycles * order.size) { index ->
                    create(if (node == order[index % order.size]) "controller" else "responder")
                }
                standby = local.map { it.first }
                preparedAtNs = SystemClock.elapsedRealtimeNanos()
                File(root, "addresses").writeText(local.joinToString("\n") { it.second })
                Log.i(TAG, "PRELOADED node=$node scopes=${standby.size}")
            }
            "configure" -> {
                check(running == null && !armed)
                require(standby.size == lines.size - 2)
                key?.fill(0)
                key = hex(lines[1])
                turns = lines.drop(2).mapIndexed { index, line ->
                    val (id, channel, preamble, sts, remote) = line.split('|')
                    val controller = order[index % order.size]
                    val peers = remote.split(',').map { it.split('@') }
                    PreloadedMulticastRotation.Turn(controller, standby[index],
                        RangingParameters(if (order.size == 2) RangingParameters.CONFIG_PROVISIONED_UNICAST_DS_TWR
                            else RangingParameters.CONFIG_PROVISIONED_MULTICAST_DS_TWR,
                            id.toInt(), 0, hex(sts), null,
                            if (node == controller) null else UwbComplexChannel(channel.toInt(), preamble.toInt()),
                            peers.map { UwbDevice.createForAddress(hex(it[1].replace(":", ""))) },
                            RangingParameters.RANGING_UPDATE_RATE_FREQUENT, slotDurationMillis = if (order.size == 2) 2L else 1L),
                        peers.map { it[0].toInt() })
                }
                Log.i(TAG, "CONFIGURED node=$node turns=${turns.size}")
            }
            "local-beacon" -> offer(hex(lines[1]))
            "local-pair-start" -> {
                check(order == listOf(22, 6) && !armed && running == null && turns.isNotEmpty())
                val reference = checkNotNull(clock())
                val command = lines[1].split(',')
                val plan = MeshScheduleBeacon(command[0].toInt(), command[1].toInt(), command[2].toInt(), 0, 8)
                lease.activeAt(SystemClock.elapsedRealtimeNanos())
                check(lease.accept(plan, reference))
                armed = true
                showRunning(true)
                Log.i(TAG, "PAIR_SCHEDULE node=$node generation=${plan.generation} frame=${plan.frame} route=ADB")
            }
            "broadcast" -> {
                check(node == 26)
                val packet = hex(lines[1])
                send(packet)
            }
        }
    }

    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun name(id: Int) = when (id) {
        26 -> "Galaxy S26 Ultra"
        22 -> "Galaxy S22 Ultra"
        21 -> "Galaxy S21 Ultra"
        else -> "Galaxy Z Fold3"
    }

    companion object { const val TAG = "LSMESHSchedule" }
}
