package com.lsmesh.sarfusion

import android.app.Activity
import android.app.AlertDialog
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.camera.CameraSettings
import com.lsmesh.uwbstaging.PairingWire
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject

internal data class QrPeer(val id: String, val name: String, val code: String) {
    val controller get() = code.startsWith("C/")
    val address get() = code.split('/')[1].uppercase()
}

internal object FusionQr {
    private const val PREFIX = "LSMESH-FUSION/2:"
    private const val COMPACT_ROSTER = "LSF3:"
    const val MAX_QR_CHARACTERS = 2048
    private const val TRANSPORT = "qr"

    fun frame(kind: String, group: String = "", peers: List<QrPeer> = emptyList()): String {
        val rows = JSONArray()
        peers.forEach { rows.put(JSONObject().put("id", it.id).put("name", it.name).put("code", it.code)) }
        return PREFIX + JSONObject().put("kind", kind).put("transport", TRANSPORT)
            .put("group", group).put("peers", rows)
    }

    data class Frame(val kind: String, val group: String, val peers: List<QrPeer>)
    enum class Enrollment { NEW, ALREADY_ENROLLED, REFRESH, WRONG_ROLE, CONFLICT }

    fun enrollment(frame: Frame, roster: List<QrPeer>): Enrollment {
        val peer = frame.peers.singleOrNull()
        if (frame.kind != "responder" || peer == null || peer.controller) return Enrollment.WRONG_ROLE
        val current = roster.firstOrNull { it.id == peer.id }
        if (roster.any { it.address == peer.address && it.id != peer.id }) return Enrollment.CONFLICT
        if (current == null) return Enrollment.NEW
        if (current.controller || current.name != peer.name) return Enrollment.CONFLICT
        return if (current.address == peer.address) Enrollment.ALREADY_ENROLLED else Enrollment.REFRESH
    }

    fun roster(group: String, peers: List<QrPeer>): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            group.split(':').forEach { output.writeUuid(it) }
            output.writeByte(peers.size)
            peers.forEach { peer ->
                val fields = peer.code.split('/')
                val address = fields[1].split(':')
                output.writeUuid(peer.id)
                output.writeUTF(peer.name)
                output.writeByte(address.size or if (peer.controller) 0x80 else 0)
                address.forEach { output.writeByte(it.toInt(16)) }
                if (peer.controller) {
                    output.writeByte(fields[2].toInt())
                    output.writeByte(fields[3].toInt())
                    output.writeInt(fields[4].toInt())
                    fields[5].chunked(2).forEach { output.writeByte(it.toInt(16)) }
                }
            }
        }
        return COMPACT_ROSTER + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray())
    }

    private fun DataOutputStream.writeUuid(value: String) {
        val id = UUID.fromString(value)
        writeLong(id.mostSignificantBits)
        writeLong(id.leastSignificantBits)
    }

    private fun DataInputStream.readUuid() = UUID(readLong(), readLong()).toString()

    private fun readCompact(encoded: String): Frame =
        DataInputStream(Base64.getUrlDecoder().decode(encoded).inputStream()).use { input ->
            val group = "${input.readUuid()}:${input.readUuid()}"
            val count = input.readUnsignedByte()
            require(count >= 2)
            val peers = List(count) {
                val id = input.readUuid()
                val name = input.readUTF()
                val flags = input.readUnsignedByte()
                val controller = flags and 0x80 != 0
                val addressSize = flags and 0x7F
                require(addressSize == 2 || addressSize == 8)
                val address = List(addressSize) { "%02X".format(input.readUnsignedByte()) }.joinToString(":")
                val code = if (controller) {
                    val channel = input.readUnsignedByte()
                    val preamble = input.readUnsignedByte()
                    val session = input.readInt()
                    require(channel in 1..15 && preamble in 1..32 && session > 0)
                    val key = List(16) { "%02x".format(input.readUnsignedByte()) }.joinToString("")
                    "C/$address/$channel/$preamble/$session/$key"
                } else "R/$address"
                QrPeer(id, name, code)
            }
            require(input.read() == -1)
            Frame("roster", group, peers)
        }

    fun parse(text: String): Frame? {
        if (text.length > MAX_QR_CHARACTERS) return null
        if (text.startsWith(COMPACT_ROSTER)) return runCatching {
            readCompact(text.removePrefix(COMPACT_ROSTER)).also(::validate)
        }.getOrNull()
        if (!text.startsWith(PREFIX)) return null
        return runCatching {
            val data = JSONObject(text.removePrefix(PREFIX))
            require(data.getString("transport") == TRANSPORT)
            val kind = data.getString("kind")
            val group = data.getString("group")
            val rows = data.getJSONArray("peers")
            val peerCount = when (kind) {
                "responder" -> 1..1
                "roster" -> 2..4
                else -> error("Unknown QR kind")
            }
            require(rows.length() in peerCount)
            val groupIds = group.split(':')
            require(if (kind == "responder") group.isEmpty() else groupIds.size == 2 &&
                groupIds.all { UUID.fromString(it).toString() == it })
            val peers = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val id = row.getString("id")
                val name = row.getString("name")
                val code = row.getString("code")
                require(UUID.fromString(id).toString() == id && name.length in 1..50 && name.none(Char::isISOControl))
                require(PairingWire.valid(if (code.startsWith("C/")) PairingWire.Message.CONTROLLER
                    else PairingWire.Message.RESPONDER, code))
                QrPeer(id, name, code)
            }
            Frame(kind, group, peers).also(::validate)
        }.getOrNull()
    }

    private fun validate(frame: Frame) {
        val peers = frame.peers
        require(peers.all { it.name.length in 1..50 && it.name.none(Char::isISOControl) })
        require(peers.distinctBy { it.id }.size == peers.size && peers.distinctBy { it.address }.size == peers.size)
        require(frame.kind != "roster" || peers.count { it.controller } == 1)
        require(frame.kind != "responder" || !peers.single().controller)
    }
}

