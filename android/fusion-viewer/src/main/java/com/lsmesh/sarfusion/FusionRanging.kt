package com.lsmesh.sarfusion

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.PersistableBundle
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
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
import java.util.UUID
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
    private var requested = emptyArray<String>()
    private val qr by lazy { QrDialogs(activity) }
    private var job: Job? = null
    private var rosterDialog: Job? = null
    private data class ActiveRoster(val peers: List<QrPeer>, val controllerQr: String?)
    private data class Prepared(val session: UwbClientSessionScope, val params: RangingParameters,
                                val names: Map<String, String>, val expiresMs: Long)
    private var activeRoster: ActiveRoster? = null
    private val savedRosters = activity.getSharedPreferences("fusion_saved_rosters", Activity.MODE_PRIVATE)
    private var previousRoster = prefs.getString("last_roster_members", null)
    private var previousRosterController = prefs.getBoolean("last_roster_controller", false)
    private var prepared: Prepared? = null
    private data class ResponderSetup(val session: UwbClientSessionScope, val peer: QrPeer, val expiresMs: Long)
    private var responderSetup: ResponderSetup? = null
    private var ranging = false
    private var radioRefreshNeeded = false
    private var link: BondedPairingLink? = null
    private var afterPermission: (() -> Unit)? = null
    @Volatile private var reading: Reading? = null
    @Volatile var plotGeneration: Long = 0
        private set

    fun active() = job?.isCompleted == false
    fun isRanging() = ranging
    fun isResponder() = prefs.contains("qr_controller") && !prefs.getBoolean("qr_controller", true)

    fun scanControllerRoster() {
        if (!isResponder() || active()) return
        requirePermissions(Manifest.permission.UWB_RANGING, Manifest.permission.CAMERA) {
            invalidateSetup()
            startQr(controller = false, scanFirst = true)
        }
    }

    fun startPrepared() {
        if (active()) {
            if (!ranging) status.accept("Finish Roster setup before starting UWB.")
            return
        }
        if (activity.checkSelfPermission(Manifest.permission.UWB_RANGING) != PackageManager.PERMISSION_GRANTED) {
            showStartHelp("Allow the Nearby devices permission for UWB in Roster setup.")
            return
        }
        val ready = prepared
        if (ready == null || SystemClock.elapsedRealtime() >= ready.expiresMs) {
            val expired = ready != null || radioRefreshNeeded
            invalidateSetup()
            showStartHelp(when {
                expired -> "Refresh the UWB radio settings for this roster before restarting."
                !prefs.contains("qr_controller") -> "Choose Controller or Responder in Roster setup first."
                prefs.getBoolean("qr_controller", true) -> "Scan responders’ QR codes to build the roster."
                else -> "Scan the controller’s roster QR first."
            })
            return
        }
        job = scope.launch { rangePrepared(ready) }
    }

    private fun showStartHelp(message: String) {
        status.accept(message)
        AlertDialog.Builder(activity).setTitle("UWB setup needed").setMessage(message)
            .setPositiveButton("Roster setup") { _, _ -> showSetup() }
            .setNegativeButton("Done", null).show()
    }

    private suspend fun rangePrepared(ready: Prepared) {
        prepared = null
        radioRefreshNeeded = true
        rosterDialog?.cancel()
        ranging = true
        try {
            collectRanges(ready.session, ready.params, ready.names)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
        } finally {
            val ended = ranging
            ranging = false
            invalidateSetup()
            reading = null
            if (ended) status.accept("UWB ended. Refresh radio settings in Roster setup before restarting.")
        }
    }

    private fun savePrepared(session: UwbClientSessionScope, params: RangingParameters,
                             names: Map<String, String>, expiresMs: Long) {
        prepared = Prepared(session, params, names, expiresMs)
        radioRefreshNeeded = false
        status.accept("Ready · tap Start UWB on responders first, then on the controller.")
    }

    private fun invalidateSetup() {
        prepared = null
        activeRoster = null
        rosterDialog?.cancel()
    }

    fun showSetup() {
        if (!active() && prepared?.let { SystemClock.elapsedRealtime() >= it.expiresMs } == true) invalidateSetup()
        if (!active() && activeRoster == null) {
            chooseSetupRole()
            return
        }
        val roster = activeRoster ?: return
        if (ranging && roster.controllerQr != null) {
            AlertDialog.Builder(activity).setTitle("Roster setup · Controller")
                .setItems(arrayOf("Use current roster", "Build roster", "Use previous roster", "Load saved roster",
                    "Copy or paste session codes")) { _, option ->
                    if (option == 0) showCurrentRoster(roster)
                    else AlertDialog.Builder(activity).setTitle("UWB is running")
                        .setMessage("Stop UWB before preparing a different roster or changing radio settings.")
                        .setPositiveButton("Done", null).show()
                }.setNegativeButton("Done", null).show()
            return
        }
        if (!active() && prepared != null) {
            AlertDialog.Builder(activity).setTitle("Roster ready")
                .setItems(arrayOf(if (roster.controllerQr == null) "View roster" else "Show roster QR",
                    "Save roster", "Refresh settings")) { _, option ->
                    when (option) {
                        0 -> showCurrentRoster(roster)
                        1 -> scope.launch { savePreviousRoster() }
                        2 -> {
                            invalidateSetup()
                            status.accept("Refresh radio settings before starting UWB.")
                            showSetupOptions()
                        }
                    }
                }.setNegativeButton("Done", null).show()
            return
        }
        showCurrentRoster(roster)
    }

    private fun showCurrentRoster(roster: ActiveRoster) {
        if (rosterDialog?.isActive == true) return
        rosterDialog = scope.launch {
            val code = roster.controllerQr
            if (code == null) {
                qr.show("Enrolled roster", null, rosterList(roster.peers), "Done", negative = null)
                return@launch
            }
            while (qr.show("Roster QR code", code,
                    "${roster.peers.size} phones enrolled. This QR is for the current radio settings.",
                    "Done", "View roster", negative = null, fullPage = true) == 2) {
                qr.show("Enrolled roster", null, rosterList(roster.peers), "Back to QR", negative = null)
            }
        }
    }

    private fun requirePermissions(vararg permissions: String, action: () -> Unit) {
        val missing = permissions.filter { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) action()
        else {
            requested = missing.toTypedArray()
            afterPermission = action
            activity.requestPermissions(requested, REQUEST)
        }
    }

    fun onPermissions() {
        val next = afterPermission
        afterPermission = null
        if (requested.all { activity.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) next?.invoke()
        else status.accept("Allow the requested permission to continue setup.")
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
        if (active()) return
        if (!prefs.contains("qr_controller")) {
            chooseSetupRole()
            return
        }
        val controller = prefs.getBoolean("qr_controller", true)
        val actions = if (controller) {
            listOf("Build roster", "Use previous roster", "Load saved roster", "Copy or paste session codes")
        } else {
            buildList {
                addAll(listOf("Show responder ID QR", SCAN_CONTROLLER_ROSTER, "Copy or paste session codes"))
                if (previousRoster != null) addAll(listOf("View last roster", "Save roster"))
                if (savedRosters.all.isNotEmpty()) add("Load saved roster")
            }
        }
        val dialog = AlertDialog.Builder(activity)
        if (controller) dialog.setTitle("Roster setup · Controller")
        else dialog.setCustomTitle(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding / 2)
            addView(TextView(activity).apply {
                text = "Roster setup · Responder"
                textSize = 20f
                isAccessibilityHeading = true
            })
            addView(TextView(activity).apply {
                text = "Show your responder ID QR for the controller to scan. Once they add you, scan the controller’s roster QR."
            })
        })
        dialog
            .setItems(actions.toTypedArray()) { _, option ->
                when (actions[option]) {
                    SCAN_CONTROLLER_ROSTER -> scanControllerRoster()
                    "Build roster", "Show responder ID QR" -> requirePermissions(Manifest.permission.UWB_RANGING, Manifest.permission.CAMERA) {
                        invalidateSetup()
                        startQr(controller)
                    }
                    "Copy or paste session codes" -> requirePermissions(Manifest.permission.UWB_RANGING) {
                        invalidateSetup()
                        responderSetup = null
                        startWithCode(controller)
                    }
                    "Save roster" -> scope.launch { savePreviousRoster() }
                    "Use previous roster" -> useLastControllerRoster()
                    "View last roster" -> AlertDialog.Builder(activity).setTitle("Last roster")
                        .setMessage("$previousRoster\n\nRefresh the listed phones’ radio settings by QR before starting.")
                        .setPositiveButton("Done", null).show()
                    "Load saved roster" -> loadNamedRoster()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun useLastControllerRoster() {
        if (prepared?.let { SystemClock.elapsedRealtime() < it.expiresMs } == true &&
            activeRoster?.controllerQr != null) {
            startPrepared()
            return
        }
        val fallback = if (prefs.getBoolean("last_roster_controller", false))
            prefs.getString("last_roster_members", null) else null
        val members = prefs.getString("last_controller_roster_members", fallback)
        if (members == null) {
            AlertDialog.Builder(activity).setTitle("Use previous roster")
                .setMessage("This phone has no previous controller roster. Build a roster first.")
                .setPositiveButton("Done", null).show()
            return
        }
        AlertDialog.Builder(activity).setTitle("Refresh UWB settings")
            .setMessage("Your saved roster remembers who to invite. For a new QR-only session, scan fresh responder ID QRs to refresh Android’s radio addresses. Then each responder scans the same new controller roster QR. Tap Done on the controller last.")
            .setPositiveButton("Refresh roster") { _, _ -> refreshControllerRoster(members) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun refreshControllerRoster(members: String) {
        requirePermissions(Manifest.permission.UWB_RANGING, Manifest.permission.CAMERA) {
            invalidateSetup()
            startQr(controller = true, refreshReference = members)
        }
    }

    private suspend fun savePreviousRoster() {
        val members = previousRoster ?: return
        saveNamedRoster(members, previousRosterController)
    }

    private suspend fun saveNamedRoster(members: String, controller: Boolean) {
        val completed = CompletableDeferred<Unit>()
        val nameField = EditText(activity).apply {
            hint = "Roster name"
            setSingleLine()
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Save roster")
            .setMessage("Saves phone names and roles as a checklist on this device. A new QR-only session still requires fresh radio settings and a new controller roster QR.")
            .setView(nameField).setNegativeButton("Skip", null).setPositiveButton("Save", null)
            .setOnDismissListener { completed.complete(Unit) }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = nameField.text.toString().trim()
            if (name.length !in 1..50 || name.any(Char::isISOControl)) {
                nameField.error = "Enter a name of 1–50 characters."
            } else if (savedRosters.contains(name)) {
                nameField.error = "A roster already uses that name."
            } else {
                val record = JSONObject().put("members", members).put("controller", controller)
                savedRosters.edit().putString(name, record.toString()).apply()
                dialog.dismiss()
                status.accept("Roster saved on this phone.")
            }
        }
        try { completed.await() } finally { dialog.dismiss() }
    }

    private fun loadNamedRoster() {
        val names = savedRosters.all.keys.sorted()
        if (names.isEmpty()) {
            AlertDialog.Builder(activity).setTitle("Load saved roster")
                .setMessage("No named rosters saved on this phone.")
                .setPositiveButton("Done", null).show()
            return
        }
        AlertDialog.Builder(activity).setTitle("Load saved roster").setItems(names.toTypedArray()) { _, index ->
            val name = names[index]
            val record = runCatching { JSONObject(savedRosters.getString(name, "").orEmpty()) }.getOrNull()
                ?: return@setItems
            previousRoster = record.getString("members")
            previousRosterController = record.getBoolean("controller")
            prefs.edit().putBoolean("qr_controller", previousRosterController).apply()
            status.accept("Saved roster loaded. Refresh radio settings before starting UWB.")
            AlertDialog.Builder(activity).setTitle(name)
                .setMessage("$previousRoster\n\nUse this list to refresh responder IDs. For a new session, each responder must scan the same new controller roster QR.")
                .setPositiveButton("Roster setup") { _, _ ->
                    if (record.getBoolean("controller")) refreshControllerRoster(record.getString("members"))
                    else showSetupOptions()
                }
                .setNegativeButton("Done", null).show()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun chooseSetupRole() {
        val current = if (!prefs.contains("qr_controller")) -1
            else if (prefs.getBoolean("qr_controller", true)) 0 else 1
        var selected = current
        val dialog = AlertDialog.Builder(activity).setTitle("Choose your role")
            .setSingleChoiceItems(arrayOf("Controller", "Responder"), current) { choice, role ->
                selected = role
                (choice as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            }
            .setPositiveButton("Continue") { _, _ ->
                if (selected != current) {
                    invalidateSetup()
                    responderSetup = null
                    radioRefreshNeeded = false
                }
                prefs.edit().putBoolean("qr_controller", selected == 0).apply()
                status.accept(if (selected == 0) "Controller selected." else "Responder selected.")
                showSetupOptions()
            }.setNegativeButton("Cancel", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = current >= 0
    }

    private fun startQr(controller: Boolean, scanFirst: Boolean = false, refreshReference: String? = null) {
        if (active()) return
        job = scope.launch {
            try {
                val now = SystemClock.elapsedRealtime()
                val cached = responderSetup?.takeIf { !controller && now < it.expiresMs }
                val setup = cached ?: run {
                    val session = prepareScope(controller)
                    val peer = QrPeer(UUID.randomUUID().toString(), android.os.Build.MODEL.take(50), localCode(session))
                    ResponderSetup(session, peer, now + 180_000).also { if (!controller) responderSetup = it }
                }
                val (session, local, expiresMs) = setup
                val roster = withTimeout(expiresMs - SystemClock.elapsedRealtime()) {
                    if (controller) createGroup(local, MULTICAST in session.rangingCapabilities.supportedConfigIds,
                        refreshReference)
                    else joinGroup(local, scanFirst && cached != null)
                }
                if (roster == null) {
                    status.accept("QR setup canceled")
                    return@launch
                }
                val controller = roster.single { it.controller }
                val others = if (local.controller) roster.filterNot { it.controller } else listOf(controller)
                val radioProfile = if (roster.size > 2) MULTICAST else PROFILE
                require(radioProfile in session.rangingCapabilities.supportedConfigIds) {
                    "This phone does not advertise the group UWB profile."
                }
                previousRoster = rosterList(roster)
                previousRosterController = local.controller
                prefs.edit().putString("last_roster_members", previousRoster)
                    .putBoolean("last_roster_controller", previousRosterController)
                    .apply { if (local.controller) putString("last_controller_roster_members", previousRoster) }
                    .apply()
                check(SystemClock.elapsedRealtime() < expiresMs) { "QR setup expired. Refresh the roster." }
                responderSetup = null
                rangePrepared(Prepared(session,
                    parameters(local.controller, local.code, controller.code, others.map { it.code }, radioProfile),
                    others.associate { it.address to it.name }, expiresMs))
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                status.accept("QR setup expired. Prepare fresh settings for the next turn.")
            } catch (error: CancellationException) {
                throw error
            } catch (error: IllegalArgumentException) {
                status.accept(error.message ?: "Invalid Fusion setup QR.")
            } catch (error: IllegalStateException) {
                status.accept(error.message ?: "UWB setup failed.")
            } catch (_: Exception) {
                status.accept("QR or UWB setup failed.")
            } finally {
                if (prepared == null) invalidateSetup()
                reading = null
            }
        }
    }

    private suspend fun createGroup(local: QrPeer, multicastSupported: Boolean, refreshReference: String?): List<QrPeer>? {
        val id = "$coordinatorGroup:${UUID.randomUUID()}"
        val roster = mutableListOf(local)
        var enrollmentNote = ""
        while (true) {
            val responders = roster.size - 1
            val next = if (responders == 0) "Enroll at least one responder." else "Tap Done when everyone is enrolled."
            val capacity = if (!multicastSupported) "\nThis controller supports one responder with the available UWB profile."
                else if (responders > 3) "\nRanging with more than three responders is unverified on these phones." else ""
            val reference = refreshReference?.let { "\n\nPrevious members\n$it\nScan fresh responder IDs to refresh their UWB settings." }.orEmpty()
            when (qr.show("Build roster", null,
                "${rosterList(roster)}$enrollmentNote$capacity$reference\n\nOn each responder, tap Show responder ID QR. $next",
                if (responders > 0) "Done" else null,
                if (multicastSupported || responders == 0) "Add phone to roster" else null,
                negative = if (responders > 0) "Remove phone" else null, negativeResult = 3)) {
                0 -> return null
                2 -> qr.scan("Scan responder", "Point the camera at the responder’s QR.",
                    cornerClose = true, showDone = true, rejection = { frame ->
                        if (frame.kind != "responder") "Scan a responder ID QR for this step."
                        else "This responder ID or radio address conflicts with the existing roster."
                    }) { frame ->
                    when (val result = FusionQr.enrollment(frame, roster)) {
                        FusionQr.Enrollment.WRONG_ROLE, FusionQr.Enrollment.CONFLICT -> null
                        else -> frame.peers.single() to result
                    }
                }?.let { (peer, result) ->
                    enrollmentNote = when (result) {
                        FusionQr.Enrollment.ALREADY_ENROLLED -> "\nAlready on roster · ${peer.name}"
                        FusionQr.Enrollment.REFRESH -> {
                            val index = roster.indexOfFirst { it.id == peer.id }
                            val updated = roster.toMutableList().apply { set(index, peer) }
                            if (FusionQr.roster(id, updated).length > FusionQr.MAX_QR_CHARACTERS)
                                "\nThe updated roster would exceed the QR size limit. Remove a responder first."
                            else {
                                roster[index] = peer
                                "\nResponder settings updated · ${peer.name}"
                            }
                        }
                        else -> {
                            if (FusionQr.roster(id, roster + peer).length > FusionQr.MAX_QR_CHARACTERS)
                                "\nThis responder would exceed the roster QR size limit. Remove a responder first."
                            else {
                                roster.add(peer)
                                "\nAdded to roster · ${peer.name}"
                            }
                        }
                    }
                }
                1 -> {
                    if (showRosterQr(id, roster)) {
                        activeRoster = ActiveRoster(roster.toList(), FusionQr.roster(id, roster))
                        return roster
                    }
                }
                3 -> chooseResponderToRemove(roster)?.let {
                    roster.remove(it)
                    enrollmentNote = ""
                }
            }
        }
    }

    private suspend fun chooseResponderToRemove(roster: List<QrPeer>): QrPeer? {
        val responders = roster.filterNot { it.controller }
        val chosen = CompletableDeferred<QrPeer?>()
        val dialog = AlertDialog.Builder(activity).setTitle("Remove responder")
            .setItems(responders.map { "${it.name} · ${it.address}" }.toTypedArray()) { _, index ->
                chosen.complete(responders[index])
            }.setNegativeButton("Cancel") { _, _ -> chosen.complete(null) }
            .setOnCancelListener { chosen.complete(null) }.show()
        return try { chosen.await() } finally { dialog.dismiss() }
    }

    private fun rosterList(roster: List<QrPeer>): String = buildString {
        appendLine("${roster.size} phones enrolled")
        roster.forEach { peer ->
            appendLine("${if (peer.controller) "Controller" else "Responder"} · ${peer.name}")
        }
    }.trimEnd()

    private suspend fun showRosterQr(id: String, roster: List<QrPeer>): Boolean {
        val code = FusionQr.roster(id, roster)
        val members = rosterList(roster)
        while (true) {
            when (qr.show("Roster QR code", code,
                "${roster.size} phones enrolled. Responders start UWB when they scan this QR. Wait until everyone has scanned, then tap Done here.",
                "Done", "View roster", "Edit roster", fullPage = true, rosterPreview = members)) {
                0 -> return false
                1 -> return true
                2 -> qr.show("Enrolled roster", null, members, "Back to QR", negative = null)
                4 -> saveNamedRoster(members, controller = true)
            }
        }
    }

    private suspend fun joinGroup(local: QrPeer, scanFirst: Boolean): List<QrPeer>? {
        val responderQr = FusionQr.frame("responder", peers = listOf(local))
        var openScanner = scanFirst
        while (openScanner || qr.show("Responder ID QR", responderQr,
                "Show this ID QR to the controller. Once they add you and show the roster QR, tap $SCAN_CONTROLLER_ROSTER.",
                SCAN_CONTROLLER_ROSTER, negative = "Done") == 1) {
            openScanner = false
            val roster = qr.scan(SCAN_CONTROLLER_ROSTER, "Point the camera at the controller’s session roster QR.",
                rejection = { frame ->
                    if (frame.kind != "roster") "Scan the controller’s roster QR for this step."
                    else "This roster does not include your current responder ID. Ask the controller to scan it again."
                }) { frame ->
                frame.peers.takeIf { peers -> frame.kind == "roster" &&
                    peers.any { !it.controller && it.id == local.id && it.name == local.name && it.address == local.address } }
            } ?: continue
            activeRoster = ActiveRoster(roster, null)
            return roster
        }
        return null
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
                savePrepared(session, parameters(controller, local, other),
                    mapOf("" to if (controller) "Responder" else "Controller"),
                    SystemClock.elapsedRealtime() + 120_000)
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
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        fields.addView(Button(activity).apply {
            text = "Copy full local code"
            setOnClickListener {
                val clip = ClipData.newPlainText("Fusion session code", local)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                clipboard.setPrimaryClip(clip)
                text = "Full local code copied"
            }
        })
        val code = EditText(activity).apply {
            hint = "Enter $remoteRole code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        fields.addView(code)
        fields.addView(Button(activity).apply {
            text = "Paste full peer code"
            setOnClickListener {
                val pasted = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
                if (pasted != null) code.setText(pasted.toString().trim())
                else code.error = "No session code on this clipboard."
            }
        })
        val dialog = AlertDialog.Builder(activity).setTitle("Exchange session codes")
            .setView(fields).setPositiveButton("Save settings", null)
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

    private suspend fun collectRanges(session: UwbClientSessionScope, params: RangingParameters, peerName: String) =
        collectRanges(session, params, mapOf("" to peerName))

    private suspend fun collectRanges(session: UwbClientSessionScope, params: RangingParameters, names: Map<String, String>) {
        status.accept("UWB prepared · waiting for a fresh measurement")
        val counts = mutableMapOf<String, Int>()
        val rows = mutableMapOf<String, Pair<Long, JSONObject>>()
        session.prepareSession(params).firstOrNull { result ->
            when (result) {
                is RangingResult.RangingResultPosition -> {
                    val position = result.position
                    val stamp = position.elapsedRealtimeNanos
                    val age = SystemClock.elapsedRealtimeNanos() - stamp
                    val meters = position.distance?.value
                    if (meters != null && meters.isFinite() && meters >= 0f &&
                        stamp > 0 && age in 0..FRESH_NS) {
                        val address = result.device.address.toString().uppercase()
                        val peerName = names[address] ?: names[""] ?: return@firstOrNull false
                        if (counts.isEmpty()) plotGeneration++
                        val count = (counts[address] ?: 0) + 1
                        counts[address] = count
                        val row = JSONObject().put("peer", peerName).put("meters", meters)
                            .put("samples", count).put("measurementNs", stamp)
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
                        rows[address] = stamp to row
                        val fresh = rows.values.filter { SystemClock.elapsedRealtimeNanos() - it.first in 0..FRESH_NS }
                        reading = Reading(JSONArray(fresh.map { it.second }).toString(), stamp)
                        if (count == 1) status.accept("Live UWB · $peerName")
                        if ((activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 && (count == 1 || count == 25 || count % 100 == 0)) {
                            android.util.Log.i("FusionUwbProof", "peer=$peerName samples=$count meters=$meters azimuth=$az elevation=$el")
                        }
                    }
                    false
                }
                is RangingResult.RangingResultPeerDisconnected -> names.size == 1
                is RangingResult.RangingResultFailure -> true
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
        responderSetup = null
        ranging = false
        invalidateSetup()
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

    private fun parameters(controller: Boolean, local: String, other: String): RangingParameters =
        parameters(controller, local, if (controller) local else other, listOf(other), PROFILE)

    private fun parameters(controller: Boolean, local: String, leaderCode: String,
                           peerCodes: List<String>, profile: Int): RangingParameters {
        val leader = leaderCode.split("/")
        val localAddress = local.split("/")[1].uppercase()
        val peers = peerCodes.map { code ->
            val address = code.split("/")[1]
            require(address.uppercase() != localAddress) { "Choose the code from the other phone." }
            UwbDevice.createForAddress(address.split(":").map { it.toInt(16).toByte() }.toByteArray())
        }
        val channelNumber = leader[2].toInt()
        val preamble = leader[3].toInt()
        val sessionId = leader[4].toInt()
        require(channelNumber in 1..15 && preamble in 1..32 && sessionId > 0) { "Invalid UWB session settings." }
        val channel = if (controller) null else UwbComplexChannel(channelNumber, preamble)
        val key = leader[5].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return RangingParameters(profile, sessionId, 0, key, null, channel, peers,
            RangingParameters.RANGING_UPDATE_RATE_FREQUENT)
    }

    private val coordinatorGroup = UUID.randomUUID().toString()

    companion object {
        private const val SCAN_CONTROLLER_ROSTER = "Scan controller’s roster QR"
        const val REQUEST = 73
        private const val FRESH_NS = 2_000_000_000L
        private const val PROFILE = RangingParameters.CONFIG_PROVISIONED_UNICAST_DS_TWR
        private const val MULTICAST = RangingParameters.CONFIG_PROVISIONED_MULTICAST_DS_TWR
        private val random = SecureRandom()
    }
}
