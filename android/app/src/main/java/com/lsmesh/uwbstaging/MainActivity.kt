package com.lsmesh.uwbstaging

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.view.WindowManager
import android.widget.*
import androidx.core.uwb.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import java.security.KeyStore
import java.security.SecureRandom
import java.time.Instant
import java.util.ArrayDeque
import java.util.Locale
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import com.lsmesh.uwbstaging.RelayControl.Type as RelayType

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var meshStartJob: Job? = null
    private var meshStartNs: Long? = null
    private var preparedAtNs = 0L
    private var automaticGrantUsed = false
    private var meshPeerId = 0
    private var automaticLeadFrames = 24
    private var scheduleRotationBench: ScheduleRotationBench? = null
    private var scheduleClock: MeshRangingClock? = null
    private var frequentUwb = false
    private var multicastSlotMs = 2L
    private var probeStandbyScope = false
    private var recordUwbRate = false
    private var multicastRounds: MulticastRoundSync? = null
    private var multicastObservedCallbacks = 0
    private var multicastDropTest = false
    private var multicastCheckpoint: MulticastRoundSync.Match? = null
    private var uwbRateTrace: UwbRateTrace? = null
    private var foldTelemetryLink: RelayGattLink? = null
    private var dedicatedTimingStatus: TextView? = null
    private var wifiBackhaulJob: Job? = null
    private var wifiRange: Pair<Long, Float>? = null
    private var wifiPose: RelayPose? = null
    private var meshDashboardRange: Pair<Long, Float>? = null
    private var meshDashboardEnabled = false
    private var syntheticDashboardRequestedNs = 0L
    private var backhaulLabel: TextView? = null
    private var dedicatedTimingButton: Button? = null
    private var s22TimingLink: RelayGattLink? = null
    private var s22TimingJob: Job? = null
    private var foldTimingSink: Channel<MeshRangingClock>? = null
    private var foldGrantSink: Channel<ByteArray>? = null
    private val uwbManager by lazy { UwbManager.createInstance(applicationContext) }
    private val pairing = RangingPairing<UwbClientSessionScope>()
    private var currentRole = ""
    private var exportSnapshot: ((java.io.OutputStream) -> Unit)? = null
    private val csv = StringBuilder()
    private lateinit var role: Spinner
    private lateinit var local: TextView
    private lateinit var peer: EditText
    private lateinit var status: TextView
    private lateinit var metrics: TextView
    private lateinit var prepare: Button
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var reset: Button
    private lateinit var bluetoothPeerButton: Button
    private lateinit var bluetoothRunButton: Button
    private lateinit var bluetoothStatus: TextView
    private var bluetoothLink: BondedPairingLink? = null
    private var bluetoothJob: Job? = null
    private var relayJob: Job? = null
    private var relayStop: CompletableDeferred<Unit>? = null
    private var relayUserStopped = false
    private var relayResetRequested = false
    private var relayNeedsRecovery = false
    private var preparedStart: CompletableDeferred<Unit>? = null
    private var relayPreflightActive = false
    private var relayStartRequestNs: Long? = null
    private var fieldPreparedPeer: String? = null
    private var demoPrepared = false
    private var demoOneShot = false
    private var demoStartedNs: Long? = null
    private val dualSnapshot by lazy { android.util.AtomicFile(java.io.File(filesDir, "dual-distances.json")) }
    private val demoSnapshot by lazy { android.util.AtomicFile(java.io.File(filesDir, "demo-distances.json")) }
    private var fieldStartRequestNs: Long? = null
    private var foldTelemetryButton: Button? = null
    private var foldTelemetryStatus: TextView? = null
    private var relayPoseOutput: Channel<RelayPose>? = null
    private var lastRelayPoseNs = 0L
    private lateinit var relayPoseEnabled: CheckBox
    private lateinit var peerReferenceStatus: TextView
    private var lastReferenceFix: RelayPose? = null
    private var lastMeasuredRange: Pair<Double, Long>? = null
    private var relayStage = "idle"
    private lateinit var relayStatus: TextView
    private lateinit var relayButton: Button
    private var permissionAction: (() -> Unit)? = null
    private val approvedPeerPrefs by lazy { getSharedPreferences("approved-uwb-peer", MODE_PRIVATE) }
    private lateinit var reveal: Button
    private lateinit var export: Button
    private val fusionInputs = FusionInputReplay()
    private var benchReplayCsv: String? = null
    private lateinit var benchStatus: TextView
    private lateinit var benchExport: Button
    private val fusionCsv = StringBuilder()
    private lateinit var fusionExport: Button
    private val fusionEngine = IndoorFusionEngine()
    private val pressureHeight = RelativePressureHeight()
    private lateinit var fusionStatus: TextView
    private lateinit var rawCapture: RawCapture
    private lateinit var captureButton: Button
    private lateinit var captureExport: Button
    private lateinit var highRateCapture: CheckBox
    private var nodeAction: (() -> Unit)? = null
    private val syntheticFrame by lazy { SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1 }
    private var syntheticSequence = 0
    private lateinit var nodeMonitor: NodeBleMonitor

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply { addView(panel) })
        var section = panel
        fun label(value: String, size: Float = 16f) = TextView(this).apply {
            text = value
            textSize = size
            section.addView(this)
        }
        fun field(hintText: String) = EditText(this).apply {
            hint = hintText
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            section.addView(this)
        }
        fun button(title: String, action: () -> Unit) = Button(this).apply {
            text = title
            setOnClickListener { action() }
            section.addView(this)
        }
        label("LSMESH UWB Staging", 25f)
        val assigned = relayNodeName()
        if (assigned != null) {
            val roleLabel = when {
                isFoldBench() -> "Galaxy Z Fold3"
                isRelayResponder() -> "Galaxy S22 Ultra"
                else -> "S26 controller"
            }
            label("$roleLabel · Node ${assigned.substringAfter('-')}")
        }
        relayStatus = label(if (approvedPeerPrefs.contains("relay-node")) "Ready to start" else "Approve the Heltec node in Advanced")
        relayStatus.accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        relayButton = button("Start Ranging") {
            if (demoPrepared) {
                if (pairing.phase == RangingPairing.Phase.RANGING) endRanging("Ranging stopped")
                else startPreparedDemo()
                return@button
            }
            if (scheduleRotationBench?.stop() == true) return@button
            if (fieldPreparedPeer != null && pairing.phase == RangingPairing.Phase.RANGING) {
                endRanging("Ranging stopped")
                return@button
            }
            if (isFoldBench() || isRelayResponder() && meshPeerId == 6 && relayJob?.isActive != true) {
                startFieldPreparedPair()
                return@button
            }
            val warmStart = preparedStart
            if (warmStart != null && !warmStart.isCompleted) {
                relayButton.text = "Stop Ranging"
                relayStartRequestNs = SystemClock.elapsedRealtimeNanos()
                Log.i("LSMESHRelay", "Warm start requested")
                warmStart.complete(Unit)
            } else if (relayJob?.isActive == true) requestRelayStop()
            else withBluetoothPermissions { startRelayRun() }
        }
        button("Reset Pairing") {
            if (heltecRangingActive()) {
                relayResetRequested = true
                requestRelayStop()
            } else {
                resetPairing("Session pairing cleared")
                setRelayStatus("Session pairing cleared. Saved node approval retained.")
            }
        }
        metrics = label("— m   ·   — Hz", 26f)
        val rawCountStatus = label("").apply { visibility = android.view.View.GONE }
        val dashboard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        val mapPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        val mapButton = button("Map") {
            mapPanel.visibility = if (mapPanel.visibility == android.view.View.VISIBLE)
                android.view.View.GONE else android.view.View.VISIBLE
        }
        panel.addView(mapPanel)
        section = mapPanel
        label("Position unavailable · measured map reference required")
        label("Triangle unavailable · a phone needs all three fresh peer links")
        label("Peer distances")
        val mapRanges = label(metrics.text.toString())
        metrics.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (mapPanel.visibility == android.view.View.VISIBLE) mapRanges.text = s
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        mapPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (mapPanel.visibility == android.view.View.VISIBLE && mapRanges.text != metrics.text)
                mapRanges.text = metrics.text
        }
        mapButton.contentDescription = "Map"
        section = panel
        button("Dashboard") {
            dashboard.visibility = if (dashboard.visibility == android.view.View.VISIBLE)
                android.view.View.GONE else android.view.View.VISIBLE
        }
        panel.addView(dashboard)
        section = dashboard
        peerReferenceStatus = label("Waiting for S22 GPS reference")
        fusionStatus = label("Indoor position unavailable · spatial reference required")
        val backhaulStatus = label("Heltec V2 selected · waiting for mesh timing")
        backhaulLabel = backhaulStatus
        button("Backhaul: Heltec V2 / Wi-Fi") { chooseBackhaul(backhaulStatus) }
        if (BuildConfig.DEBUG && BuildConfig.GATEWAY_BENCH && !isFoldBench()) {
            section.addView(CheckBox(this).apply {
                text = "Publish measured UWB range to Fold3 viewer"
                setOnCheckedChangeListener { _, checked -> meshDashboardEnabled = checked }
            })
            button("Send synthetic GPS test pose") {
                val now = SystemClock.elapsedRealtimeNanos()
                val timing = s22TimingLink
                if (relayStage == "ranging") {
                    syntheticDashboardRequestedNs = now
                } else if (timing != null) {
                    scope.launch {
                        val packet = RelayDashboardPayload.syntheticGps(423601000, -710589000,
                            12000, 350, now, SystemClock.elapsedRealtimeNanos(), (now / 1_000_000 and 65535).toInt())
                        try {
                            if (packet != null) {
                                timing.sendPacket(packet)
                                Log.i("LSMESHFusion", "Synthetic dashboard record acknowledged by local BLE write")
                                android.widget.Toast.makeText(this@MainActivity,
                                    "Synthetic test sent to the board", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        } catch (_: java.io.IOException) {
                            Log.i("LSMESHFusion", "Synthetic dashboard BLE write failed")
                            android.widget.Toast.makeText(this@MainActivity,
                                "Synthetic test write failed", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    android.widget.Toast.makeText(this, "Connect the approved V2 first", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        section = panel
        val advanced = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        var advancedRequested = false
        var advancedTransition = 0
        panel.addView(Button(this).apply {
            text = "Show advanced controls"
            setOnClickListener {
                advancedRequested = !advancedRequested
                val open = advancedRequested
                val transition = ++advancedTransition
                if (open) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    local.transformationMethod = PasswordTransformationMethod.getInstance()
                    peer.clearFocus()
                    panel.windowInsetsController?.hide(android.view.WindowInsets.Type.ime())
                    advanced.visibility = android.view.View.GONE
                }
                // Commit a frame before revealing controls or dropping the window protection.
                panel.viewTreeObserver.registerFrameCommitCallback {
                    panel.post {
                        if (transition == advancedTransition) {
                            if (open) {
                                advanced.visibility = android.view.View.VISIBLE
                            } else {
                                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                            }
                        }
                    }
                }
                panel.invalidate()
                text = if (open) "Hide advanced controls" else "Show advanced controls"
            }
        })
        panel.addView(advanced)
        section = advanced
        label("Select opposite roles. Prepare both phones, then enter each phone’s code on its peer. Start the responder first.")
        role = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Controller", "Responder"))
            section.addView(this)
        }
        prepare = button("Prepare session") {
            if (heltecRangingActive()) return@button
            if (pairing.phase == RangingPairing.Phase.SPENT) resetPairing("Preparing a new pairing")
            prepareSession()
        }
        label("Local session code")
        local = label("").apply {
            hint = "Prepare a session to generate a code"
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        reveal = button("Show / hide local code") {
            local.transformationMethod = if (local.transformationMethod == null)
                PasswordTransformationMethod.getInstance() else null
        }.apply { isEnabled = false }
        peer = field("Peer session code")
        start = button("Start ranging") {
            if (!heltecRangingActive()) startSession()
        }.apply { isEnabled = false }
        stop = button("Stop ranging") {
            if (heltecRangingActive()) requestRelayStop()
            else endRanging("Ranging stopped")
        }.apply { isEnabled = false }
        reset = button("Reset pairing") {
            if (!heltecRangingActive()) resetPairing("Pairing cleared")
        }.apply { isEnabled = false }
        status = label("Idle")
        if (isFoldBench()) {
            foldTelemetryStatus = label("Node 06 telemetry stopped")
            foldTelemetryButton = button("Start Telemetry") {
                if (relayJob?.isActive == true) {
                    relayUserStopped = true
                    relayJob?.cancel()
                } else withBluetoothPermissions { startRelayRun() }
            }
        }
        val benchNode = assigned?.substringAfter('-')?.toIntOrNull()
        if (BuildConfig.GATEWAY_BENCH && benchNode in listOf(6, 22, 26)) {
            if (benchNode == 22 || benchNode == 26) {
                val timingStatus = label("Node $benchNode timing disconnected")
                val timingButton = Button(this).apply { text = "Connect node $benchNode timing" }
                dedicatedTimingStatus = timingStatus
                dedicatedTimingButton = timingButton
                timingButton.setOnClickListener {
                    if (s22TimingJob?.isActive == true) s22TimingJob?.cancel()
                    else withBluetoothPermissions { startDedicatedTiming(benchNode, timingStatus, timingButton) }
                }
                section.addView(timingButton)
            }
            if (benchNode == 22 || benchNode == 26) {
                button("Prepare Heltec ranging") {
                    if (relayPreflightActive) requestRelayStop()
                    else withBluetoothPermissions { startRelayRun(preflight = true) }
                }
            }
            section.addView(Button(this).apply {
                text = "UWB update rate: Automatic"
                setOnClickListener {
                    if (pairing.phase != RangingPairing.Phase.RANGING && meshStartJob?.isActive != true) {
                        frequentUwb = !frequentUwb
                        text = "UWB update rate: ${if (frequentUwb) "Frequent" else "Automatic"}"
                    }
                }
            })
            CheckBox(this).apply {
                text = "Capture UWB timing for 55 s on next start"
                setOnCheckedChangeListener { _, checked -> recordUwbRate = checked }
                section.addView(this)
            }
            section.addView(Button(this).apply {
                text = "Multicast slot: 2 ms"
                setOnClickListener {
                    if (pairing.phase != RangingPairing.Phase.RANGING) {
                        multicastSlotMs = if (multicastSlotMs == 2L) 1L else 2L
                        text = "Multicast slot: $multicastSlotMs ms"
                    }
                }
            })
            section.addView(CheckBox(this).apply {
                text = "Probe standby multicast scope during ranging"
                setOnCheckedChangeListener { _, checked -> probeStandbyScope = checked }
            })
            section.addView(CheckBox(this).apply {
                text = "Multicast bench: omit some responder samples from round matching"
                setOnCheckedChangeListener { _, checked -> multicastDropTest = checked }
            })
            val peers = listOf(26, 6, 22).filter { it != benchNode }
            meshPeerId = peers.first()
            val peerSelector = Button(this).apply {
                text = "Mesh peer: node $meshPeerId"
            }
            peerSelector.setOnClickListener {
                if (meshStartJob?.isActive != true && pairing.phase != RangingPairing.Phase.RANGING) {
                    meshPeerId = peers[(peers.indexOf(meshPeerId) + 1) % peers.size]
                    peerSelector.text = "Mesh peer: node $meshPeerId"
                }
            }
            section.addView(peerSelector)
            val leadOptions = listOf(24, 18, 14)
            val leadButton = Button(this).apply { text = "Grant lead: $automaticLeadFrames frames" }
            leadButton.setOnClickListener {
                if (meshStartJob?.isActive != true && pairing.phase != RangingPairing.Phase.RANGING) {
                    automaticLeadFrames = leadOptions[(leadOptions.indexOf(automaticLeadFrames) + 1) % leadOptions.size]
                    leadButton.text = "Grant lead: $automaticLeadFrames frames"
                }
            }
            section.addView(leadButton)
            val meshGrant = field("Mesh grant: epoch frame delta-ms")
            button("Arm mesh grant") {
                if (meshStartJob?.isActive == true) meshStartJob?.cancel()
                else withBluetoothPermissions { armMeshGrant(meshGrant.text.toString()) }
            }
            button("Start automatic grant") {
                if (meshStartJob?.isActive == true) meshStartJob?.cancel()
                else withBluetoothPermissions { armMeshGrant(null) }
            }
        }
        bluetoothStatus = label("Use a bonded Bluetooth peer for automatic code exchange.")
        bluetoothPeerButton = button("Choose bonded Bluetooth peer") {
            withBluetoothPermissions(::chooseBluetoothPeer)
        }
        bluetoothRunButton = button("Start Bluetooth run") {
            if (relayJob?.isActive == true) return@button
            if (bluetoothLink != null) {
                if (pairing.phase == RangingPairing.Phase.RANGING) endRanging("Ranging stopped")
                else resetPairing("Bluetooth pairing canceled")
            }
            else withBluetoothPermissions(::startBluetoothRun)
        }
        button(if (approvedPeerPrefs.contains("relay-node")) "Manage approved Heltec node" else "Approve Heltec node") {
            withNodePermissions(::approveRelayNode)
        }
        button("Set Heltec pairing secret") { editRelaySecret() }
        section = dashboard
        relayPoseEnabled = CheckBox(this).apply {
            text = if (isRelayResponder()) "Publish S22 GPS reference" else
                "Relay local pose to the bench dashboard"
            section.addView(this)
        }
        export = button("Export CSV") {
            exportCsv(csv.toString(), "lsmesh-uwb")
        }.apply { isEnabled = false }

        label("Raw sensor capture", 21f)
        highRateCapture = CheckBox(this).apply {
            text = "High-rate IMU (100 Hz requested)"
            isChecked = true
            section.addView(this)
        }
        val location = CheckBox(this).apply {
            text = "Include GPS location"
            isChecked = true
            section.addView(this)
        }
        val captureStatus = label("Raw capture idle")
        val verticalStatus = label("Relative pressure height unavailable")
        captureButton = button("Start raw capture") {
            when {
                rawCapture.running -> rawCapture.stop()
                location.isChecked &&
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
                    relayJob?.isActive != true && bluetoothLink == null &&
                    pairing.phase != RangingPairing.Phase.RANGING ->
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION), 3)
                else -> startRawCapture(location.isChecked)
            }
        }.apply { isEnabled = false }
        captureExport = button("Export raw CSV") {
            rawCapture.snapshot()?.let { snapshot ->
                exportCsv("lsmesh-raw") { snapshot.copyTo(it, gps = false) }
            }
        }.apply { isEnabled = false }
        val gpsExport = button("Export GPS quality CSV") {
            rawCapture.snapshot()?.let { snapshot ->
                exportCsv("lsmesh-gps-quality") { snapshot.copyTo(it, gps = true) }
            }
        }.apply { isEnabled = false }
        rawCapture = RawCapture(this, showStatus = { message ->
            captureStatus.text = message
            captureButton.text = if (rawCapture.running) "Stop raw capture" else "Start raw capture"
            captureButton.isEnabled = !rawCapture.busy
            captureExport.isEnabled = !rawCapture.busy && !rawCapture.running && rawCapture.hasSamples
            gpsExport.isEnabled = !rawCapture.busy && !rawCapture.running && rawCapture.hasGpsDecisions
            highRateCapture.isEnabled = !rawCapture.running
            location.isEnabled = !rawCapture.running
        }, showCount = { count ->
            rawCountStatus.text = "Raw samples: $count"
            rawCountStatus.visibility = android.view.View.VISIBLE
        }, onSample = {
            if (fusionInputs.offer(it) == FusionInputReplay.Decision.ACCEPTED &&
                it.stream == FusionInputReplay.Stream.PRESSURE) {
                pressureHeight.update(it.x)?.let { height ->
                    verticalStatus.text = String.format(java.util.Locale.US,
                        "Relative pressure height: %+.2f m · floor unknown", height)
                }
            }
        })
        fusionExport = button("Export fusion CSV") {
            exportCsv(fusionCsv.toString(), "lsmesh-fusion")
        }.apply { isEnabled = false }

        benchStatus = label("Surveyed range replay idle")
        button("Import surveyed range replay") {
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }, 5)
            } catch (error: ActivityNotFoundException) {
                benchStatus.text = "No system file picker is available"
            }
        }
        benchExport = button("Export surveyed replay results") {
            benchReplayCsv?.let { exportCsv(it, "lsmesh-fusion-replay") }
        }.apply { isEnabled = false }

        label("LSMESH node telemetry", 21f)
        val nodeStatus = label("Node telemetry idle")
        val nodeObservation = label("")
        val nodeButton = button("Listen for node telemetry") {
            if (nodeMonitor.active) nodeMonitor.stop()
            else if (NODE_PERMISSIONS.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
                requestPermissions(NODE_PERMISSIONS, 4)
            } else nodeMonitor.start()
        }
        label("Heltec relay · SYNTHETIC BENCH")
        button("Connect as bench sender (08)") {
            withNodePermissions {
                if (nodeMonitor.active) nodeMonitor.stop()
                nodeMonitor.start(NodeBleMonitor.Mode.SYNTHETIC_SEND) {
                    BenchPositionPacket(22, syntheticFrame, ++syntheticSequence,
                        SystemClock.elapsedRealtime(), 125, -250, 37, 40, 70)
                }
            }
        }
        button("Connect as bench receiver (09)") {
            withNodePermissions {
                if (nodeMonitor.active) nodeMonitor.stop()
                nodeMonitor.start(NodeBleMonitor.Mode.SYNTHETIC_RECEIVE)
            }
        }
        button("Send next synthetic sample") { nodeMonitor.sendSynthetic() }
        button("Repeat last synthetic sample") { nodeMonitor.sendSynthetic(repeat = true) }
        nodeMonitor = NodeBleMonitor(this, status = { message ->
            nodeStatus.text = message
            nodeButton.text = if (nodeMonitor.active) "Stop node telemetry" else "Listen for node telemetry"
            if (!nodeMonitor.active) nodeObservation.text = ""
        }, showObservation = { observation ->
            nodeObservation.text = "Node ${observation.nodeId} · Frame ${observation.frameCounter} · " +
                "Confidence ${observation.confidenceCode} / 63 · Reported age ${observation.reportedAgeMs} ms" +
                if (observation.offset == null || observation.held) " · Position unavailable" else ""
        }, showSynthetic = { sample ->
            nodeObservation.text = "SYNTHETIC · Source phone ${sample.phoneId} · Frame ${sample.frameId} · " +
                "Sequence ${sample.sequence} · Source elapsed ${sample.sourceElapsedMs} ms\n" +
                "East / north / up ${sample.eastCm} / ${sample.northCm} / ${sample.upCm} cm · " +
                "Uncertainty ${sample.horizontalUncertaintyCm} / ${sample.verticalUncertaintyCm} cm · Source age unavailable"
        })
        if (BuildConfig.DEBUG && BuildConfig.GATEWAY_BENCH) {
            val node = when {
                isFoldBench() -> 6
                isRelayResponder() -> 22
                android.os.Build.MODEL == "SM-G998U1" -> 21
                else -> 26
            }
            scheduleRotationBench = ScheduleRotationBench(java.io.File(filesDir, "schedule-bench"),
                node, scope, { scheduleClock }, ::createLocalPair, { metrics.text = it },
                { packet -> checkNotNull(sharedMeshLink()).sendPacket(packet) },
                { active ->
                    relayButton.text = if (active) "Stop Ranging" else "Start Ranging"
                    relayStatus.text = if (active) "Three-phone schedule active" else "Three-phone schedule stopped"
                    if (!active) synchronized(demoSnapshot) { demoSnapshot.delete() }
                },
                ::prepareDemo, ::armDemo,
                { if (demoPrepared && currentRole == "controller" &&
                    pairing.phase == RangingPairing.Phase.READY) startPreparedDemo() },
                {
                    val previous = job
                    if (demoPrepared) endRanging("Bench turn stopped")
                    val closed = withTimeoutOrNull(3000) { previous?.join(); true } == true
                    Log.i("LSMeshTiming", "bench teardown closed=$closed")
                },
                { now, generation, pair, readings ->
                    val data = org.json.JSONArray()
                    readings.forEach { reading ->
                        data.put(org.json.JSONObject().put("peer", reading.name)
                            .put("meters", reading.meters.toDouble()).put("samples", reading.samples)
                            .put("receivedMonotonicMs", reading.receivedMs)
                            .put("measurementNs", reading.measurementNs).put("aoa", reading.aoa))
                    }
                    writeDemoSnapshot(now, data, if (pair) "pair-rotation" else "rotation", generation,
                        if (generation == 0) dualSnapshot else demoSnapshot)
                }).also { it.poll() }
        }
        if (!packageManager.hasSystemFeature("android.hardware.uwb")) {
            prepare.isEnabled = false
            status.text = "This device does not advertise Android UWB hardware."
        }
        if (awareKeyFile().isFile) activateAware(backhaulStatus)
    }

    private fun prepareSession() {
        if (pairing.phase != RangingPairing.Phase.EMPTY) return
        if (checkSelfPermission(Manifest.permission.UWB_RANGING) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.UWB_RANGING), 1)
            return
        }
        currentRole = if (role.selectedItemPosition == 0) "controller" else "responder"
        role.isEnabled = false
        prepare.isEnabled = false
        status.text = "Preparing $currentRole"
        val previousJob = job
        job = scope.launch {
            previousJob?.join()
            try {
                val (session, code) = createLocalPair()
                showPreparedPair(session, code)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SecurityException) {
                logSessionFailure("preparation permission", error)
                resetPairing("Android denied access to UWB. Check Nearby devices permission.")
            } catch (error: LinkageError) {
                logSessionFailure("preparation compatibility", error)
                resetPairing("Android UWB compatibility error · ${error.javaClass.simpleName}")
            } catch (error: Exception) {
                logSessionFailure("preparation", error)
                resetPairing("Preparation failed · ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun createLocalPair(role: String = currentRole): Pair<UwbClientSessionScope, String> {
        val available = withTimeoutOrNull(10_000) { uwbManager.isAvailable() }
        check(available != null) { "UWB availability check timed out" }
        check(available) { "UWB is unavailable. Check the phone’s UWB settings" }
        val session = checkNotNull(withTimeoutOrNull(10_000) {
            if (role == "controller") uwbManager.controllerSessionScope()
            else uwbManager.controleeSessionScope()
        }) { "UWB preparation timed out" }
        check(session.rangingCapabilities.isDistanceSupported &&
            PROFILE in session.rangingCapabilities.supportedConfigIds) {
            "This phone does not report support for provisioned unicast distance ranging"
        }
        val capabilities = session.rangingCapabilities
        Log.i("LSMESHRate", "CAPABILITIES role=$role profiles=${capabilities.supportedConfigIds.sorted()}")
        if (BuildConfig.AOA_BENCH) {
            Log.i("LSMESHAoa", "CAPABILITIES role=$role azimuthSupported=${capabilities.isAzimuthalAngleSupported} " +
                "elevationSupported=${capabilities.isElevationAngleSupported}")
        }
        val code = if (session is UwbControllerSessionScope) {
            val channel = session.uwbComplexChannel
            val random = SecureRandom()
            val key = ByteArray(16).also(random::nextBytes)
            val id = random.nextInt(Int.MAX_VALUE - 1) + 1
            "C/${session.localAddress}/${channel.channel}/${channel.preambleIndex}/$id/${key.hex()}"
        } else "R/${session.localAddress}"
        return session to code
    }

    private fun showPreparedPair(session: UwbClientSessionScope, code: String) {
        pairing.prepare(session, code)
        preparedAtNs = SystemClock.elapsedRealtimeNanos()
        automaticGrantUsed = false
        local.setText(code)
        status.text = "Prepared $currentRole. Exchange codes directly with the other phone."
        start.isEnabled = true
        reveal.isEnabled = true
        reset.isEnabled = true
    }

    private fun startFieldPreparedPair() {
        if (pairing.phase != RangingPairing.Phase.READY || peer.text.isBlank()) {
            relayStatus.text = "Prepare the peer session in Advanced before starting."
            return
        }
        if (SystemClock.elapsedRealtimeNanos() - preparedAtNs >= 120_000_000_000L) {
            resetPairing("Prepared session expired")
            relayStatus.text = "Pairing expired · prepare fresh peer codes in Advanced."
            return
        }
        val wantedPeer = if (isFoldBench()) "Galaxy S22 Ultra" else "Galaxy Z Fold3"
        fieldPreparedPeer = wantedPeer
        fieldStartRequestNs = SystemClock.elapsedRealtimeNanos()
        if (startSession()) {
            relayStatus.text = "Waiting for $wantedPeer"
            relayButton.text = "Stop Ranging"
        } else {
            fieldPreparedPeer = null
            fieldStartRequestNs = null
            relayStatus.text = "Check the prepared peer code in Advanced."
        }
    }

    private suspend fun prepareDemo(controller: Boolean): String {
        check(!heltecRangingActive() || isFoldBench() && pairing.phase != RangingPairing.Phase.RANGING)
        check(pairing.phase != RangingPairing.Phase.RANGING)
        resetPairing("Preparing three-phone demo")
        currentRole = if (controller) "controller" else "responder"
        role.setSelection(if (controller) 0 else 1)
        val (session, code) = createLocalPair()
        showPreparedPair(session, code)
        if (isFoldBench() && relayJob?.isActive != true) {
            withBluetoothPermissions { startRelayRun() }
        } else if (!isFoldBench() && s22TimingJob?.isActive != true) {
            dedicatedTimingStatus?.let { status ->
                dedicatedTimingButton?.let { button ->
                    withBluetoothPermissions { startDedicatedTiming(if (isRelayResponder()) 22 else 26, status, button) }
                }
            }
        }
        return code
    }

    private fun armDemo(code: String, pair: Boolean, once: Boolean) {
        check(pairing.phase == RangingPairing.Phase.READY && !demoPrepared)
        peer.setText(code)
        frequentUwb = true
        multicastSlotMs = 1L
        demoPrepared = true
        demoOneShot = once
        if (pair) fieldPreparedPeer = if (isFoldBench()) "Galaxy S22 Ultra" else "Galaxy Z Fold3"
        if (currentRole == "responder") startPreparedDemo()
        else {
            relayStatus.text = if (pair) "Two-phone demo prepared" else
                "${code.split(',').size + 1}-phone multicast prepared"
            val preparation = preparedAtNs
            scope.launch {
                delay(120_000)
                if (demoPrepared && preparedAtNs == preparation && pairing.phase == RangingPairing.Phase.READY) {
                    resetPairing("Demo preparation expired")
                    relayStatus.text = "Demo preparation expired"
                }
            }
        }
    }

    private fun startPreparedDemo() {
        if (SystemClock.elapsedRealtimeNanos() - preparedAtNs >= 120_000_000_000L) {
            resetPairing("Demo preparation expired")
            relayStatus.text = "Demo preparation expired"
            return
        }
        demoStartedNs = SystemClock.elapsedRealtimeNanos()
        if (startSession()) {
            Log.i("LSMeshTiming", "bench armed role=$currentRole")
            relayButton.text = "Stop Ranging"
            relayStatus.text = fieldPreparedPeer?.let { "Waiting for $it" } ?: "Waiting for multicast ranges"
        } else {
            val failure = status.text.toString().takeIf { it.startsWith("Invalid peer code") }
                ?: "Demo setup could not start"
            resetPairing(failure)
            relayStatus.text = failure
            Log.i("LSMeshTiming", "bench start rejected role=$currentRole reason=$failure")
        }
    }

    private fun clearDemo(): Boolean {
        if (!demoPrepared) return false
        demoPrepared = false
        demoOneShot = false
        demoStartedNs = null
        if (currentRole == "controller") demoSnapshot.delete()
        relayButton.text = "Start Ranging"
        relayStatus.text = "Demo stopped · fresh preparation required"
        return true
    }

    private fun clearFieldPreparedPair() {
        if (fieldPreparedPeer != null) {
            fieldPreparedPeer = null
            fieldStartRequestNs = null
            relayButton.text = "Start Ranging"
            relayStatus.text = "Stopped · prepare a new session to restart"
        }
    }

    private fun startSession(): Boolean {
        val session = pairing.readySession ?: return false
        val enteredCode = peer.text.toString().trim()
        var namedPeers = emptyList<String>()
        val parameters = try {
            val controller = (if (currentRole == "controller") pairing.localCode.orEmpty() else enteredCode).split('/')
            val responderCodes = if (currentRole == "responder") listOf(pairing.localCode.orEmpty())
                else enteredCode.split(',')
            val multicastTags = listOf("M", "M6", "M21", "M22", "M26")
            val unicastTags = listOf("U6", "U21", "U22", "U26")
            val multicast = controller.firstOrNull() in multicastTags || responderCodes.size > 1
            val allowedResponderCount = if (multicast && currentRole == "controller") 2..3 else 1..1
            require(controller.size == 6 &&
                (controller[0] == "C" || controller[0] in multicastTags || controller[0] in unicastTags) &&
                responderCodes.size in allowedResponderCount) {
                "Enter the opposite role’s complete code"
            }
            val profile = if (multicast) RangingParameters.CONFIG_PROVISIONED_MULTICAST_DS_TWR else PROFILE
            require(profile in session.rangingCapabilities.supportedConfigIds) {
                "This phone does not advertise provisioned multicast"
            }
            val controllerAddress = parseAddress(controller[1])
            val responderAddresses = responderCodes.map { code ->
                val parts = code.split('/')
                require(parts.size == 2 &&
                    (parts[0] == "R" || (multicast || demoPrepared) && parts[0] in listOf("R21", "R22", "R26", "R6"))) {
                    "Enter complete responder codes"
                }
                parseAddress(parts[1])
            }
            require(responderAddresses.none { it.contentEquals(controllerAddress) } &&
                responderAddresses.indices.all { i ->
                    (0 until i).none { j -> responderAddresses[i].contentEquals(responderAddresses[j]) }
                }) {
                "Peers must be distinct devices"
            }
            val channel = controller[2].toInt()
            val preamble = controller[3].toInt()
            val sessionId = controller[4].toInt()
            require(channel in session.rangingCapabilities.supportedChannels && preamble in 1..32 && sessionId > 0) {
                "Unsupported channel, preamble or session ID"
            }
            if (multicast || demoPrepared) namedPeers = if (currentRole == "responder") {
                listOf(when (controller[0]) {
                    "M6", "U6" -> "Galaxy Z Fold3"
                    "M21", "U21" -> "Galaxy S21 Ultra"
                    "M22", "U22" -> "Galaxy S22 Ultra"
                    "M26", "U26" -> "Galaxy S26 Ultra"
                    else -> "Controller"
                })
            } else responderCodes.mapIndexed { index, code ->
                when (code.substringBefore('/')) {
                    "R21" -> "Galaxy S21 Ultra"
                    "R22" -> "Galaxy S22 Ultra"
                    "R26" -> "Galaxy S26 Ultra"
                    "R6" -> "Galaxy Z Fold3"
                    else -> "Responder ${index + 1}"
                }
            }
            val remoteAddresses = if (currentRole == "controller") responderAddresses else listOf(controllerAddress)
            RangingParameters(profile, sessionId, 0, parseHex(controller[5], 16), null,
                if (currentRole == "responder") UwbComplexChannel(channel, preamble) else null,
                remoteAddresses.map(UwbDevice::createForAddress), if (frequentUwb)
                    RangingParameters.RANGING_UPDATE_RATE_FREQUENT else RangingParameters.RANGING_UPDATE_RATE_AUTOMATIC,
                slotDurationMillis = if (multicast) multicastSlotMs else RangingParameters.RANGING_SLOT_DURATION_2_MILLIS)
        } catch (error: IllegalArgumentException) {
            status.text = "Invalid peer code · ${error.message}"
            return false
        }
        val multicast = parameters.uwbConfigType == RangingParameters.CONFIG_PROVISIONED_MULTICAST_DS_TWR
        val oneShot = demoOneShot && currentRole == "controller"
        val oneShotPeers = mutableSetOf<Int>()
        val rounds = if (multicast) {
            val code = (if (currentRole == "controller") pairing.localCode.orEmpty() else enteredCode).split('/')
            val key = parseHex(code[5], 16)
            try { MulticastRoundSync(code[4].toInt(), key) } finally { key.fill(0) }
        } else null
        multicastRounds = rounds
        multicastCheckpoint = null
        multicastObservedCallbacks = 0
        pairing.start(enteredCode)
        val rateTrace = if (recordUwbRate) {
            val rateMode = if (frequentUwb) "frequent" else "automatic"
            val traceMode = if (multicast) "multicast-${parameters.slotDurationMillis}ms-$rateMode" else rateMode
            UwbRateTrace(traceMode, SystemClock.elapsedRealtimeNanos()).also { trace ->
                uwbRateTrace = trace
                scope.launch {
                    delay(55_000)
                    if (uwbRateTrace === trace) uwbRateTrace = null
                    val data = trace.snapshot()
                    val directory = java.io.File(filesDir, "uwb-rate-bench")
                    runCatching {
                        withContext(Dispatchers.IO) {
                            directory.mkdirs()
                            java.io.File(directory, "${trace.mode}-${trace.startedNs}.csv").writeText(data)
                        }
                    }.onSuccess {
                        Log.i("LSMESHRate", "CAPTURE_SAVED mode=${trace.mode} start_ns=${trace.startedNs}")
                    }.onFailure { Log.e("LSMESHRate", "Could not save rate trace", it) }
                }
            }
        } else null
        val caps = session.rangingCapabilities
        if (BuildConfig.AOA_BENCH) {
            Log.i("LSMESHAoa", "role=$currentRole profile=${parameters.uwbConfigType} " +
                "aoaDisabled=${parameters.isAoaDisabled} azimuthSupported=${caps.isAzimuthalAngleSupported} " +
                "elevationSupported=${caps.isElevationAngleSupported}")
        }
        start.isEnabled = false
        stop.isEnabled = true
        peer.isEnabled = false
        status.text = "Waiting for peer · $currentRole"
        metrics.text = "— m   ·   — Hz"
        data class LivePeerReading(val meters: Float, val receivedNs: Long, val count: Int,
                                   val measurementNs: Long = receivedNs, val aoa: org.json.JSONObject? = null)
        val liveReads = arrayOfNulls<LivePeerReading>(namedPeers.size)
        fun renderMulticast(nowNs: Long) {
            metrics.text = namedPeers.mapIndexed { index, name ->
                val row = liveReads[index]
                when {
                    row == null -> "$name · waiting"
                    nowNs - row.receivedNs > 2_000_000_000L -> "$name · stale · ${row.count} samples"
                    else -> String.format(Locale.US, "%s · %.2f m · live · %d samples", name, row.meters, row.count) + angleSummary(row.aoa)
                }
            }.joinToString("\n")
        }
        suspend fun publishDemoDistances(nowNs: Long) {
            if (!demoPrepared) return
            val data = org.json.JSONArray()
            namedPeers.forEachIndexed { index, name ->
                val reading = liveReads[index] ?: return@forEachIndexed
                if (nowNs - reading.receivedNs <= 2_000_000_000L) {
                    data.put(org.json.JSONObject().put("peer", name)
                        .put("meters", reading.meters.toDouble()).put("samples", reading.count)
                        .put("measurementNs", reading.measurementNs)
                        .put("receivedMonotonicMs", reading.receivedNs / 1_000_000)
                        .put("aoa", reading.aoa))
                }
            }
            writeDemoSnapshot(nowNs, data, "held")
        }
        if (multicast) renderMulticast(SystemClock.elapsedRealtimeNanos())
        val times = ArrayDeque<Long>()
        var sequence = 0
        val demoPeer = fieldPreparedPeer ?: namedPeers.singleOrNull()
        var fieldReading: LivePeerReading? = null
        val angleCounts = mutableMapOf<Int, IntArray>()
        job = scope.launch {
            val dashboardPublisher = if (demoPrepared && multicast && currentRole == "controller" &&
                BuildConfig.DEBUG && BuildConfig.GATEWAY_BENCH) launch {
                var nextPeer = 0
                var sampleSequence = 0
                while (isActive) {
                    delay(1_450)
                    val link = s22TimingLink ?: continue
                    if (!meshDashboardEnabled || namedPeers.isEmpty()) continue
                    val slot = nextPeer++ % namedPeers.size
                    val peerId = when (namedPeers[slot]) {
                        "Galaxy S22 Ultra" -> 22
                        "Galaxy Z Fold3" -> 6
                        else -> continue
                    }
                    val reading = liveReads[slot] ?: continue
                    val packet = RelayDashboardPayload.range(26, peerId, reading.meters,
                        reading.measurementNs, SystemClock.elapsedRealtimeNanos(), sampleSequence++) ?: continue
                    try {
                        link.sendPacket(packet)
                    } catch (_: java.io.IOException) {
                        Log.i("LSMESHFusion", "Multicast range BLE write failed")
                    }
                }
            } else null
            val freshness = launch {
                while (true) {
                    delay(750)
                    if (multicast) {
                        renderMulticast(SystemClock.elapsedRealtimeNanos())
                        publishDemoDistances(SystemClock.elapsedRealtimeNanos())
                        continue
                    }
                    val namedPeer = demoPeer
                    val reading = fieldReading
                    val now = SystemClock.elapsedRealtimeNanos()
                    if (demoPrepared && namedPeer != null && reading != null && now - reading.receivedNs <= 2_000_000_000L) {
                        val data = org.json.JSONArray().put(org.json.JSONObject().put("peer", namedPeer)
                            .put("meters", reading.meters.toDouble()).put("samples", reading.count)
                            .put("measurementNs", reading.measurementNs)
                            .put("receivedMonotonicMs", reading.receivedNs / 1_000_000)
                            .put("aoa", reading.aoa))
                        writeDemoSnapshot(now, data, if (fieldPreparedPeer != null) "pair-held" else "held")
                    }
                    val last = times.peekLast() ?: continue
                    if (SystemClock.elapsedRealtimeNanos() - last > 2_000_000_000L) {
                        metrics.text = "— m   ·   — Hz"
                        status.text = "Waiting for a fresh callback · $currentRole"
                        fieldPreparedPeer?.let { relayStatus.text = "Waiting for a fresh range from $it" }
                        if (relayJob?.isActive == true && relayStage == "ranging" && !relayUserStopped) {
                            setRelayStatus("Waiting for fresh UWB readings")
                        }
                    }
                }
            }
            val standbyProbe = if (multicast && probeStandbyScope) launch {
                delay(10_000)
                val role = if (currentRole == "controller") "responder" else "controller"
                try {
                    val (standby, _) = createLocalPair(role)
                    val available = parameters.uwbConfigType in standby.rangingCapabilities.supportedConfigIds
                    val addressChanged = !standby.localAddress.address.contentEquals(session.localAddress.address)
                    Log.i("LSMESHSlot", "STANDBY_SCOPE role=$role multicast=$available distinct_address=$addressChanged")
                    awaitCancellation() // Retain the scope during the held-session probe.
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.i("LSMESHSlot", "STANDBY_SCOPE_FAILED role=$role class=${error.javaClass.simpleName}")
                }
            } else null
            val roundPublication = if (rounds != null && currentRole == "controller") launch {
                while (isActive) {
                    delay(5_000)
                    val link = sharedMeshLink() ?: continue
                    for (target in listOf(6, 22)) {
                        val packet = rounds.checkpoint(target) ?: continue
                        val publishedRound = rounds.observed
                        try {
                            link.sendPacket(packet)
                            Log.i("LSMESHRound", "CHECKPOINT_QUEUED target=$target round=$publishedRound")
                        } catch (_: TimeoutCancellationException) {
                            Log.i("LSMESHRound", "CHECKPOINT_WRITE_TIMEOUT target=$target")
                        } catch (_: java.io.IOException) {
                            Log.i("LSMESHRound", "CHECKPOINT_WRITE_FAILED target=$target")
                        }
                    }
                }
            } else null
            try {
                val terminal = session.prepareSession(parameters).first { result ->
                    when (result) {
                        is RangingResult.RangingResultPosition -> {
                            val now = SystemClock.elapsedRealtimeNanos()
                            val distance = result.position.distance?.value
                            val valid = distance != null && distance.isFinite() && distance >= 0f && distance < 655f
                            if (valid) wifiRange = now to distance
                            if (valid && relayJob?.isActive == true && relayStage == "ranging") {
                                val native = result.position.elapsedRealtimeNanos
                                val captured = if (native in 1..now) native else now
                                meshDashboardRange = captured to distance
                            }
                            val peerIndex = parameters.peerDevices.indexOfFirst {
                                it.address.address.contentEquals(result.device.address.address)
                            } + 1
                            if (uwbRateTrace === rateTrace) {
                                rateTrace?.range(now, result.position.elapsedRealtimeNanos, valid, peerIndex)
                            }
                            val native = result.position.elapsedRealtimeNanos
                            val aoa = result.position.antennaAngles(caps, parameters.isAoaDisabled, now)
                            if (BuildConfig.AOA_BENCH) {
                                val counts = angleCounts.getOrPut(peerIndex) { IntArray(3) }
                                counts[0]++
                                if (aoa?.optBoolean("azimuthValid") == true) counts[1]++
                                if (aoa?.optBoolean("elevationValid") == true) counts[2]++
                                if (counts[0] == 1 || counts[0] % 25 == 0) {
                                    Log.i("LSMESHAoa", "role=$currentRole peerIndex=$peerIndex reports=${counts[0]} " +
                                        "azimuthReports=${counts[1]} elevationReports=${counts[2]}")
                                }
                            }
                            if (oneShot) {
                                if (valid && peerIndex in 1..namedPeers.size && oneShotPeers.add(peerIndex)) {
                                    val started = demoStartedNs ?: now
                                    Log.i("LSMeshTiming", "sample peer=${namedPeers[peerIndex - 1]} n=1 " +
                                        "start_ns=$started measurement_ns=${result.position.elapsedRealtimeNanos} callback_ns=$now")
                                }
                                return@first oneShotPeers.size == parameters.peerDevices.size
                            }
                            if (multicast) {
                                if (distance != null && valid && peerIndex in 1..liveReads.size) {
                                    val slot = peerIndex - 1
                                    if (liveReads[slot] == null) demoStartedNs?.let { started ->
                                        Log.i("LSMESHDemo", "FIRST peer=${namedPeers[slot]} ms=${(now - started) / 1_000_000}")
                                    }
                                    liveReads[slot] = LivePeerReading(distance, now,
                                        (liveReads[slot]?.count ?: 0) + 1, if (native in 1..now) native else now, aoa)
                                    val count = liveReads[slot]?.count ?: 0
                                    if (BuildConfig.DEBUG && BuildConfig.GATEWAY_BENCH && demoPrepared &&
                                        count in 1..150) demoStartedNs?.let { startNs ->
                                        Log.i("LSMeshTiming", "sample peer=${namedPeers[slot]} n=$count " +
                                            "start_ns=$startNs measurement_ns=$native callback_ns=$now")
                                    }
                                    renderMulticast(now)
                                    if (demoPrepared) relayStatus.text =
                                        "Ranging · ${liveReads.count { it != null }} / ${namedPeers.size} peers seen"
                                    multicastObservedCallbacks++
                                    val omit = multicastDropTest && currentRole == "responder" &&
                                        multicastObservedCallbacks % 31 == 16
                                    if (omit) Log.i("LSMESHRound", "MATCH_SAMPLE_OMITTED callback=$multicastObservedCallbacks")
                                    else rounds?.observe(result.position.elapsedRealtimeNanos)
                                    val index = if (currentRole == "controller") rounds?.observed else multicastCheckpoint?.round
                                    status.text = "Multicast ranging · observed round ${index ?: "sync pending"}"
                                }
                                return@first false
                            }
                            if (distance != null && distance.isFinite() && distance >= 0f) {
                                if (relayJob?.isActive == true && valid) relayStartRequestNs?.let { started ->
                                    Log.i("LSMESHRelay", "First valid after Start ms=${(now - started) / 1_000_000}")
                                    relayStartRequestNs = null
                                }
                                while (times.isNotEmpty() && now - times.first > 2_000_000_000L)
                                    times.removeFirst()
                                times.addLast(now)
                                val span = now - times.first
                                val rate = if (span > 0) (times.size - 1) * 1e9 / span else 0.0
                                if (sequence == 0) {
                                    csv.clear()
                                    csv.appendLine(HEADER)
                                    fusionCsv.clear()
                                    fusionCsv.appendLine(IndoorPositionEnvelope.CSV_HEADER)
                                }
                                sequence++
                                csv.appendLine(String.format(Locale.US, "%s,%d,%d,%s,%.6f,%.3f,phone",
                                    Instant.now(), now, sequence, currentRole, distance, rate))
                                val frame = fusionInputs.onRange(FusionInputReplay.RangeConstraint(sequence, distance.toDouble(), now))
                                val result = fusionEngine.process(frame)
                                lastMeasuredRange = distance.toDouble() to now
                                meshStartNs?.let { requested ->
                                    Log.i("LSMESHClock", "FIRST_VALID callback_ns=$now startup_ms=${(now-requested)/1_000_000} distance_m=$distance")
                                    meshStartNs = null
                                }
                                if (relayJob?.isActive == true && relayStage == "ranging" && !relayUserStopped) {
                                    setRelayStatus("Ranging")
                                }
                                if (isRelayResponder() &&
                                    result.quality == IndoorPositionEnvelope.Quality.GPS_REFERENCED) {
                                    lastReferenceFix = RelayPose.fromEstimate(result)
                                }
                                if (relayPoseEnabled.isChecked && now - lastRelayPoseNs >= 10_000_000_000L) {
                                    val output = relayPoseOutput
                                    val pose = RelayPose.fromEstimate(result)
                                    wifiPose = pose
                                    val outgoing = if (isRelayResponder() && pose != null) {
                                        val previous = lastReferenceFix
                                        val ageAtFix = previous?.inputAgeNs
                                        if (previous != null && ageAtFix != null) previous.copy(sequence = pose.sequence,
                                            sourceElapsedNs = now, inputAgeNs = now - previous.sourceElapsedNs + ageAtFix)
                                        else pose
                                    } else pose
                                    if (output != null) outgoing?.let {
                                        if (output.trySend(it).isSuccess) lastRelayPoseNs = now
                                    }
                                }
                                fusionCsv.appendLine(result.toCsvRow())
                                fusionExport.isEnabled = true
                                val available = frame.inputs.values.count { it.decision == FusionInputReplay.Decision.ACCEPTED }
                                fusionStatus.text = when (result.quality) {
                                    IndoorPositionEnvelope.Quality.INSUFFICIENT_SPATIAL_REFERENCE ->
                                        "Indoor position unavailable · $available fresh input streams · spatial reference required"
                                    IndoorPositionEnvelope.Quality.GPS_REFERENCED ->
                                        "GPS-referenced local position · ±%.1f m horizontal accuracy budget"
                                            .format(Locale.US, result.uncertainty?.horizontalMeters)
                                    IndoorPositionEnvelope.Quality.ESTIMATED -> "Local position estimated"
                                }
                                export.isEnabled = true
                                val fieldPeer = demoPeer
                                if (fieldPeer != null && valid) {
                                    fieldReading = LivePeerReading(distance, now, (fieldReading?.count ?: 0) + 1,
                                        if (native in 1..now) native else now, aoa)
                                    fieldStartRequestNs?.let {
                                        Log.i("LSMESHRelay", "Prepared field first valid ms=${(now - it) / 1_000_000}")
                                        fieldStartRequestNs = null
                                    }
                                    relayStatus.text = "Ranging · $fieldPeer"
                                }
                                metrics.text = if (fieldPeer == null)
                                    String.format(Locale.US, "%.2f m   ·   %.1f Hz", distance, rate)
                                else String.format(Locale.US, "%s · %.2f m · %.1f Hz", fieldPeer, distance, rate)
                                metrics.append(angleSummary(aoa))
                                status.text = "Ranging · $currentRole · $sequence samples"
                            }
                            false
                        }
                        is RangingResult.RangingResultInitialized -> {
                            status.text = "Session initialized · Waiting for distance"
                            false
                        }
                        is RangingResult.RangingResultFailure, is RangingResult.RangingResultPeerDisconnected -> true
                    }
                }
                val reason = when (terminal) {
                    is RangingResult.RangingResultFailure -> terminal.reason
                    is RangingResult.RangingResultPeerDisconnected -> terminal.reason
                    else -> 0
                }
                endRanging(if (oneShot && terminal is RangingResult.RangingResultPosition)
                    "Bench turn complete" else "Session ended · UWB reason $reason")
            } catch (error: CancellationException) {
                throw error
            } catch (error: LinkageError) {
                logSessionFailure("ranging compatibility", error)
                endRanging("UWB compatibility error · ${error.javaClass.simpleName}")
            } catch (error: Exception) {
                logSessionFailure("ranging", error)
                endRanging("Ranging failed · ${error.javaClass.simpleName}")
            } finally {
                dashboardPublisher?.cancel()
                freshness.cancel()
                standbyProbe?.cancel()
                roundPublication?.cancel()
                if (multicastRounds === rounds) multicastRounds = null
            }
        }
        return true
    }

    private suspend fun writeDemoSnapshot(nowNs: Long, data: org.json.JSONArray, mode: String, generation: Int? = null,
                                          snapshot: android.util.AtomicFile = demoSnapshot) {
        val message = org.json.JSONObject().put("writtenMonotonicMs", nowNs / 1_000_000)
            .put("readings", data).put("mode", mode)
        if (generation != null) message.put("generation", generation)
        withContext(Dispatchers.IO) {
            synchronized(snapshot) {
                val stream = try { snapshot.startWrite() } catch (_: java.io.IOException) {
                    return@synchronized
                }
                try {
                    stream.write(message.toString().toByteArray(Charsets.UTF_8))
                    snapshot.finishWrite(stream)
                } catch (_: java.io.IOException) {
                    snapshot.failWrite(stream)
                }
            }
        }
    }

    private fun endRanging(message: String) {
        val demo = clearDemo()
        clearFieldPreparedPair()
        relayStop?.let {
            if (!it.isCompleted && !relayUserStopped) {
                relayNeedsRecovery = true
                setRelayStatus("Recovering the Heltec connection")
            }
            it.complete(Unit)
        }
        val automatic = bluetoothLink != null
        pairing.stop()
        job?.cancel()
        closeBluetoothRun()
        val next = if (automatic) "Start another Bluetooth run on both phones to exchange fresh codes."
            else "Prepare a new pairing on both phones to range again."
        status.text = "$message. Codes kept for reference. $next"
        clearRangeDisplay()
        prepare.text = "Prepare new pairing"
        prepare.isEnabled = true
        start.isEnabled = false
        stop.isEnabled = false
        peer.isEnabled = false
        if (demo) resetPairing(message)
    }

    private fun resetPairing(message: String) {
        clearDemo()
        clearFieldPreparedPair()
        job?.cancel()
        closeBluetoothRun()
        pairing.reset()
        local.setText("")
        local.transformationMethod = PasswordTransformationMethod.getInstance()
        reveal.isEnabled = false
        peer.setText("")
        status.text = message
        clearRangeDisplay()
        role.isEnabled = true
        prepare.text = "Prepare session"
        prepare.isEnabled = true
        start.isEnabled = false
        stop.isEnabled = false
        reset.isEnabled = false
        peer.isEnabled = true
    }

    private fun clearRangeDisplay() {
        wifiRange = null
        wifiPose = null
        meshDashboardRange = null
        lastMeasuredRange = null
        if (::peerReferenceStatus.isInitialized) peerReferenceStatus.text = "Waiting for S22 GPS reference"
        metrics.text = "— m   ·   — Hz"
        fusionStatus.text = "Indoor position unavailable · spatial reference required"
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 941) {
            val status = awareStatus
            awareStatus = null
            if (status != null && results.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                activateAware(status)
            } else {
                status?.text = "Nearby devices permission is required for Wi-Fi Aware"
            }
            return
        }
        if (requestCode == 6) {
            val action = permissionAction
            permissionAction = null
            if (AUTO_PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) action?.invoke()
            else {
                bluetoothStatus.text = "Nearby devices and UWB permissions are required."
                setRelayStatus("Nearby devices and UWB permissions are required.")
            }
            return
        }
        if (requestCode == 4) {
            if (NODE_PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
                (nodeAction ?: { nodeMonitor.start() }).invoke()
            } else nodeMonitor.stop("Nearby devices permission required for node telemetry")
            nodeAction = null
            return
        }
        if (requestCode == 3) {
            startRawCapture(includeLocation = true)
            return
        }
        if (requestCode != 1) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) prepareSession()
        else status.text = "UWB ranging permission denied"
    }

    private fun withNodePermissions(action: () -> Unit) {
        if (NODE_PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) action()
        else {
            nodeAction = action
            requestPermissions(NODE_PERMISSIONS, 4)
        }
    }

    private fun withBluetoothPermissions(action: () -> Unit) {
        if (AUTO_PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) action()
        else {
            permissionAction = action
            requestPermissions(AUTO_PERMISSIONS, 6)
        }
    }

    private fun isRelayResponder() = android.os.Build.MODEL == "SM-S908U"

    private fun isFoldBench() = BuildConfig.GATEWAY_BENCH && android.os.Build.MODEL == "SM-F926U"

    private fun heltecRangingActive() = !isFoldBench() && relayJob?.isActive == true

    private fun relayNodeName(): String? = when (android.os.Build.MODEL) {
        "SM-S908U" -> if (BuildConfig.GATEWAY_BENCH) "LSMESH-22" else "LSMESH-08"
        "SM-S948U1" -> if (BuildConfig.GATEWAY_BENCH) "LSMESH-26" else "LSMESH-09"
        "SM-F926U" -> if (isFoldBench()) "LSMESH-06" else null
        else -> null
    }

    @SuppressLint("MissingPermission")
    private fun approveRelayNode() {
        if (relayJob?.isActive == true) return
        val expected = relayNodeName() ?: return run { relayStatus.text = "This phone has no bench node assignment." }
        openRelayPicker(expected)
    }

    @SuppressLint("MissingPermission")
    private fun openRelayPicker(expected: String, awaitApprovedBoard: Boolean = false) {
        if (nodeMonitor.active) nodeMonitor.stop()
        val approved = approvedPeerPrefs.getString("relay-node", null)
        relayStatus.text = "Looking for nearby LSMESH boards"
        val reconnect: (() -> Unit)? = if (awaitApprovedBoard) {
            {
                if (!relayUserStopped && relayJob?.isActive != true) startRelayRun(resumeFromPicker = true)
            }
        } else null
        nodeMonitor.selectRelayNode(expected, approved, approvedPeerPrefs.getString("relay-authenticated-node", null),
            reconnect) { device ->
            if (relayJob?.isActive == true) return@selectRelayNode
            if (device.address == approved && device.bondState == BluetoothDevice.BOND_BONDED) {
                approvedPeerPrefs.edit().putString("relay-node-assignment", expected).apply()
                val action = "Start Ranging"
                relayStatus.text = "$expected approval retained. Tap $action."
                return@selectRelayNode
            }
            AlertDialog.Builder(this).setTitle("Approve this $expected board?")
                .setMessage("Recovery will use this board once Android confirms the bond.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Approve") { _, _ ->
                    if (device.bondState == BluetoothDevice.BOND_BONDED || device.createBond()) {
                        approvedPeerPrefs.edit().putString("relay-node", device.address)
                            .putString("relay-node-assignment", expected).apply()
                        val action = "Start Ranging"
                        relayStatus.text = "Complete any Android Bluetooth prompt, then tap $action."
                    } else relayStatus.text = "Bluetooth bonding could not start for $expected."
                }.show()
        }
    }

    private fun editRelaySecret() {
        if (relayJob?.isActive == true) return
        val input = EditText(this).apply {
            hint = "64 hexadecimal characters"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val dialog = AlertDialog.Builder(this).setTitle("Set the same random secret on both phones")
            .setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null).create()
        checkNotNull(dialog.window).addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val bytes = runCatching { parseHex(input.text.toString().trim(), 32) }.getOrNull()
                if (bytes == null) {
                    input.error = "Enter a 32-byte random secret as 64 hexadecimal characters"
                    return@setOnClickListener
                }
                val saved = runCatching {
                    relayKeyStore().setEntry(RELAY_KEY, KeyStore.SecretKeyEntry(SecretKeySpec(bytes, "AES")),
                        KeyProtection.Builder(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setRandomizedEncryptionRequired(false).build())
                }.isSuccess
                bytes.fill(0)
                input.text.clear()
                relayStatus.text = if (saved) "Heltec secret saved in Android Keystore" else "Could not save Heltec secret"
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun relayKeyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun requestRelayStop() {
        relayUserStopped = true
        setRelayStatus("Stopping")
        relayButton.isEnabled = false
        val signal = relayStop
        if (signal == null) relayJob?.cancel()
        else {
            signal.complete(Unit)
            if (pairing.phase == RangingPairing.Phase.RANGING) endRanging("Heltec ranging stopped")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRelayRun(resumeFromPicker: Boolean = false, preflight: Boolean = false) {
        if ((!isFoldBench() && pairing.phase == RangingPairing.Phase.RANGING) ||
            bluetoothLink != null || relayJob?.isActive == true) return
        val name = relayNodeName()
        val address = approvedPeerPrefs.getString("relay-node", null)
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            relayStatus.text = "Bluetooth is off. The existing node approval is saved."
            return
        }
        val approvedAssignment = approvedPeerPrefs.getString("relay-node-assignment", null)
        val node = adapter.bondedDevices.firstOrNull {
            it.address == address && it.bondState == BluetoothDevice.BOND_BONDED &&
                name != null && (approvedAssignment == name || it.name == name)
        }
        if (isFoldBench() && node != null) {
            startFoldTelemetry(node)
            return
        }
        val secret = runCatching { relayKeyStore().getKey(RELAY_KEY, null) as? SecretKey }.getOrNull()
        if (node == null || secret == null) {
            relayStatus.text = when {
                address == null -> "Approve the assigned Heltec node once."
                node == null -> "The approved node is missing from Android Bluetooth bonds."
                else -> "Set the phone-to-phone pairing secret."
            }
            if (!resumeFromPicker && node == null && name != null) {
                withNodePermissions { openRelayPicker(name) }
            }
            return
        }
        if (!resumeFromPicker && nodeMonitor.active) nodeMonitor.stop()
        resetPairing("Preparing Heltec UWB")
        val controller = !isRelayResponder()
        relayUserStopped = false
        relayPreflightActive = preflight
        relayStartRequestNs = if (preflight) null else SystemClock.elapsedRealtimeNanos()
        relayResetRequested = false
        relayNeedsRecovery = false
        relayStatus.text = "Connecting to $name"
        relayButton.text = "Stop Ranging"
        relayJob = scope.launch {
            var offerPicker = false
            try {
                for (attempt in 0..2) {
                    val wire = RelayControl(secret, controller)
                    try {
                        relayStage = "GATT"
                        withTimeout(15_000) {
                            while (!adapter.isEnabled) delay(500)
                        }
                        check(node.bondState == BluetoothDevice.BOND_BONDED) { "Approved board bond unavailable" }
                        suspend fun rangeOn(link: RelayGattLink) {
                            do {
                                runRelaySession(link, wire, controller, resumeFromPicker, preflight)
                            } while (!controller && !preflight && isActive && !relayUserStopped)
                        }
                        val timingStatus = dedicatedTimingStatus
                        val timingButton = dedicatedTimingButton
                        val nodeId = name?.substringAfter('-')?.toIntOrNull()
                        if (timingStatus != null && timingButton != null && nodeId != null) {
                            if (s22TimingJob?.isActive != true) {
                                startDedicatedTiming(nodeId, timingStatus, timingButton, forRanging = true)
                            }
                            val shared = withTimeout(15_000) {
                                var candidate = s22TimingLink?.takeIf { it.boardAddress == node.address }
                                while (candidate == null) {
                                    if (s22TimingJob?.isActive != true) throw java.io.IOException("Approved timing link unavailable")
                                    delay(100)
                                    candidate = s22TimingLink?.takeIf { it.boardAddress == node.address }
                                }
                                candidate
                            }
                            Log.i("LSMESHRelay", "Reusing approved timing link node=$nodeId")
                            shared.withRelayWire(wire) { rangeOn(shared) }
                        } else {
                            RelayGattLink(this@MainActivity, node, wire).use { link ->
                                link.awaitReady()
                                rangeOn(link)
                            }
                        }
                        if (preflight || !relayNeedsRecovery || relayUserStopped) break
                    } catch (error: Exception) {
                        Log.i("LSMESHRelay", "Recovery attempt ${attempt + 1}: $relayStage / ${error.javaClass.simpleName}")
                        if (error is CancellationException && error !is TimeoutCancellationException) throw error
                        if (relayUserStopped) break
                        if (attempt == 2) throw error
                    }
                    if (attempt == 2) {
                        relayStatus.text = "Heltec recovery attempts exhausted. Tap to try again."
                        offerPicker = relayStage == "GATT"
                        break
                    }
                    relayStop = null
                    relayNeedsRecovery = false
                    resetPairing("Preparing fresh Heltec parameters")
                    relayStatus.text = "Reconnecting to the approved $name"
                    delay(4_000L * (attempt + 1))
                }
            } catch (error: TimeoutCancellationException) {
                relayStatus.text = "Heltec UWB timed out. Check both boards and the responder."
                offerPicker = relayStage == "GATT"
            } catch (error: CancellationException) {
                relayStatus.text = "Heltec UWB canceled"
                throw error
            } catch (_: Exception) {
                relayStatus.text = "Heltec UWB exchange failed. Check the approved node and pairing secret."
                offerPicker = relayStage == "GATT"
            } catch (_: LinkageError) {
                relayStatus.text = "Android UWB compatibility error"
            } finally {
                preparedStart = null
                relayPreflightActive = false
                relayStartRequestNs = null
                relayStop = null
                if (pairing.phase == RangingPairing.Phase.RANGING) endRanging("Heltec UWB ended")
                else if (pairing.phase == RangingPairing.Phase.READY) resetPairing("Heltec pairing ended")
                relayButton.text = "Start Ranging"
                relayButton.isEnabled = true
                if (relayResetRequested) {
                    relayResetRequested = false
                    resetPairing("Session pairing cleared")
                    setRelayStatus("Session pairing cleared. Saved node approval retained.")
                } else if (relayUserStopped) setRelayStatus("Stopped")
                if (offerPicker && !resumeFromPicker && !relayUserStopped && name != null && !isFinishing) {
                    withNodePermissions { openRelayPicker(name, awaitApprovedBoard = true) }
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runRelaySession(link: RelayGattLink, wire: RelayControl, controller: Boolean,
                                       resumeFromPicker: Boolean, preflight: Boolean) {
        val context: ByteArray
        var responderReady: List<ByteArray>? = null
        var receivedConfig: ByteArray? = null
        relayStage = "authenticated challenge"
        currentRole = if (controller) "controller" else "responder"
        if (controller) {
            val controllerToken = wire.token()
            relayStatus.text = "Waiting for S22 responder"
            context = withTimeout(42_000) {
                var challenge: ByteArray? = null
                while (challenge == null) {
                    link.send(RelayType.HELLO, controllerToken)
                    challenge = withTimeoutOrNull(8_000) {
                        receiveRelay(link, RelayType.CHALLENGE, controllerToken, false)
                    }
                }
                challenge
            }
            require(context.size == RelayControl.TOKEN_SIZE * 2)
            relayStage = "controller UWB prepare"
            job?.join()
            val (session, code) = createLocalPair()
            relayStage = "authenticated readiness"
            val config = context + code.encodeToByteArray()
            val configPackets = wire.encode(RelayType.CONFIG, config)
            val compactPackets = if (link === s22TimingLink) {
                wire.encode(if (preflight) RelayType.PREPARE_CONFIG else RelayType.COMPACT_CONFIG,
                    CompactRelayConfig.encode(context, code))
            } else null
            Log.i("LSMESHRelay", "Controller challenge accepted; sending configuration")
            val readinessTimeout = if (BuildConfig.GATEWAY_BENCH) 100_000L else 40_000L
            val retryInterval = if (BuildConfig.GATEWAY_BENCH) 14_000L else 9_000L
            val response = withTimeout(readinessTimeout) {
                var ready: ByteArray? = null
                var sent = 0
                while (ready == null) {
                    val packets = if (preflight) checkNotNull(compactPackets)
                    else if (sent++ % 3 == 2) configPackets else compactPackets ?: configPackets
                    Log.i("LSMESHRelay", "Queueing controller configuration fragments=${packets.size}")
                    link.sendPackets(packets)
                    ready = withTimeoutOrNull(retryInterval) {
                        receiveRelay(link, if (preflight) RelayType.PREPARED else RelayType.READY, context)
                    }
                }
                ready
            }
            Log.i("LSMESHRelay", "Controller accepted responder readiness")
            if (preflight) {
                val startSignal = CompletableDeferred<Unit>()
                preparedStart = startSignal
                relayStatus.text = "Prepared · tap Start Ranging within 20 s"
                relayButton.text = "Start Ranging"
                Log.i("LSMESHRelay", "Controller preflight prepared")
                try {
                    if (withTimeoutOrNull(20_000) { startSignal.await(); true } != true) {
                        relayStatus.text = "Preparation expired"
                        return
                    }
                } finally { preparedStart = null }
                link.send(RelayType.COMMIT, CompactRelayConfig.commitToken(context))
            }
            startRelayedPair(session, code, response.decodeToString())
        } else {
            relayStatus.text = "Heltec responder armed"
            val token = receiveRelay(link, RelayType.HELLO, ByteArray(0))
            require(token.size == RelayControl.TOKEN_SIZE)
            context = token + wire.token()
            link.send(RelayType.CHALLENGE, context)
            relayStage = "waiting for controller configuration"
            Log.i("LSMESHRelay", "Responder challenge sent")
            val configTimeout = if (BuildConfig.GATEWAY_BENCH) 85_000L else 25_000L
            val configType = if (preflight) RelayType.PREPARE_CONFIG else RelayType.CONFIG
            val config = withTimeoutOrNull(configTimeout) { receiveRelay(link, configType, context) }
                ?: return
            Log.i("LSMESHRelay", "Responder configuration accepted")
            receivedConfig = config
            relayStage = "responder UWB prepare"
            job?.join()
            val (session, code) = createLocalPair()
            if (preflight) {
                relayStatus.text = "Prepared · waiting for S26 Start"
                relayButton.text = "Cancel preparation"
                link.send(RelayType.PREPARED, context + code.encodeToByteArray())
                Log.i("LSMESHRelay", "Responder preflight prepared")
                if (withTimeoutOrNull(36_000) {
                    receiveRelay(link, RelayType.COMMIT, CompactRelayConfig.commitToken(context))
                } == null) {
                    relayStatus.text = "Preparation expired"
                    return
                }
                if (relayUserStopped) return
                relayButton.text = "Stop Ranging"
                startRelayedPair(session, code, config.decodeToString())
            } else {
                startRelayedPair(session, code, config.decodeToString())
                responderReady = wire.encode(RelayType.READY, context + code.encodeToByteArray())
                link.sendPackets(responderReady)
            }
            Log.i("LSMESHRelay", "Responder readiness queued")
        }
        val lastReading = lastMeasuredRange?.second
        if (resumeFromPicker) nodeMonitor.dismissRelayPickerAfterReconnect()
        val recent = lastReading != null && SystemClock.elapsedRealtimeNanos() - lastReading <= 2_000_000_000L
        setRelayStatus(if (recent) "Ranging" else "Waiting for fresh UWB readings")
        approvedPeerPrefs.getString("relay-node", null)?.let {
            approvedPeerPrefs.edit().putString("relay-authenticated-node", it).apply()
        }
        relayStage = "ranging"
        val stopSignal = CompletableDeferred<Unit>()
        relayStop = stopSignal
        relayNeedsRecovery = false
        val poses = Channel<RelayPose>(Channel.CONFLATED)
        val repeatReady = Channel<Unit>(Channel.CONFLATED)
        val readyForRepeat = responderReady
        val configForRepeat = receivedConfig
        relayPoseOutput = poses
        lastRelayPoseNs = SystemClock.elapsedRealtimeNanos()
        var heartbeatSequence = 0L
        val inactivityMs = if (BuildConfig.GATEWAY_BENCH) 90_000L else 32_000L
        try {
            if (BuildConfig.GATEWAY_BENCH && relayPoseEnabled.isChecked) {
                sendGatewayPose(link, null)
            }
            coroutineScope {
                val publisher = if (BuildConfig.DEBUG && BuildConfig.GATEWAY_BENCH) launch {
                    var sequence = 0
                    while (isActive) {
                        val now = SystemClock.elapsedRealtimeNanos()
                        val synthetic = syntheticDashboardRequestedNs
                        val packet = if (synthetic != 0L) {
                            syntheticDashboardRequestedNs = 0
                            // Fixed public-area test fixture. This never enters the live estimator.
                            RelayDashboardPayload.syntheticGps(423601000, -710589000, 12000, 350,
                                synthetic, now, sequence++ and 65535)
                        } else if (meshDashboardEnabled) meshDashboardRange?.let { (captured, distance) ->
                            RelayDashboardPayload.range(if (controller) 26 else 22, if (controller) 22 else 26,
                                distance, captured, now, sequence++)
                        } else null
                        try {
                            if (packet != null) link.sendPacket(packet)
                        } catch (_: java.io.IOException) {
                            Log.i("LSMESHFusion", "Dashboard payload write failed")
                        }
                        delay(1800)
                    }
                } else null
                val remote = async {
                    try {
                        receiveRelay(link, if (controller) RelayType.STOPPED else RelayType.STOP, context,
                            inactivityMs = inactivityMs,
                            onRecovery = if (controller) {
                                { if (!relayUserStopped) relayNeedsRecovery = true }
                            } else null,
                            onPose = { writeDashboardPose(it, peerReference = controller) },
                            onConfig = if (configForRepeat == null) null else { config ->
                                if (java.security.MessageDigest.isEqual(config, configForRepeat)) repeatReady.trySend(Unit)
                            })
                    } catch (_: TimeoutCancellationException) {
                        if (controller && !relayUserStopped) relayNeedsRecovery = true
                        null
                    }
                }
                try {
                    var localStop: Boolean? = null
                    while (localStop == null) {
                        localStop = select<Boolean?> {
                            stopSignal.onAwait { true }
                            remote.onAwait { false }
                            if (readyForRepeat != null) repeatReady.onReceive {
                                link.sendPackets(readyForRepeat)
                                null
                            }
                            poses.onReceive { pose ->
                                if (BuildConfig.GATEWAY_BENCH) {
                                    sendGatewayPose(link, pose)
                                }
                                link.send(if (controller) RelayType.POSE else RelayType.PEER_REFERENCE,
                                    context + pose.encode())
                                null
                            }
                            onTimeout(12_000) {
                                val tick = java.nio.ByteBuffer.allocate(8).putLong(++heartbeatSequence).array()
                                link.send(if (controller) RelayType.KEEPALIVE else RelayType.RESPONDER_KEEPALIVE,
                                    context + tick)
                                if (BuildConfig.GATEWAY_BENCH && relayPoseEnabled.isChecked) {
                                    sendGatewayPose(link, null)
                                }
                                null
                            }
                        }
                    }
                    if (localStop || (!controller && remote.await() != null)) {
                        val terminal = when {
                            controller -> RelayType.STOP
                            relayNeedsRecovery && !relayUserStopped -> RelayType.RECOVER
                            else -> RelayType.STOPPED
                        }
                        link.send(terminal, context)
                        if (controller) withTimeout(12_000) { remote.await() }
                    }
                } finally {
                    publisher?.cancel()
                    remote.cancel()
                }
            }
        } finally {
            relayPoseOutput = null
            lastRelayPoseNs = 0L
            poses.close()
            repeatReady.close()
        }
        relayStop = null
        endRanging("Heltec ranging stopped")
        resetPairing("Ready for fresh Heltec parameters")
        relayStatus.text = if (controller || relayUserStopped) "Heltec session stopped" else "Heltec responder armed"
    }

    private fun setRelayStatus(message: String) {
        if (relayStatus.text.toString() != message) relayStatus.text = message
    }

    private fun startRelayedPair(session: UwbClientSessionScope, code: String, peerCode: String) {
        resetPairing("Starting authenticated Heltec session")
        showPreparedPair(session, code)
        peer.setText(peerCode)
        check(startSession()) { "Rejected UWB peer parameters" }
    }

    @SuppressLint("MissingPermission")
    private fun armMeshGrant(input: String?) {
        if (pairing.readySession == null || peer.text.isBlank()) {
            status.text = "Prepare a UWB session and enter the peer code."
            return
        }
        val sharedLink = sharedMeshLink()
        if ((relayJob?.isActive == true || s22TimingJob?.isActive == true) && sharedLink == null) {
            status.text = if (isFoldBench()) "Wait for node 06 telemetry to connect before arming."
                else "Stop the existing Heltec ranging session before arming."
            return
        }
        var grant = input?.let {
            val terms = it.trim().split(Regex("\\s+"))
            val values = terms.mapNotNull { term -> term.toIntOrNull() }
            if (terms.size != 3 || values.size != 3 || values[0] !in 0..255 ||
                values[1] !in 0..255 || values[2] !in 200..10_000) {
                status.text = "Enter epoch and frame (0–255) followed by controller offset in ms (at least 200)."
                return
            }
            MeshStartGrant(values[0], values[1], values[2])
        }
        val nodeId = relayNodeName()?.substringAfter('-')?.toIntOrNull() ?: return
        val controllerId = maxOf(nodeId, meshPeerId)
        val responderId = minOf(nodeId, meshPeerId)
        val initiates = nodeId == controllerId
        val expectedRole = if (initiates) "controller" else "responder"
        if (currentRole != expectedRole) {
            status.text = "Use $expectedRole for the node $nodeId timing bench."
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val address = approvedPeerPrefs.getString("relay-node", null)
        val board = adapter?.bondedDevices?.firstOrNull { it.address == address }
        if (board == null) {
            status.text = "Approve the assigned node before arming."
            return
        }
        val auto = input == null
        val leadFrames = automaticLeadFrames
        if (auto && (automaticGrantUsed || SystemClock.elapsedRealtimeNanos() - preparedAtNs >= 120_000_000_000L)) {
            status.text = "Prepare a fresh UWB session for an automatic grant."
            return
        }
        val controllerCode = (if (initiates) pairing.localCode.orEmpty() else peer.text.toString()).split('/')
        val sessionId = controllerCode.getOrNull(4)?.toIntOrNull()
        val rangingKey = if (auto) runCatching { parseHex(controllerCode.getOrNull(5).orEmpty(), 16) }.getOrNull() else null
        if (auto && (sessionId == null || sessionId <= 0 || rangingKey == null)) {
            rangingKey?.fill(0)
            status.text = "Enter the prepared controller code before automatic scheduling."
            return
        }
        val clocks = Channel<MeshRangingClock>(Channel.CONFLATED)
        val grants = Channel<ByteArray>(8)
        meshStartJob = scope.launch {
            meshStartNs = null
            var dedicatedLink: RelayGattLink? = null
            try {
                status.text = if (auto) "Connecting to receive mesh timing" else
                    "Armed for epoch ${grant?.epoch} frame ${grant?.frame} · $expectedRole"
                val link = if (sharedLink != null) {
                    check(sharedMeshLink() === sharedLink) { "Shared timing link closed" }
                    foldTimingSink = clocks
                    foldGrantSink = grants
                    sharedLink
                } else {
                    RelayGattLink(this@MainActivity, board, null, onMeshClock = { clocks.trySend(it) },
                        onMeshGrant = { grants.trySend(it) }).also {
                        dedicatedLink = it
                        it.awaitReady()
                        it.sendPacket(ByteArray(RelayControl.PACKET_SIZE).apply { this[0] = 0x75 })
                    }
                }
                run {
                    val authenticatedNs = SystemClock.elapsedRealtimeNanos()
                    if (auto) {
                        val clock = withTimeout(12_000) {
                            var sample = clocks.receive()
                            while (sample.node != nodeId || sample.arrivalNs < authenticatedNs || sample.periodUs < 650_000) {
                                sample = clocks.receive()
                            }
                            sample
                        }
                        val key = checkNotNull(rangingKey)
                        val id = checkNotNull(sessionId)
                        if (initiates) {
                            val outgoing = MeshStartGrant(clock.epoch, (clock.frame + leadFrames) % 256, 600,
                                controllerId, responderId)
                            val bytes = outgoing.encode(id, key)
                            grant = outgoing
                            automaticGrantUsed = true
                            repeat(3) { attempt ->
                                link.sendPacket(bytes)
                                if (attempt < 2) delay(2_500)
                            }
                            Log.i("LSMESHClock", "GRANT_SENT node=$nodeId peer=$responderId epoch=${outgoing.epoch} frame=${outgoing.frame} lead_frames=$leadFrames")
                        } else {
                            status.text = "Listening for authenticated node $controllerId mesh grant"
                            grant = withTimeout(90_000) {
                                var accepted: MeshStartGrant? = null
                                while (accepted == null) {
                                    val incoming = MeshStartGrant.decode(grants.receive(), id, key, controllerId, responderId) ?: continue
                                    val latest = clocks.tryReceive().getOrNull() ?: clock
                                    val framesAway = (incoming.frame - latest.frame + 256) % 256
                                    if (latest.periodUs >= 650_000 && incoming.epoch == latest.epoch &&
                                        framesAway in 2..48 && SystemClock.elapsedRealtimeNanos() - preparedAtNs < 120_000_000_000L) {
                                        accepted = incoming
                                    }
                                }
                                accepted
                            }
                            automaticGrantUsed = true
                            Log.i("LSMESHClock", "GRANT_RECEIVED node=$nodeId peer=$controllerId epoch=${grant?.epoch} frame=${grant?.frame}")
                        }
                    }
                    val (epoch, frame, controllerDelta) = checkNotNull(grant)
                    val delta = controllerDelta - if (initiates) 0 else 200
                    status.text = "Armed for epoch $epoch frame $frame · $expectedRole"
                    Log.i("LSMESHClock", "ARMED node=$nodeId epoch=$epoch frame=$frame shared_link=${sharedLink != null} shared_telemetry=${sharedLink != null && isFoldBench()}")
                    val referenceFrame = (frame + 255) % 256
                    val ref = withTimeout(90_000) {
                        var found: MeshRangingClock? = null
                        while (found == null) {
                            val clock = clocks.receive()
                            if (clock.node == nodeId && clock.epoch == epoch && clock.arrivalNs >= authenticatedNs) {
                                if (clock.frame == referenceFrame) found = clock
                                else if ((clock.frame - referenceFrame + 256) % 256 in 1..127) {
                                    throw IllegalStateException("Reference frame already passed")
                                }
                            }
                        }
                        found
                    }
                    val target = checkNotNull(ref.nextFrameTargetNs(delta)) { "Offset outside the advertised period" }
                    val remaining = target - SystemClock.elapsedRealtimeNanos()
                    Log.i("LSMESHClock", "REFERENCE node=$nodeId epoch=$epoch frame=$frame ref_frame=${ref.frame} period_us=${ref.periodUs} board_age_us=${ref.ageUs} arrival_ns=${ref.arrivalNs} target_ns=$target")
                    check(remaining > 0) { "Frame reference arrived after the target" }
                    delay((remaining + 999_999) / 1_000_000)
                    val now = SystemClock.elapsedRealtimeNanos()
                    check(sharedLink == null || sharedMeshLink() === sharedLink) { "Shared timing link closed" }
                    check(now - target <= 80_000_000L) { "Android missed the start deadline" }
                    meshStartNs = now
                    Log.i("LSMESHClock", "APP_START node=$nodeId epoch=$epoch frame=$frame role=$expectedRole actual_ns=$now lateness_us=${(now-target)/1000}")
                    check(startSession()) { "Prepared session or peer parameters unavailable" }
                    scope.launch {
                        delay(10_000)
                        if (meshStartNs == now) {
                            meshStartNs = null
                            Log.i("LSMESHClock", "NO_DISTANCE node=$nodeId epoch=$epoch frame=$frame within_ms=10000")
                        }
                    }
                }
            } catch (error: TimeoutCancellationException) {
                status.text = "Mesh grant missed · Bluetooth or frame reference timed out"
                Log.i("LSMESHClock", "MISSED node=$nodeId epoch=${grant?.epoch} frame=${grant?.frame} reason=timeout")
            } catch (error: CancellationException) {
                status.text = "Mesh grant canceled"
                throw error
            } catch (error: Exception) {
                meshStartNs = null
                val reason = if (error is IllegalStateException) error.message else "Board link unavailable"
                status.text = "Mesh grant missed · $reason"
                Log.i("LSMESHClock", "MISSED node=$nodeId epoch=${grant?.epoch} frame=${grant?.frame} reason=$reason")
            } finally {
                if (foldTimingSink === clocks) foldTimingSink = null
                if (foldGrantSink === grants) foldGrantSink = null
                dedicatedLink?.close()
                clocks.close()
                grants.close()
                rangingKey?.fill(0)
            }
        }
    }

    private suspend fun sendGatewayPose(link: RelayGattLink, pose: RelayPose?) {
        if (wifiBackhaulJob?.isActive == true) return
        val now = SystemClock.elapsedRealtimeNanos()
        val packet = pose?.encodeGatewayRecord(now)
            ?: RelayPose(null, now / 1_000_000_000, now, null, null, null, null)
                .encodeGatewayRecord(now)
        link.sendPacket(checkNotNull(packet))
    }

    private var awareBench: AwareBench? = null
    private var awareStatus: TextView? = null
    private fun awareKeyFile() = java.io.File(filesDir, "fusion-aware-bench.key")
    private val awareSnapshot by lazy { android.util.AtomicFile(java.io.File(filesDir, "wifi-peer-ranges.json")) }
    private val awareReports = mutableMapOf<Pair<Int, Int>, org.json.JSONObject>()
    private val awareNodes = mapOf("Galaxy Z Fold3" to 6, "Galaxy S21 Ultra" to 21,
        "Galaxy S22 Ultra" to 22, "Galaxy S26 Ultra" to 26)

    private fun makeAwareMesh(): AwareBench.BenchMesh? {
        if (!BuildConfig.DEBUG || !BuildConfig.GATEWAY_BENCH) return null
        val node = relayNodeName()?.substringAfter('-')?.toIntOrNull()
            ?: (if (android.os.Build.MODEL == "SM-G998U1") 21 else return null)
        val key = runCatching { awareKeyFile().readBytes() }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        val battery = getSystemService(android.os.BatteryManager::class.java)
        return AwareBench.BenchMesh(node, key, battery = {
            battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?.takeIf { it in 0..100 } ?: 0
        }, ranges = {
            val now = SystemClock.elapsedRealtime()
            val readings = mutableMapOf<Int, Pair<Long, AwareBench.Range>>()
            for (snapshot in listOf(demoSnapshot, dualSnapshot)) {
                runCatching {
                    val data = org.json.JSONObject(String(snapshot.readFully(), Charsets.UTF_8))
                    val written = data.getLong("writtenMonotonicMs")
                    val rows = data.getJSONArray("readings")
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i)
                        val peer = awareNodes[row.getString("peer")] ?: continue
                        val received = row.optLong("receivedMonotonicMs", written)
                        if (now - received !in 0..2000 || received <= (readings[peer]?.first ?: 0)) continue
                        readings[peer] = received to AwareBench.Range(peer,
                            kotlin.math.round(row.getDouble("meters") * 1000).toInt(),
                            row.optLong("measurementNs"))
                    }
                }
            }
            readings.toSortedMap().values.map { it.second }
        }, received = received@{ source, range, mapping ->
            val now = SystemClock.elapsedRealtime()
            awareReports.entries.removeAll { now - it.value.getLong("receivedMs") > 10_000 }
            val link = source to range.peer
            val previous = awareReports[link]
            if (previous != null && range.measurementNs <= previous.optLong("measurementNs") &&
                now - previous.getLong("receivedMs") <= 10_000) return@received
            awareReports[link] = org.json.JSONObject().put("source", source).put("target", range.peer)
                .put("millimeters", range.millimeters).put("receivedMs", now)
                .put("measurementNs", range.measurementNs)
                .put("mappedLocalNs", mapping?.localNs ?: 0)
                .put("keeperNs", mapping?.keeperNs ?: 0)
                .put("keeper", mapping?.keeper ?: 0)
                .put("uncertaintyNs", mapping?.uncertaintyNs ?: -1)
            val bytes = org.json.JSONArray(awareReports.values.toList()).toString().toByteArray(Charsets.UTF_8)
            val stream = runCatching { awareSnapshot.startWrite() }.getOrNull()
            if (stream != null) try {
                stream.write(bytes)
                awareSnapshot.finishWrite(stream)
            } catch (_: java.io.IOException) { awareSnapshot.failWrite(stream) }
        }).also { key.fill(0) }
    }

    private fun activateAware(status: TextView) {
        val permission = android.Manifest.permission.NEARBY_WIFI_DEVICES
        if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            awareStatus = status
            requestPermissions(arrayOf(permission), 941)
            return
        }
        awareBench?.close()
        awareBench = AwareBench(this, { status.text = it }, makeAwareMesh()).also { it.start() }
    }

    private fun chooseBackhaul(status: TextView) {
        android.app.AlertDialog.Builder(this).setTitle("Timing and telemetry backhaul")
            .setItems(arrayOf("Heltec V2", "Private Wi-Fi", "Direct Wi-Fi Aware test")) { _, choice ->
                if (choice == 0) {
                    awareBench?.close()
                    wifiBackhaulJob?.cancel()
                    wifiBackhaulJob = null
                    status.text = "Heltec V2 selected · waiting for mesh timing"
                } else if (choice == 1) configureWifiBackhaul(status) else activateAware(status)
            }.show()
    }

    private fun configureWifiBackhaul(status: TextView) {
        val node = if (android.os.Build.MODEL == "SM-G998U1" && BuildConfig.GATEWAY_BENCH) 21
            else relayNodeName()?.substringAfter('-')?.toIntOrNull()
        if (node == null) {
            status.text = "This handset has no private Wi-Fi node assignment"
            return
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 0, 24, 0)
        }
        fun input(label: String, private: Boolean = false) = EditText(this).apply {
            hint = label
            setSingleLine()
            if (private) transformationMethod = PasswordTransformationMethod.getInstance()
            fields.addView(this)
        }
        val endpoint = input("Private HTTPS URL ending in /v1/backhaul")
        val pin = input("Certificate SHA-256 fingerprint")
        val token = input("Device token", true)
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Private Wi-Fi backhaul")
            .setView(fields).setNegativeButton("Cancel", null).setPositiveButton("Connect", null).create()
        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val client = runCatching { WifiBackhaul(endpoint.text.toString().trim(),
                    pin.text.toString().trim(), token.text.toString().trim()) }.getOrElse {
                    endpoint.error = "Provide a private HTTPS URL, certificate fingerprint, and device token"
                    return@setOnClickListener
                }
                beginWifiBackhaul(node, client, status)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun beginWifiBackhaul(node: Int, client: WifiBackhaul, status: TextView) {
        wifiBackhaulJob?.cancel()
        status.text = "Wi-Fi selected · checking private endpoint"
        wifiBackhaulJob = scope.launch {
            val manager = getSystemService(android.net.ConnectivityManager::class.java)
            while (isActive) {
                val network = manager?.allNetworks?.firstOrNull {
                    manager.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                if (network == null) {
                    status.text = "Wi-Fi selected · no Wi-Fi connection"
                } else {
                    val now = SystemClock.elapsedRealtimeNanos()
                    val body = org.json.JSONObject().put("node", node)
                    wifiRange?.takeIf { now - it.first in 0..2_000_000_000L }?.let { (time, range) ->
                        body.put("rangeMeters", range.toDouble()).put("rangeAgeMs", (now - time) / 1_000_000)
                    }
                    if (relayPoseEnabled.isChecked) wifiPose?.encodeGatewayRecord(now)?.let { body.put("pose", it.hex()) }
                    try {
                        val result = withContext(Dispatchers.IO) { client.exchange(network, body) }
                        status.text = "Wi-Fi connected · timing RTT ${result.roundTripMs} ms · " +
                            if (body.has("rangeMeters") || body.has("pose")) "telemetry confirmed" else "waiting for telemetry"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        status.text = "Wi-Fi selected · private endpoint unavailable or authentication failed"
                    }
                }
                delay(1000)
            }
        }
    }

    private fun observeSharedClock(clock: MeshRangingClock) {
        scheduleClock = clock
        if (wifiBackhaulJob?.isActive != true) backhaulLabel?.text =
            "Heltec V2 · mesh epoch ${clock.epoch} · frame ${clock.frame}"
        uwbRateTrace?.clock(clock)
        foldTimingSink?.trySend(clock)
        if (scheduleRotationBench != null) {
            Log.d(ScheduleRotationBench.TAG, "CLOCK node=${clock.node} epoch=${clock.epoch} frame=${clock.frame}")
        }
    }

    private fun receiveSharedMeshPacket(packet: ByteArray) {
        if (packet.firstOrNull() == MeshStartGrant.MARKER) scheduleRotationBench?.offer(packet)
        if (packet.firstOrNull() == MeshScheduleBeacon.MARKER) {
            scheduleRotationBench?.offer(packet)
            return
        }
        foldGrantSink?.trySend(packet)
        val rounds = multicastRounds ?: return
        val node = if (isFoldBench()) 6 else 22
        if (currentRole != "responder") return
        val accepted = rounds.receive(packet, node, SystemClock.elapsedRealtimeNanos()) ?: return
        multicastCheckpoint = accepted
        Log.i("LSMESHRound", "CHECKPOINT_MATCH node=$node round=${accepted.round} local_index=${accepted.localIndex} measurement_ns=${accepted.measurementNs}")
    }

    private fun sharedMeshLink() = foldTelemetryLink ?: s22TimingLink

    @SuppressLint("MissingPermission")
    private fun startDedicatedTiming(nodeId: Int, timingStatus: TextView, timingButton: Button,
                                     forRanging: Boolean = false) {
        if ((!forRanging && relayJob?.isActive == true) || meshStartJob?.isActive == true) {
            timingStatus.text = "Stop the active board session before connecting timing."
            return
        }
        val address = approvedPeerPrefs.getString("relay-node", null)
        val board = getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
            ?.firstOrNull { it.address == address }
        if (board == null) {
            timingStatus.text = "Approve node $nodeId before connecting."
            return
        }
        timingButton.text = "Disconnect node $nodeId timing"
        s22TimingJob = scope.launch {
            try {
                repeat(3) { attempt ->
                    timingStatus.text = "Connecting node $nodeId timing"
                    try {
                        RelayGattLink(this@MainActivity, board, null,
                            onMeshClock = { clock -> observeSharedClock(clock) },
                            onMeshGrant = { receiveSharedMeshPacket(it) }).use { link ->
                            link.awaitReady()
                            link.sendPacket(ByteArray(RelayControl.PACKET_SIZE).apply { this[0] = 0x75 })
                            s22TimingLink = link
                            timingStatus.text = "Node $nodeId encrypted timing connected"
                            Log.i("LSMESHClock", "TIMING_LINK_READY node=$nodeId attempt=${attempt + 1}")
                            link.awaitClosed()
                        }
                    } catch (error: TimeoutCancellationException) {
                        Log.i("LSMESHClock", "TIMING_LINK_TIMEOUT node=$nodeId attempt=${attempt + 1}")
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: java.io.IOException) {
                        Log.i("LSMESHClock", "TIMING_LINK_LOST node=$nodeId attempt=${attempt + 1}")
                    } finally {
                        s22TimingLink = null
                        foldTimingSink?.close(java.io.IOException("Node $nodeId timing link closed"))
                        foldGrantSink?.close(java.io.IOException("Node $nodeId timing link closed"))
                    }
                    if (attempt < 2) delay(1_000)
                }
                timingStatus.text = "Node $nodeId timing connection failed"
            } finally {
                timingButton.text = "Connect node $nodeId timing"
            }
        }
    }

    private fun startFoldTelemetry(node: BluetoothDevice) {
        relayUserStopped = false
        foldTelemetryButton?.text = "Stop Telemetry"
        foldTelemetryStatus?.text = "Connecting to node 06"
        relayJob = scope.launch {
            try {
                RelayGattLink(this@MainActivity, node, null,
                    onMeshClock = { clock -> observeSharedClock(clock) },
                    onMeshGrant = { receiveSharedMeshPacket(it) }).use { link ->
                    link.awaitReady()
                    sendGatewayPose(link, null)
                    foldTelemetryLink = link
                    approvedPeerPrefs.edit().putString("relay-authenticated-node", node.address).apply()
                    while (isActive) {
                        foldTelemetryStatus?.text = "Sending Fold3 status to node 06 · position unavailable"
                        delay(5_000)
                        sendGatewayPose(link, null)
                    }
                }
            } catch (error: TimeoutCancellationException) {
                foldTelemetryStatus?.text = "Node 06 Fusion Bluetooth connection timed out"
            } catch (error: CancellationException) {
                throw error
            } catch (_: java.io.IOException) {
                foldTelemetryStatus?.text = "Node 06 Fusion Bluetooth connection failed"
            } finally {
                foldTelemetryLink = null
                foldTimingSink?.close(java.io.IOException("Node 06 telemetry link closed"))
                foldTimingSink = null
                foldGrantSink?.close(java.io.IOException("Node 06 telemetry link closed"))
                foldGrantSink = null
                if (relayUserStopped) foldTelemetryStatus?.text = "Telemetry stopped"
                foldTelemetryButton?.text = "Start Telemetry"
                foldTelemetryButton?.isEnabled = true
            }
        }
    }

    private suspend fun receiveRelay(link: RelayGattLink, type: RelayControl.Type, prefix: ByteArray,
                                      removePrefix: Boolean = true, inactivityMs: Long? = null,
                                      onPose: ((RelayPose) -> Unit)? = null,
                                      onConfig: ((ByteArray) -> Unit)? = null,
                                      onRecovery: (() -> Unit)? = null): ByteArray {
        var lastAlive = SystemClock.elapsedRealtime()
        var lastHeartbeat = 0L
        var lastPose = 0L
        while (true) {
            val message = if (inactivityMs == null) link.receive() else
                withTimeout(inactivityMs - (SystemClock.elapsedRealtime() - lastAlive)) { link.receive() }
            if ((message.type == RelayType.COMPACT_CONFIG && (type == RelayType.CONFIG || onConfig != null)) ||
                (message.type == RelayType.PREPARE_CONFIG && type == RelayType.PREPARE_CONFIG)) {
                val config = CompactRelayConfig.decode(prefix, message.payload) ?: continue
                if (type == RelayType.CONFIG || type == RelayType.PREPARE_CONFIG) return config
                onConfig?.invoke(config)
                continue
            }
            if (message.payload.size >= prefix.size &&
                java.security.MessageDigest.isEqual(message.payload.copyOf(prefix.size), prefix)) {
                if (message.type == type) {
                    return if (removePrefix) message.payload.copyOfRange(prefix.size, message.payload.size) else message.payload
                }
                if (message.type == RelayType.RECOVER && onRecovery != null && message.payload.size == prefix.size) {
                    onRecovery()
                    return ByteArray(0)
                }
                if (message.type == RelayType.CONFIG && onConfig != null) {
                    onConfig(message.payload.copyOfRange(prefix.size, message.payload.size))
                }
                if ((message.type == RelayType.POSE || message.type == RelayType.PEER_REFERENCE) && onPose != null) {
                    RelayPose.decode(message.payload.copyOfRange(prefix.size, message.payload.size),
                        allowHeld = message.type == RelayType.PEER_REFERENCE)?.let {
                        if (it.sequence > lastPose) {
                            lastPose = it.sequence
                            lastAlive = SystemClock.elapsedRealtime()
                            onPose(it)
                        }
                    }
                }
                if ((message.type == RelayType.KEEPALIVE || message.type == RelayType.RESPONDER_KEEPALIVE) &&
                    message.payload.size == prefix.size + 8) {
                    val tick = java.nio.ByteBuffer.wrap(message.payload, prefix.size, 8).long
                    if (tick > lastHeartbeat) {
                        lastHeartbeat = tick
                        lastAlive = SystemClock.elapsedRealtime()
                    }
                }
            }
        }
    }

    private fun writeDashboardPose(pose: RelayPose, peerReference: Boolean) {
        val name = if (peerReference) "relay-peer-reference.json" else "relay-pose.json"
        val file = android.util.AtomicFile(java.io.File(filesDir, name))
        val output = runCatching { file.startWrite() }.getOrNull() ?: return
        try {
            val range = lastMeasuredRange?.takeIf { SystemClock.elapsedRealtimeNanos() - it.second < 2_000_000_000L }
            val record = pose.toDashboardJson(peerReference).dropLast(1) +
                ",\"receiverUnixMs\":${System.currentTimeMillis()},\"rangeM\":${range?.first}}"
            output.write(record.encodeToByteArray())
            file.finishWrite(output)
            if (peerReference || BuildConfig.GATEWAY_BENCH) {
                val label = if (peerReference) "S22 GPS reference" else "S26 phone position"
                peerReferenceStatus.text = if (pose.frame == null) "$label unavailable · peer record received" else
                    "$label · %.1f s old · ±%.1f m · %s".format(Locale.US,
                        (pose.inputAgeNs ?: 0) / 1e9, pose.accuracyBudgetM, pose.frame)
            }
        } catch (_: java.io.IOException) {
            file.failWrite(output)
        }
    }

    @SuppressLint("MissingPermission")
    private fun chooseBluetoothPeer() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val bonded = adapter?.bondedDevices.orEmpty().sortedBy { it.name ?: "" }
        if (bonded.isEmpty()) {
            bluetoothStatus.text = "No bonded Bluetooth peers. Pair the two phones in Android Bluetooth settings first."
            return
        }
        val labels = bonded.map { "${it.name ?: "Unknown name"} · ${it.address.takeLast(5)}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Approve a bonded peer")
            .setSingleChoiceItems(labels, bonded.indexOfFirst { it.address == approvedPeerPrefs.getString("address", null) }) { dialog, index ->
                val peer = bonded[index]
                approvedPeerPrefs.edit().putString("address", peer.address).apply()
                bluetoothStatus.text = "Approved Bluetooth peer: ${labels[index]}"
                dialog.dismiss()
            }
            .setNeutralButton("Forget approval") { _, _ ->
                approvedPeerPrefs.edit().remove("address").apply()
                bluetoothStatus.text = "Bluetooth peer approval cleared."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothRun() {
        if (pairing.phase == RangingPairing.Phase.RANGING || bluetoothLink != null ||
            (pairing.phase == RangingPairing.Phase.EMPTY && !prepare.isEnabled)) return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            bluetoothStatus.text = "Turn on Bluetooth before automatic pairing."
            return
        }
        val approvedAddress = approvedPeerPrefs.getString("address", null)
        val approved = adapter.bondedDevices.firstOrNull { it.address == approvedAddress &&
            it.bondState == BluetoothDevice.BOND_BONDED }
        if (approved == null) {
            bluetoothStatus.text = "Choose a bonded Bluetooth peer on both phones first."
            return
        }

        resetPairing("Preparing Bluetooth run")
        currentRole = if (role.selectedItemPosition == 0) "controller" else "responder"
        val controller = currentRole == "controller"
        val connection = BondedPairingLink()
        bluetoothLink = connection
        role.isEnabled = false
        prepare.isEnabled = false
        bluetoothPeerButton.isEnabled = false
        bluetoothRunButton.text = "Cancel Bluetooth pairing"
        bluetoothStatus.text = if (controller) "Connecting to the approved responder"
            else "Waiting for the approved controller"
        val previousJob = job
        bluetoothJob = scope.launch {
            var timedOut = false
            val watchdog = launch {
                delay(45_000)
                timedOut = true
                connection.close()
            }
            try {
                previousJob?.join()
                connection.connect(adapter, approved, controller)
                val (session, code) = createLocalPair()
                val peerCode = if (controller) {
                    connection.send(PairingWire.Message.CONTROLLER, code)
                    connection.receive(PairingWire.Message.RESPONDER).also {
                        connection.receive(PairingWire.Message.READY)
                    }
                } else {
                    connection.receive(PairingWire.Message.CONTROLLER).also {
                        connection.send(PairingWire.Message.RESPONDER, code)
                    }
                }
                showPreparedPair(session, code)
                peer.setText(peerCode)
                check(startSession()) { "Bluetooth peer parameters were rejected" }
                if (!controller) connection.send(PairingWire.Message.READY)
                watchdog.cancel()
                bluetoothStatus.text = "Automatic pairing complete"
                bluetoothRunButton.text = "Stop Bluetooth run"
                connection.waitForDisconnect()
                if (bluetoothLink === connection) endRanging("Bluetooth peer disconnected")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (bluetoothLink === connection) {
                    val reason = if (timedOut) "Bluetooth pairing timed out" else "Bluetooth pairing or connection failed"
                    if (pairing.phase == RangingPairing.Phase.RANGING) endRanging(reason)
                    else resetPairing(reason)
                    bluetoothStatus.text = "$reason. Start the responder first or use manual pairing."
                }
            } catch (error: LinkageError) {
                if (bluetoothLink === connection) {
                    resetPairing("Android UWB compatibility error")
                    bluetoothStatus.text = "Automatic pairing unavailable. Try manual pairing."
                }
            } finally {
                watchdog.cancel()
                connection.close()
            }
        }
    }

    private fun closeBluetoothRun() {
        val active = bluetoothLink ?: return
        bluetoothLink = null
        active.close()
        bluetoothJob?.cancel()
        bluetoothJob = null
        bluetoothPeerButton.isEnabled = true
        bluetoothRunButton.text = "Start Bluetooth run"
        bluetoothStatus.text = "Bluetooth link closed. The approved peer is available for another run."
    }

    private fun startRawCapture(includeLocation: Boolean) {
        fusionInputs.clear()
        fusionEngine.resetGpsFrame()
        pressureHeight.reset()
        lastReferenceFix = null
        rawCapture.start(includeLocation, highRateCapture.isChecked)
    }

    private fun exportCsv(snapshot: String, prefix: String) {
        exportCsv(prefix) { it.write(snapshot.toByteArray(Charsets.UTF_8)) }
    }

    private fun exportCsv(prefix: String, write: (java.io.OutputStream) -> Unit) {
        exportSnapshot = write
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/csv"
                putExtra(Intent.EXTRA_TITLE, "$prefix-${System.currentTimeMillis()}.csv")
            }, 2)
        } catch (error: ActivityNotFoundException) {
            exportSnapshot = null
            Log.w(TAG, "System document picker unavailable", error)
            Toast.makeText(this, "No system file picker is available for CSV export", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStop() {
        rawCapture.stop("Capture paused when app left the foreground")
        if (bluetoothLink != null && pairing.phase != RangingPairing.Phase.RANGING) {
            resetPairing("Bluetooth pairing canceled when app left the foreground")
        }
        if (nodeMonitor.active) nodeMonitor.stop("Node telemetry stopped when app left the foreground")
        super.onStop()
    }

    @Deprecated("Used for the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 5) {
            if (resultCode == RESULT_OK) data?.data?.let(::runSurveyedReplay)
            return
        }
        if (requestCode != 2) return
        val snapshot = exportSnapshot
        exportSnapshot = null
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK || snapshot == null) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(contentResolver.openOutputStream(uri, "wt")).use(snapshot)
                }
                Toast.makeText(this@MainActivity, "CSV exported", Toast.LENGTH_SHORT).show()
            } catch (error: Exception) {
                Toast.makeText(this@MainActivity, "CSV export failed: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun runSurveyedReplay(uri: android.net.Uri) {
        benchReplayCsv = null
        benchExport.isEnabled = false
        benchStatus.text = "Running surveyed anchor replay"
        scope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    val input = checkNotNull(contentResolver.openInputStream(uri))
                    input.use { stream ->
                        val bytes = stream.readNBytes(1_000_001)
                        require(bytes.size <= 1_000_000) { "Surveyed replay file limit is 1 MB" }
                        bytes.inputStream().bufferedReader().use(SurveyedRangeReplay::replay)
                    }
                }
                benchReplayCsv = buildString {
                    appendLine(IndoorPositionEnvelope.CSV_HEADER)
                    results.forEach { appendLine(it.toCsvRow()) }
                }
                val estimated = results.count { it.quality == IndoorPositionEnvelope.Quality.ESTIMATED }
                benchStatus.text = "Surveyed replay · $estimated of ${results.size} windows estimated"
                benchExport.isEnabled = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                benchStatus.text = "Surveyed replay failed · ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    override fun onDestroy() {
        awareBench?.close()
        relayJob?.cancel()
        closeBluetoothRun()
        scope.cancel()
        super.onDestroy()
    }

    private fun logSessionFailure(stage: String, error: Throwable) {
        if (error is NoSuchMethodError) {
            val missingMethod = error.message?.substringBefore(" (declaration of")
                ?.takeIf { it.startsWith("No ") && " method " in it }
            if (missingMethod != null) Log.e(TAG, missingMethod)
        }
        val frames = error.stackTrace.take(12).joinToString("\n")
        Log.e(TAG, "UWB $stage failed: ${error.javaClass.name}\n$frames")
    }

    private fun parseAddress(value: String): ByteArray {
        val bytes = value.replace(":", "")
        require(bytes.length == 4 || bytes.length == 16) { "Invalid UWB address length" }
        return parseHex(bytes, bytes.length / 2)
    }

    private fun parseHex(value: String, size: Int): ByteArray {
        require(value.length == size * 2 && value.matches(Regex("[0-9a-fA-F]+"))) { "Invalid hex value" }
        return value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }

    companion object {
        private const val RELAY_KEY = "lsmesh-heltec-08-09-pair-v1"
        private val AUTO_PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.UWB_RANGING)
        private val NODE_PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        private const val TAG = "LSMESHUwb"
        private const val PROFILE = RangingParameters.CONFIG_PROVISIONED_UNICAST_DS_TWR
        private const val HEADER = "timestamp_utc,callback_elapsed_ns,sequence,role,distance_m,rate_hz,source"
    }
}
