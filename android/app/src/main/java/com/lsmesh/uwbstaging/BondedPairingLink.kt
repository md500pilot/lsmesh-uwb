package com.lsmesh.uwbstaging

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID

/** Application handshake carried only over an authenticated, encrypted bonded RFCOMM link. */
internal class PairingWire(private val source: DataInputStream, private val output: DataOutputStream) {
    fun send(type: Message, code: String = "") {
        require(valid(type, code)) { "Invalid local Bluetooth pairing message" }
        output.writeInt(MAGIC)
        output.writeByte(type.wire)
        output.writeByte(code.length)
        output.write(code.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    fun receive(expected: Message): String {
        if (source.readInt() != MAGIC || source.readUnsignedByte() != expected.wire) {
            throw IOException("Unexpected Bluetooth pairing message")
        }
        val size = source.readUnsignedByte()
        if (size > MAX_CODE) throw IOException("Bluetooth pairing message is too long")
        val code = ByteArray(size).also(source::readFully).toString(Charsets.US_ASCII)
        if (!valid(expected, code)) throw IOException("Invalid Bluetooth pairing message")
        return code
    }

    enum class Message(val wire: Int) { CONTROLLER(1), RESPONDER(2), READY(3) }

    companion object {
        private const val MAGIC = 0x4C535501
        private const val MAX_CODE = 100
        private val address = "[0-9a-fA-F]{2}:[0-9a-fA-F]{2}|(?:[0-9a-fA-F]{2}:){7}[0-9a-fA-F]{2}"
        private val controller = Regex("C/(?:$address)/[0-9]{1,2}/[0-9]{1,2}/[0-9]{1,10}/[0-9a-fA-F]{32}")
        private val responder = Regex("R/(?:$address)")

        private fun valid(type: Message, code: String) = when (type) {
            Message.CONTROLLER -> controller.matches(code)
            Message.RESPONDER -> responder.matches(code)
            Message.READY -> code.isEmpty()
        }
    }
}

@SuppressLint("MissingPermission")
internal class BondedPairingLink : Closeable {
    private var closed = false
    private var server: BluetoothServerSocket? = null
    private var socket: BluetoothSocket? = null
    private lateinit var input: DataInputStream
    private lateinit var wire: PairingWire

    suspend fun connect(adapter: BluetoothAdapter, peer: BluetoothDevice, controller: Boolean) =
        withContext(Dispatchers.IO) {
            check(peer.bondState == BluetoothDevice.BOND_BONDED) { "Bluetooth peer is no longer bonded" }
            val active = if (controller) {
                ownSocket(peer.createRfcommSocketToServiceRecord(SERVICE_ID)).also { it.connect() }
            } else {
                val listener = ownServer(adapter.listenUsingRfcommWithServiceRecord("LSMESH UWB", SERVICE_ID))
                try {
                    acceptApproved(listener, peer.address)
                } finally {
                    listener.close()
                }
            }
            input = DataInputStream(active.inputStream)
            wire = PairingWire(input, DataOutputStream(active.outputStream))
        }

    private fun acceptApproved(listener: BluetoothServerSocket, address: String): BluetoothSocket {
        while (true) {
            val incoming = listener.accept()
            val approved = try {
                incoming.remoteDevice.address == address && incoming.remoteDevice.bondState == BluetoothDevice.BOND_BONDED
            } catch (error: SecurityException) {
                incoming.close()
                throw error
            }
            if (approved) return ownSocket(incoming)
            incoming.close()
        }
    }

    @Synchronized
    private fun ownServer(value: BluetoothServerSocket): BluetoothServerSocket {
        if (closed) {
            value.close()
            throw IOException("Bluetooth pairing canceled")
        }
        server = value
        return value
    }

    @Synchronized
    private fun ownSocket(value: BluetoothSocket): BluetoothSocket {
        if (closed) {
            value.close()
            throw IOException("Bluetooth pairing canceled")
        }
        socket = value
        return value
    }

    suspend fun send(type: PairingWire.Message, code: String = "") =
        withContext(Dispatchers.IO) { wire.send(type, code) }

    suspend fun receive(type: PairingWire.Message): String =
        withContext(Dispatchers.IO) { wire.receive(type) }

    suspend fun waitForDisconnect() = withContext(Dispatchers.IO) { input.read() }

    @Synchronized
    override fun close() {
        closed = true
        runCatching { socket?.close() }
        runCatching { server?.close() }
        socket = null
        server = null
    }

    companion object {
        private val SERVICE_ID = UUID.fromString("2c534a21-c1ae-4558-9d91-a67c96b83b7f")
    }
}