internal class QrDialogs(private val activity: Activity) {
    suspend fun <T : Any> scan(title: String, prompt: String, cornerClose: Boolean = false,
                               showDone: Boolean = false,
                               rejection: ((FusionQr.Frame) -> String)? = null,
                               accept: (FusionQr.Frame) -> T?): T? {
        val done = CompletableDeferred<T?>()
        val view = DecoratedBarcodeView(activity).apply {
            minimumHeight = (420 * resources.displayMetrics.density).toInt()
            barcodeView.marginFraction = 0.06
            barcodeView.cameraSettings = CameraSettings().apply { focusMode = CameraSettings.FocusMode.CONTINUOUS }
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE),
                mapOf(DecodeHintType.TRY_HARDER to true), null, 0)
            setStatusText(prompt)
        }
        val builder = AlertDialog.Builder(activity).setView(view)
            .setOnCancelListener { done.complete(null) }
        if (cornerClose) {
            val density = activity.resources.displayMetrics.density
            val target = (48 * density).toInt()
            builder.setCustomTitle(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding((24 * density).toInt(), 0, (8 * density).toInt(), 0)
                addView(TextView(activity).apply {
                    text = title
                    textSize = 20f
                    isAccessibilityHeading = true
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
                    text = "×"
                    textSize = 24f
                    contentDescription = "Close scanner"
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { done.complete(null) }
                }, LinearLayout.LayoutParams(target, target))
            })
        } else {
            builder.setTitle(title).setNegativeButton("Cancel") { _, _ -> done.complete(null) }
        }
        if (showDone) builder.setPositiveButton("Done") { _, _ -> done.complete(null) }
        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        view.decodeContinuous(BarcodeCallback { result ->
            if (!done.isCompleted) {
                val frame = FusionQr.parse(result.text)
                val accepted = frame?.let(accept)
                if (accepted != null) {
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    done.complete(accepted)
                } else {
                    view.setStatusText(if (frame == null) "This is not a valid Fusion setup QR."
                        else rejection?.invoke(frame) ?: "Wrong QR for this step. $prompt")
                }
            }
        })
        view.resume()
        return try { done.await() } finally {
            view.pause()
            dialog.dismiss()
        }
    }

    // Positive and neutral actions return 1 and 2. Cancel returns 0.
    suspend fun show(title: String, qr: String?, note: String, positive: String?, neutral: String? = null,
                     negative: String? = "Cancel", fullPage: Boolean = false, negativeResult: Int = 0,
                     rosterPreview: String? = null): Int {
        val done = CompletableDeferred<Int>()
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
            addView(TextView(activity).apply { text = note })
            if (qr != null) {
                val available = activity.window.decorView
                val inset = ((if (fullPage) 42 else 64) * resources.displayMetrics.density).toInt()
                val heightFraction = if (fullPage) 0.72f else 0.58f
                val size = minOf(available.width - inset, (available.height * heightFraction).toInt())
                    .coerceAtLeast((200 * resources.displayMetrics.density).toInt())
                val bitmap = BarcodeEncoder().encodeBitmap(qr, BarcodeFormat.QR_CODE, size, size,
                    mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4))
                addView(ImageView(activity).apply {
                    contentDescription = "Fusion setup QR"
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, size))
                if (rosterPreview != null) {
                    val display = resources.displayMetrics.density
                    val availablePreview = available.height - size - (240 * display).toInt()
                    if (availablePreview >= (80 * display).toInt()) {
                        addView(ScrollView(activity).apply {
                            addView(TextView(activity).apply { text = rosterPreview })
                        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                            minOf(availablePreview, (120 * display).toInt())))
                    }
                    addView(Button(activity).apply {
                        text = "Save roster"
                        setOnClickListener { done.complete(4) }
                    })
                }
            }
        }
        val content = if (qr == null || rosterPreview != null) ScrollView(activity).apply { addView(body) } else body
        val builder = AlertDialog.Builder(activity).setTitle(title).setView(content)
            .setOnCancelListener { done.complete(0) }
        if (negative != null) builder.setNegativeButton(negative) { _, _ -> done.complete(negativeResult) }
        if (positive != null) builder.setPositiveButton(positive) { _, _ -> done.complete(1) }
        if (neutral != null) builder.setNeutralButton(neutral) { _, _ -> done.complete(2) }
        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        if (qr != null) {
            dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                if (fullPage) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT)
            dialog.window?.let { window ->
                window.attributes = window.attributes.apply { screenBrightness = 0.9f }
            }
        }
        return try { done.await() } finally { dialog.dismiss() }
    }
}
