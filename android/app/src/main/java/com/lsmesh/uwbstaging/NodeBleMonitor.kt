package com.lsmesh.uwbstaging

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.UUID

/** Foreground, operator-selected LSMESH telemetry. The only write enables GATT notifications. */
@SuppressLint("MissingPermission")
internal class NodeBleMonitor(
    private val context: Context,
    private val status: (String) -> Unit,
    private val showObservation: (NodeTelemetryReceiver.Observation) -> Unit,
    private val showSynthetic: (BenchPositionPacket) -> Unit
) {
    enum class Mode { TELEMETRY, SYNTHETIC_SEND, SYNTHETIC_RECEIVE }

    private var mode = Mode.TELEMETRY
    private var makeSample: (() -> BenchPositionPacket)? = null
    private var sendCharacteristic: BluetoothGattCharacteristic? = null
    private var savedPacket: ByteArray? = null
    private var recentSynthetic: BenchPositionPacket? = null
    private data class RelaySelection(val expected: String, val approved: String?, val verified: String?,
                                      val reconnectApproved: (() -> Unit)?, val select: (BluetoothDevice) -> Unit)
    private var relaySelection: RelaySelection? = null
    private val main = Handler(Looper.getMainLooper())
    private val receiver = NodeTelemetryReceiver()
    private var scanner: BluetoothLeScanner? = null
    private var scan: ScanCallback? = null
    private var dialog: AlertDialog? = null
    private var gatt: BluetoothGatt? = null
    private var ready = false
    private val subscribeTimeout = Runnable { stop("Node telemetry subscription timed out") }

    val active get() = scan != null || dialog != null || gatt != null

    fun selectRelayNode(expected: String, approved: String?, verified: String?,
                        reconnectApproved: (() -> Unit)? = null, select: (BluetoothDevice) -> Unit) {
        if (active) return
        relaySelection = RelaySelection(expected, approved, verified, reconnectApproved, select)
        start()
    }

    fun start(newMode: Mode = Mode.TELEMETRY, sample: (() -> BenchPositionPacket)? = null) {
        if (active) return
        mode = newMode
        makeSample = sample
        try {
            scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
            val activeScanner = scanner ?: run {
                val picking = relaySelection != null
                stop("Bluetooth is off or unavailable")
                if (picking) AlertDialog.Builder(context).setTitle("Nearby LSMESH boards")
                    .setMessage("Turn on Bluetooth to scan. The saved approval is still in place.")
                    .setPositiveButton("Close", null).show()
                return
            }
            val found = linkedMapOf<String, ScanResult>()
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (scan === this) found[result.device.address] = result
                }

                override fun onScanFailed(errorCode: Int) {
                    if (scan === this) stop("Node scan failed · code $errorCode")
                }
            }
            scan = callback
            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(NodeTelemetryReceiver.SERVICE_UUID)).build()
            activeScanner.startScan(listOf(filter),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            status("Scanning for LSMESH nodes")
            main.postDelayed({
                if (scan === callback) {
                    stopScan()
                    offerNodes(found.values.toList())
                }
            }, 5000)
        } catch (error: SecurityException) {
            stop("Nearby devices permission required")
        } catch (error: IllegalStateException) {
            stop("Bluetooth is off or unavailable")
        }
    }

    private fun offerNodes(results: List<ScanResult>) {
        val selection = relaySelection
        val expected = selection?.expected ?: when (mode) {
            Mode.SYNTHETIC_SEND -> "LSMESH-08"
            Mode.SYNTHETIC_RECEIVE -> "LSMESH-09"
            Mode.TELEMETRY -> null
        }
        val selectable = when {
            selection != null -> results.filter { it.scanRecord?.deviceName?.matches(Regex("LSMESH-\\d+")) == true }
                .sortedByDescending { it.device.address == selection.approved }
            expected == null -> results
            else -> results.filter { it.scanRecord?.deviceName == expected }
        }
        if (selectable.isEmpty()) {
            relaySelection = null
            status(if (expected == null) "No LSMESH node found" else "No bench node $expected found")
            if (selection != null) {
                relaySelection = selection
                showPicker(AlertDialog.Builder(context).setTitle("Nearby LSMESH boards")
                    .setMessage("No boards advertising the LSMESH service were found. The saved approval is still in place.")
                    .setPositiveButton("Close", null).create())
                watchApprovedBoard(selection)
            }
            return
        }
        val labels = selectable.map { result ->
            val name = result.scanRecord?.deviceName ?: "LSMESH node"
            val marker = when {
                selection == null -> ""
                result.device.address == selection.approved ->
                    if (result.device.address == selection.verified) " · Approved, previously authenticated" else " · Approved"
                name != expected -> " · Different assignment"
                else -> " · Approval required"
            }
            "$name · ${result.device.address.takeLast(5)}$marker"
        }.toTypedArray()
        val chooser = AlertDialog.Builder(context).setTitle(if (selection == null) "Select LSMESH node" else "Nearby LSMESH boards")
            .setItems(labels) { _, which ->
                stopScan()
                dialog = null
                relaySelection = null
                val choice = selectable[which]
                if (selection == null) connect(choice.device)
                else if (choice.scanRecord?.deviceName == selection.expected) selection.select(choice.device)
                else AlertDialog.Builder(context).setTitle("Different node assignment")
                    .setMessage("This bench phone is assigned to ${selection.expected}.").setPositiveButton("Close", null).show()
            }.setNegativeButton("Cancel", null).create()
        showPicker(chooser)
        if (selection != null) watchApprovedBoard(selection)
    }

    private fun showPicker(chooser: AlertDialog) {
        chooser.setOnDismissListener {
            if (dialog === chooser) {
                dialog = null
                relaySelection = null
                stopScan()
                status("Node selection canceled")
            }
        }
        dialog = chooser
        chooser.show()
    }

    fun dismissRelayPickerAfterReconnect() {
        if (dialog != null && relaySelection?.reconnectApproved != null) stop("Approved board reconnected")
    }

    private fun watchApprovedBoard(selection: RelaySelection) {
        val approved = selection.approved ?: return
        val reconnect = selection.reconnectApproved ?: return
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
            val activeScanner = adapter.bluetoothLeScanner ?: return
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (scan !== this || dialog == null || result.device.address != approved ||
                        result.scanRecord?.deviceName != selection.expected ||
                        result.device.bondState != BluetoothDevice.BOND_BONDED) return
                    stopScan()
                    reconnect()
                }

                override fun onScanFailed(errorCode: Int) {
                    if (scan === this) stopScan()
                }
            }
            scanner = activeScanner
            scan = callback
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(NodeTelemetryReceiver.SERVICE_UUID)).build()
            activeScanner.startScan(listOf(filter),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            main.postDelayed({ if (scan === callback) stopScan() }, 30_000)
        } catch (_: SecurityException) {
            stopScan()
        } catch (_: IllegalStateException) {
            stopScan()
        }
    }

    private fun connect(device: BluetoothDevice) {
        try {
            if (mode == Mode.SYNTHETIC_SEND && device.bondState != BluetoothDevice.BOND_BONDED) {
                return stop("Bond node 08 in Android Bluetooth settings before the bench write")
            }
            val connection = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            gatt = connection
            ready = false
            if (connection == null) return stop("Node connection unavailable")
            status("Connecting to LSMESH node")
            main.postDelayed(subscribeTimeout, 15_000)
        } catch (error: SecurityException) {
            stop("Nearby devices permission required")
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, code: Int, newState: Int) {
            main.post {
                if (gatt !== connection) return@post
                if (code != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    stop("Node disconnected · GATT code $code")
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (mode == Mode.TELEMETRY) discover(connection)
                    else gattOperation("Could not request bench BLE MTU") { connection.requestMtu(64) }
                }
            }
        }

        override fun onMtuChanged(connection: BluetoothGatt, mtu: Int, code: Int) {
            main.post {
                if (gatt !== connection || mode == Mode.TELEMETRY) return@post
                if (code != BluetoothGatt.GATT_SUCCESS || mtu < BenchPositionPacket.SIZE + 3) {
                    stop("BLE MTU too small for the bench payload")
                } else discover(connection)
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, code: Int) {
            main.post {
                if (gatt !== connection) return@post
                val service = connection.getService(NodeTelemetryReceiver.SERVICE_UUID)
                if (mode == Mode.SYNTHETIC_SEND) {
                    val writer = service?.getCharacteristic(BenchPositionPacket.INGRESS)
                    if (code != BluetoothGatt.GATT_SUCCESS || writer == null ||
                        writer.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0) {
                        stop("Node 08 lacks the bench position write endpoint")
                        return@post
                    }
                    main.removeCallbacks(subscribeTimeout)
                    sendCharacteristic = writer
                    sendSynthetic()
                    return@post
                }
                val uuid = if (mode == Mode.SYNTHETIC_RECEIVE) BenchPositionPacket.EGRESS
                    else NodeTelemetryReceiver.NOTIFY_UUID
                val characteristic = service?.getCharacteristic(uuid)
                val descriptor = characteristic?.getDescriptor(CLIENT_CONFIGURATION)
                if (code != BluetoothGatt.GATT_SUCCESS || characteristic == null || descriptor == null ||
                    characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) {
                    stop(if (mode == Mode.SYNTHETIC_RECEIVE) "Node 09 lacks the bench position notification endpoint"
                        else "Node does not expose Telemetry V1 notifications")
                    return@post
                }
                gattOperation("Could not subscribe to node telemetry") {
                    connection.setCharacteristicNotification(characteristic, true) &&
                        connection.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothGatt.GATT_SUCCESS
                }
            }
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, code: Int) {
            main.post {
                if (gatt !== connection || descriptor.uuid != CLIENT_CONFIGURATION) return@post
                if (code != BluetoothGatt.GATT_SUCCESS) stop("Node notification subscription rejected · GATT code $code")
                else {
                    main.removeCallbacks(subscribeTimeout)
                    ready = true
                    status(if (mode == Mode.SYNTHETIC_RECEIVE) "Waiting for SYNTHETIC position from node 09"
                        else "Listening for LSMESH node telemetry")
                }
            }
        }

        override fun onCharacteristicWrite(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, code: Int) {
            main.post {
                if (connection !== gatt || characteristic.uuid != BenchPositionPacket.INGRESS) return@post
                sending = false
                if (code == BluetoothGatt.GATT_SUCCESS) status("SYNTHETIC write acknowledged by node 08")
                else stop("Node 08 BLE write failed · GATT code $code")
            }
        }

        override fun onCharacteristicChanged(connection: BluetoothGatt,
                                             characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            val uuid = characteristic.uuid
            if (uuid != NodeTelemetryReceiver.NOTIFY_UUID && uuid != BenchPositionPacket.EGRESS) return
            val arrival = SystemClock.elapsedRealtimeNanos()
            val packet = value.copyOf()
            main.post {
                if (connection !== gatt || !ready) return@post
                if (uuid == BenchPositionPacket.EGRESS && mode == Mode.SYNTHETIC_RECEIVE) {
                    val sample = BenchPositionPacket.decode(packet) ?: return@post
                    val previous = recentSynthetic
                    if (previous != null && (sample.frameId != previous.frameId ||
                        sample.sequence <= previous.sequence || sample.sourceElapsedMs < previous.sourceElapsedMs)) return@post
                    recentSynthetic = sample
                    showSynthetic(sample)
                } else if (uuid == NodeTelemetryReceiver.NOTIFY_UUID && mode == Mode.TELEMETRY) {
                    receiver.acceptNotification(packet, arrival)?.let(showObservation)
                }
            }
        }
    }

    fun sendSynthetic(repeat: Boolean = false) {
        val connection = gatt ?: return
        val writer = sendCharacteristic ?: return
        if (mode != Mode.SYNTHETIC_SEND || sending) return
        val packet = if (repeat) savedPacket else makeSample?.invoke()?.encode()
        if (packet == null) return
        savedPacket = packet
        sending = true
        status("Writing SYNTHETIC position to node 08")
        gattOperation("Could not write synthetic position to node 08") {
            connection.writeCharacteristic(writer, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothGatt.GATT_SUCCESS
        }
    }

    private var sending = false

    private fun discover(connection: BluetoothGatt) =
        gattOperation("Could not start node service discovery") { connection.discoverServices() }

    private fun gattOperation(failure: String, operation: () -> Boolean) {
        try {
            if (!operation()) stop(failure)
        } catch (error: SecurityException) {
            stop("Nearby devices permission required")
        }
    }

    private fun stopScan() {
        val callback = scan
        scan = null
        if (callback != null) try {
            scanner?.stopScan(callback)
        } catch (_: SecurityException) {
            // Permission may have been withdrawn during a scan.
        }
        scanner = null
    }

    fun stop(message: String = "Node telemetry stopped") {
        stopScan()
        relaySelection = null
        val chooser = dialog
        dialog = null
        chooser?.dismiss()
        val connection = gatt
        gatt = null
        ready = false
        main.removeCallbacks(subscribeTimeout)
        receiver.reset()
        sendCharacteristic = null
        recentSynthetic = null
        savedPacket = null
        makeSample = null
        sending = false
        try {
            connection?.close()
        } catch (_: SecurityException) {
            // Android may already have revoked the connection permission.
        }
        status(message)
    }

    companion object {
        private val CLIENT_CONFIGURATION: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
