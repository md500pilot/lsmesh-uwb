package com.lsmesh.uwbstaging

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.IOException
import java.util.UUID

@SuppressLint("MissingPermission")
internal class RelayGattLink(context: Context, node: BluetoothDevice, private var wire: RelayControl?,
                             private val onMeshClock: ((MeshRangingClock) -> Unit)? = null,
                             private val onMeshGrant: ((ByteArray) -> Unit)? = null) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val ready = CompletableDeferred<Unit>()
    val boardAddress: String = node.address
    private val closed = CompletableDeferred<Unit>()
    private var incoming = Channel<RelayControl.Message>(8)
    private val writeLock = Mutex()
    private var pendingWrite: CompletableDeferred<Unit>? = null
    private var writer: BluetoothGattCharacteristic? = null
    private var gatt: BluetoothGatt? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, state: Int) {
            dispatch(connection) {
                when {
                    status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED -> close()
                    state == BluetoothProfile.STATE_CONNECTED && !connection.requestMtu(64) -> close()
                }
            }
        }

        override fun onMtuChanged(connection: BluetoothGatt, mtu: Int, status: Int) {
            dispatch(connection) {
                if (status != BluetoothGatt.GATT_SUCCESS || mtu < RelayControl.PACKET_SIZE + 3 ||
                    !connection.discoverServices()) close()
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
            dispatch(connection) {
                val service = connection.getService(NodeTelemetryReceiver.SERVICE_UUID)
                val write = service?.getCharacteristic(RelayControl.WRITE)
                val notify = service?.getCharacteristic(RelayControl.NOTIFY)
                val descriptor = notify?.getDescriptor(CCCD)
                if (status != BluetoothGatt.GATT_SUCCESS || write == null || notify == null || descriptor == null ||
                    !connection.setCharacteristicNotification(notify, true) ||
                    connection.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) !=
                    BluetoothGatt.GATT_SUCCESS) close()
                else writer = write
            }
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            dispatch(connection) {
                if (descriptor.uuid != CCCD || descriptor.characteristic.uuid != RelayControl.NOTIFY) return@dispatch
                if (status == BluetoothGatt.GATT_SUCCESS) ready.complete(Unit) else close()
            }
        }

        override fun onCharacteristicWrite(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            dispatch(connection) {
                if (characteristic.uuid != RelayControl.WRITE) return@dispatch
                if (status == BluetoothGatt.GATT_SUCCESS) pendingWrite?.complete(Unit) else close()
            }
        }

        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid != RelayControl.NOTIFY) return
            val packet = value.copyOf()
            val arrivalNs = SystemClock.elapsedRealtimeNanos()
            dispatch(connection) {
                val clock = MeshRangingClock.decode(packet, arrivalNs)
                if (clock != null) onMeshClock?.invoke(clock)
                else if (packet.firstOrNull() in listOf(MeshStartGrant.MARKER, MeshScheduleBeacon.MARKER))
                    onMeshGrant?.invoke(packet)
                else wire?.let { control ->
                    if (packet.size == RelayControl.PACKET_SIZE && packet[0] == 0x71.toByte()) {
                        android.util.Log.d("LSMESHRelay", "Received control fragment ${packet[3].toInt() + 1}/${packet[4]}")
                    }
                    control.offer(packet)?.let {
                        android.util.Log.d("LSMESHRelay", "Authenticated message type=${it.type}")
                        if (incoming.trySend(it).isFailure) close()
                    }
                }
            }
        }
    }

    init {
        require(node.bondState == BluetoothDevice.BOND_BONDED)
        gatt = node.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) close()
    }

    suspend fun awaitReady() = withTimeout(15_000) { ready.await() }

    suspend fun send(type: RelayControl.Type, payload: ByteArray) {
        sendPackets(checkNotNull(wire).encode(type, payload))
    }

    suspend fun sendPacket(packet: ByteArray) = sendPackets(listOf(packet))

    suspend fun sendPackets(packets: List<ByteArray>) = writeLock.withLock {
        for (packet in packets) writePacket(packet)
    }

    private suspend fun writePacket(packet: ByteArray) = withContext(NonCancellable) {
        val connection = gatt ?: throw IOException("node disconnected")
        val characteristic = writer ?: throw IOException("node not ready")
        require(packet.size == RelayControl.PACKET_SIZE)
        check(pendingWrite == null)
        val written = CompletableDeferred<Unit>()
        pendingWrite = written
        try {
            if (connection.writeCharacteristic(characteristic, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) !=
                BluetoothGatt.GATT_SUCCESS) throw IOException("node rejected write")
            try {
                withTimeout(5_000) { written.await() }
            } catch (error: TimeoutCancellationException) {
                close()
                throw error
            }
        } finally {
            pendingWrite = null
        }
    }

    suspend fun receive(): RelayControl.Message = incoming.receive()

    suspend fun awaitClosed() = closed.await()

    suspend fun withRelayWire(control: RelayControl, action: suspend () -> Unit) {
        if (gatt == null) throw IOException("node disconnected")
        check(wire == null)
        wire = control
        incoming = Channel(8)
        try {
            action()
        } finally {
            wire = null
            incoming.cancel()
        }
    }

    private fun dispatch(connection: BluetoothGatt, operation: () -> Unit) {
        main.post {
            if (gatt === connection) {
                try { operation() } catch (_: SecurityException) { close() }
            }
        }
    }

    override fun close() {
        val connection = gatt
        gatt = null
        writer = null
        val error = IOException("node control link closed")
        ready.completeExceptionally(error)
        pendingWrite?.completeExceptionally(error)
        incoming.close(error)
        closed.completeExceptionally(error)
        runCatching { connection?.close() }
    }

    companion object {
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
