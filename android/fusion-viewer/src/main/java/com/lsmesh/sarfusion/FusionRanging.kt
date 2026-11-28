package com.lsmesh.sarfusion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.os.SystemClock
import androidx.core.uwb.RangingParameters
import androidx.core.uwb.RangingResult
import androidx.core.uwb.UwbClientSessionScope
import androidx.core.uwb.UwbComplexChannel
import androidx.core.uwb.UwbControllerSessionScope
import androidx.core.uwb.UwbDevice
import androidx.core.uwb.UwbManager
import com.lsmesh.uwbstaging.BondedPairingLink
import com.lsmesh.uwbstaging.PairingWire
import com.lsmesh.uwbstaging.PairingWire.Message
import java.io.IOException
import java.security.SecureRandom
import java.util.function.Consumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Owns the foreground session and the in-process measurements for Fusion. */
@SuppressLint("MissingPermission")
internal class FusionRanging(private val activity: Activity, private val status: Consumer<String>) {
    private data class Reading(val payload: String, val measurementNs: Long)
    private val prefs = activity.getSharedPreferences("fusion_peer", Activity.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val radio by lazy { UwbManager.createInstance(activity) }
    private val bluetooth get() = activity.getSystemService(BluetoothManager::class.java)?.adapter
    private val permissions = arrayOf(Manifest.permission.UWB_RANGING, Manifest.permission.BLUETOOTH_CONNECT)
    private var job: Job? = null
    private var link: BondedPairingLink? = null
    private var afterPermission: (() -> Unit)? = null
    @Volatile private var reading: Reading? = null

    fun active() = job?.isCompleted == false

    fun withStartPermission(setup: Boolean) {
        val action: () -> Unit = if (setup) {
            { choosePeer(startAfterSetup = false) }
        } else {
            { start() }
        }
        if (permissions.all { activity.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            action()
        } else {
            afterPermission = action
            activity.requestPermissions(permissions, REQUEST)
        }
    }

    fun onPermissions() {
        val next = afterPermission
        afterPermission = null
        if (permissions.all { activity.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) next?.invoke()
        else status.accept("Allow nearby devices to start UWB.")
    }

    private fun choosePeer(startAfterSetup: Boolean) {
        val adapter = bluetooth
        if (adapter?.isEnabled != true) {
            showSetupOptions()
            return
        }
        val peers = adapter.bondedDevices.sortedBy { name(it) }
        if (peers.isEmpty()) {
            showSetupOptions()
            return
        }
        AlertDialog.Builder(activity).setTitle("Choose the paired phone")
            .setItems(peers.map(::name).toTypedArray()) { _, index ->
                AlertDialog.Builder(activity).setTitle("Choose this phone’s role")
                    .setItems(arrayOf("Controller", "Responder")) { _, role ->
                        prefs.edit().putString("peer", peers[index].address)
                            .putBoolean("controller", role == 0).apply()
                        if (startAfterSetup) start() else status.accept("Peer saved. Tap Start UWB on both phones.")
                    }.setNegativeButton("Cancel", null).show()
            }.setNeutralButton("Use session codes") { _, _ -> chooseCodeRole() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showSetupOptions() {
        AlertDialog.Builder(activity).setTitle("Connect two Fusion phones")
            .setMessage("Pair in Android Bluetooth settings for repeat starts, or exchange short-lived session codes here.")
            .setPositiveButton("Use session codes") { _, _ -> chooseCodeRole() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun chooseCodeRole() {
        if (active()) return
        AlertDialog.Builder(activity).setTitle("Choose this phone’s role")
            .setItems(arrayOf("Controller", "Responder")) { _, role -> startWithCode(role == 0) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun name(peer: BluetoothDevice) = peer.name?.takeIf { it.isNotBlank() } ?: "Paired phone"

    private fun start() {
        if (active()) return
        val adapter = bluetooth
        if (adapter?.isEnabled != true) {
            showSetupOptions()
            return
        }
        val peer = adapter.bondedDevices.firstOrNull { it.address == prefs.getString("peer", null) }
        if (peer == null) {
            choosePeer(startAfterSetup = true)
            return
        }
        val controller = prefs.getBoolean("controller", true)
        val peerName = name(peer)
        status.accept(if (controller) "Connecting to $peerName" else "Waiting for $peerName")
        job = scope.launch {
            val watchdog = launch {
                delay(45_000)
                link?.close()
            }
            try {
                val session = prepareScope(controller)
                var connection: BondedPairingLink
                var attempts = 0
                while (true) {
                    connection = BondedPairingLink()
                    link = connection
                    try {
                        connection.connect(adapter, peer, controller)
                        break
                    } catch (error: IOException) {
                        connection.close()
                        if (!controller || ++attempts >= 12 || !watchdog.isActive) throw error
                        delay(700)
                    }
                }
                val local = localCode(session)
                val other = if (controller) {
                    connection.send(Message.CONTROLLER, local)
                    connection.receive(Message.RESPONDER).also { connection.receive(Message.READY) }
                } else {
                    connection.receive(Message.CONTROLLER).also { connection.send(Message.RESPONDER, local) }
                }
                val params = parameters(controller, local, other)
                if (!controller) connection.send(Message.READY)
                watchdog.cancel()
                connection.close()
                link = null
                collectRanges(session, params, peerName)
            } catch (error: CancellationException) {
                if (error is kotlinx.coroutines.TimeoutCancellationException) {
                    status.accept("Timed out preparing UWB.")
                } else {
                    throw error
                }
            } catch (error: IOException) {
                status.accept("Could not reach the paired phone. Check that both apps are open with opposite roles.")
            } catch (error: IllegalStateException) {
                status.accept(error.message ?: "UWB setup failed.")
            } catch (error: Exception) {
                status.accept("UWB setup failed. Check the peer and try again.")
            } finally {
                watchdog.cancel()
                link?.close()
                link = null
                reading = null
            }
        }
    }

    private suspend fun prepareScope(controller: Boolean): UwbClientSessionScope {
        check(withTimeout(10_000) { radio.isAvailable() }) { "UWB is unavailable on this phone." }
        val session = withTimeout(10_000) {
            if (controller) radio.controllerSessionScope() else radio.controleeSessionScope()
        }
        check(PROFILE in session.rangingCapabilities.supportedConfigIds) {
            "This phone does not support the provisioned UWB profile."
        }
        return session
    }

    private fun startWithCode(controller: Boolean) {
        if (active()) return
        status.accept("UWB prepared · loading session code")
        job = scope.launch {
            try {
                val session = prepareScope(controller)
                val local = localCode(session)
                val other = withTimeout(120_000) { exchangeCodes(local, controller) } ?: run {
                    status.accept("Session setup canceled")
                    return@launch
                }
                collectRanges(session, parameters(controller, local, other),
                    if (controller) "Responder" else "Controller")
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                status.accept("Session setup timed out. Start again for a new code.")
            } catch (error: CancellationException) {
                throw error
            } catch (error: IllegalArgumentException) {
                status.accept(error.message ?: "Invalid session code.")
            } catch (error: IllegalStateException) {
                status.accept(error.message ?: "UWB setup failed.")
            } catch (_: Exception) {
                status.accept("UWB setup failed. Check the peer and try again.")
            } finally {
                reading = null
            }
        }
    }

    private suspend fun exchangeCodes(local: String, controller: Boolean): String? {
        val answer = CompletableDeferred<String?>()
        val remoteRole = if (controller) "responder" else "controller"
        val fields = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, 0)
        }
        fields.addView(TextView(activity).apply { text = "Give this code to the other phone. Keep it private." })
        fields.addView(TextView(activity).apply {
            text = local
            setTextIsSelectable(true)
        })
        val code = EditText(activity).apply {
            hint = "Enter $remoteRole code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        fields.addView(code)
        val dialog = AlertDialog.Builder(activity).setTitle("Exchange session codes")
            .setView(fields).setPositiveButton("Start UWB", null)
            .setNegativeButton("Cancel") { _, _ -> answer.complete(null) }
            .setOnCancelListener { answer.complete(null) }.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val peer = code.text.toString().trim()
            val role = if (controller) Message.RESPONDER else Message.CONTROLLER
            if (PairingWire.valid(role, peer)) answer.complete(peer)
            else code.error = "Enter the full $remoteRole code."
        }
        return try {
            answer.await()
        } finally {
            dialog.dismiss()
        }
    }

    private suspend fun collectRanges(session: UwbClientSessionScope, params: RangingParameters, peerName: String) {
        status.accept("UWB prepared · waiting for a fresh measurement")
        var count = 0
        session.prepareSession(params).firstOrNull { result ->
            when (result) {
                is RangingResult.RangingResultPosition -> {
                    val position = result.position
                    val stamp = position.elapsedRealtimeNanos
                    val age = SystemClock.elapsedRealtimeNanos() - stamp
                    val meters = position.distance?.value
                    if (meters != null && meters.isFinite() && meters >= 0f &&
                        stamp > 0 && age in 0..FRESH_NS) {
                        val row = JSONObject().put("peer", peerName).put("meters", meters)
                            .put("samples", ++count).put("measurementNs", stamp)
                        val caps = session.rangingCapabilities
                        val az = position.azimuth?.value?.takeIf {
                            caps.isAzimuthalAngleSupported && it in -180f..180f
                        }
                        val el = position.elevation?.value?.takeIf {
                            caps.isElevationAngleSupported && it in -90f..90f
                        }
                        if (az != null || el != null) row.put("aoa", JSONObject()
                            .put("source", "androidx-uwb").put("frame", "antenna-boresight")
                            .put("measurementNs", stamp).put("azimuthValid", az != null)
                            .put("elevationValid", el != null).put("azimuthDeg", az).put("elevationDeg", el))
                        reading = Reading(JSONArray().put(row).toString(), stamp)
                        if (count == 1) status.accept("Live UWB · $peerName")
                    }
                    false
                }
                is RangingResult.RangingResultPeerDisconnected, is RangingResult.RangingResultFailure -> true
                else -> false
            }
        }
        status.accept("UWB session ended · tap Start UWB to reconnect")
    }

    fun snapshot(): String {
        val latest = reading ?: return "[]"
        return if (SystemClock.elapsedRealtimeNanos() - latest.measurementNs in 0..FRESH_NS) latest.payload else "[]"
    }

    fun stop() {
        job?.cancel()
        link?.close()
        reading = null
    }

    fun close() {
        stop()
        scope.cancel()
    }

    private fun localCode(session: UwbClientSessionScope): String {
        if (session !is UwbControllerSessionScope) return "R/${session.localAddress}"
        val channel = session.uwbComplexChannel
        val key = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val id = random.nextInt(Int.MAX_VALUE - 1) + 1
        return "C/${session.localAddress}/${channel.channel}/${channel.preambleIndex}/$id/$key"
    }

    private fun parameters(controller: Boolean, local: String, other: String): RangingParameters {
        val leader = (if (controller) local else other).split("/")
        val peer = other.split("/")[1].split(":").map { it.toInt(16).toByte() }.toByteArray()
        val channelNumber = leader[2].toInt()
        val preamble = leader[3].toInt()
        val sessionId = leader[4].toInt()
        require(channelNumber in 1..15 && preamble in 1..32 && sessionId > 0) { "Invalid UWB session settings." }
        require(!peer.contentEquals(local.split("/")[1].split(":").map { it.toInt(16).toByte() }.toByteArray())) { "Choose the code from the other phone." }
        val channel = if (controller) null else UwbComplexChannel(channelNumber, preamble)
        val key = leader[5].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return RangingParameters(PROFILE, sessionId, 0, key, null, channel,
            listOf(UwbDevice.createForAddress(peer)), RangingParameters.RANGING_UPDATE_RATE_FREQUENT)
    }

    companion object {
        const val REQUEST = 73
        private const val FRESH_NS = 2_000_000_000L
        private const val PROFILE = RangingParameters.CONFIG_PROVISIONED_UNICAST_DS_TWR
        private val random = SecureRandom()
    }
}
