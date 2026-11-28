package com.lsmesh.uwbstaging

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.core.uwb.RangingParameters
import androidx.core.uwb.RangingResult
import androidx.core.uwb.UwbClientSessionScope

/** The session scopes and provisioned peer parameters are loaded before a lease activates. */
internal class PreloadedMulticastRotation(
    private val node: Int,
    private val order: List<Int>,
    private val scopeTurns: List<Turn>,
    private val sessionActive: () -> Boolean,
    private val onReading: (controller: Int, peer: Int, meters: Float, nativeNs: Long, receivedNs: Long, aoa: org.json.JSONObject?) -> Unit
) {
    data class Turn(
        val controller: Int,
        val scope: UwbClientSessionScope,
        val parameters: RangingParameters,
        val peerIdsInParameterOrder: List<Int>
    )

    init {
        val peers = order.toSet()
        val profile = if (order.size == 2) RangingParameters.CONFIG_PROVISIONED_UNICAST_DS_TWR
            else RangingParameters.CONFIG_PROVISIONED_MULTICAST_DS_TWR
        require(node in peers && scopeTurns.isNotEmpty() && scopeTurns.size % order.size == 0)
        require(scopeTurns.map { it.parameters.sessionId }.toSet().size == scopeTurns.size)
        scopeTurns.forEachIndexed { index, turn ->
            require(turn.controller == order[index % order.size])
            require(turn.parameters.uwbConfigType == profile)
            require(turn.parameters.peerDevices.size == turn.peerIdsInParameterOrder.size)
            val expected = if (node == turn.controller) peers - node else setOf(turn.controller)
            require(turn.peerIdsInParameterOrder.toSet() == expected &&
                turn.peerIdsInParameterOrder.size == expected.size)
        }
    }

    /** Advance on valid local readings. A timeout aborts the lease instead of skipping a role. */
    suspend fun run(turnTimeoutMs: Long, onReady: (controller: Int) -> Unit): Boolean = coroutineScope {
        require(turnTimeoutMs > 0)
        var current: Job? = null
        val owner = coroutineContext[Job]!!
        val watchdog = launch {
            while (sessionActive()) delay(25)
            owner.cancel(CancellationException("Schedule lease expired"))
        }
        try {
            for (turn in scopeTurns) {
                if (!sessionActive()) return@coroutineScope false
                val ready = CompletableDeferred<Boolean>()
                val heard = mutableSetOf<Int>()
                val incoming = launch {
                    try {
                        val capabilities = turn.scope.rangingCapabilities
                        turn.scope.prepareSession(turn.parameters).collect { result ->
                            when (result) {
                                is RangingResult.RangingResultPosition -> {
                                    val index = turn.parameters.peerDevices.indexOfFirst {
                                        it.address.address.contentEquals(result.device.address.address)
                                    }
                                    val peer = turn.peerIdsInParameterOrder.getOrNull(index) ?: return@collect
                                    val meters = result.position.distance?.value ?: return@collect
                                    if (!sessionActive() || !meters.isFinite() || meters !in 0f..<655f) return@collect
                                    val received = android.os.SystemClock.elapsedRealtimeNanos()
                                    val aoa = result.position.antennaAngles(capabilities, turn.parameters.isAoaDisabled, received)
                                    onReading(turn.controller, peer, meters, result.position.elapsedRealtimeNanos, received, aoa)
                                    heard.add(peer)
                                    if (heard.size == turn.peerIdsInParameterOrder.size) ready.complete(true)
                                }
                                is RangingResult.RangingResultFailure -> {
                                    android.util.Log.i(ScheduleRotationBench.TAG,
                                        "TURN_FAILURE node=$node controller=${turn.controller} reason=${result.reason}")
                                    ready.complete(false)
                                    throw CancellationException("UWB ended")
                                }
                                is RangingResult.RangingResultPeerDisconnected -> {
                                    android.util.Log.i(ScheduleRotationBench.TAG,
                                        "PEER_DISCONNECTED node=$node controller=${turn.controller} reason=${result.reason}")
                                    if (turn.peerIdsInParameterOrder.size == 1) {
                                        ready.complete(false)
                                        throw CancellationException("UWB peer disconnected")
                                    }
                                }
                                else -> Unit
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        ready.complete(false)
                    } finally {
                        ready.complete(false)
                    }
                }
                if (withTimeoutOrNull(turnTimeoutMs) { ready.await() } != true || !sessionActive()) {
                    incoming.cancel()
                    return@coroutineScope false
                }
                current?.cancelAndJoin()
                current = incoming
                onReady(turn.controller)
            }
            true
        } finally {
            watchdog.cancel()
            current?.cancel()
        }
    }
}
