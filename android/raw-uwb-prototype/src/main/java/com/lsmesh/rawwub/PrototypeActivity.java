package com.lsmesh.rawwub;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.ranging.RangingConfig;
import android.ranging.RangingData;
import android.ranging.RangingDevice;
import android.ranging.RangingManager;
import android.ranging.RangingPreference;
import android.ranging.RangingSession;
import android.ranging.SessionConfig;
import android.ranging.raw.RawInitiatorRangingConfig;
import android.ranging.raw.RawRangingDevice;
import android.ranging.raw.RawResponderRangingConfig;
import android.ranging.uwb.UwbAddress;
import android.ranging.uwb.UwbComplexChannel;
import android.ranging.uwb.UwbRangingParams;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class PrototypeActivity extends Activity {
    private static final int PERMISSION_REQUEST = 1;
    private static final long SLOT_MILLIS = 250;
    private static final long PRESENCE_TIMEOUT_MILLIS = 3000;
    private static final long RETRY_MILLIS = 2000;
    private static final long UNPLUG_TIMEOUT_MILLIS = 95_000;
    private static final long PEER_START_DELAY_MILLIS = 19_000;
    private static final int SUCCESSOR_SESSION_BIT = 1 << 30;
    private static final long SUCCESSOR_ARM_DELAY_MILLIS = 4500;
    private static final int MAX_ROSTER_SIZE = 4;
    private static final String RANGING_PERMISSION = Manifest.permission.RANGING;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, Link> links = new LinkedHashMap<>();
    private EditText localField;
    private EditText rosterField;
    private EditText keyField;
    private android.widget.CheckBox staticProfile;
    private android.widget.CheckBox waitForUsb;
    private android.widget.CheckBox rememberRoster;
    private android.widget.CheckBox takeoverEnabled;
    private SavedRoster savedRoster;
    private TextView results;
    private long armDeadline;
    private long disconnectedAt = -1;
    private RangingManager manager;
    private int localNode;
    private int keeper;
    private long frameStart = -1;
    private List<Integer> frameMembers = List.of();
    private boolean running;
    private boolean takeoverRequested;
    private boolean controllerTakeover;
    private int watchedKeeper;
    private final Runnable tick = this::renderFrame;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        localField = input(content, "Local roster ID", InputType.TYPE_CLASS_NUMBER);
        rosterField = input(content, "Roster IDs separated by commas", InputType.TYPE_CLASS_TEXT);
        keyField = input(content, "Shared team key (32 or 64 hex characters)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        staticProfile = new android.widget.CheckBox(this);
        staticProfile.setText("Static STS bench peer compatibility");
        content.addView(staticProfile);
        Button start = new Button(this);
        start.setText("Start UWB");
        start.setOnClickListener(view -> requestStart());
        content.addView(start);
        waitForUsb = new android.widget.CheckBox(this);
        waitForUsb.setText("Wait for USB unplug");
        content.addView(waitForUsb);
        Button stop = new Button(this);
        stop.setText("Stop");
        stop.setOnClickListener(view -> stop());
        content.addView(stop);
        savedRoster = new SavedRoster(this);
        rememberRoster = new android.widget.CheckBox(this);
        rememberRoster.setText("Save this roster on start");
        content.addView(rememberRoster);
        Button forget = new Button(this);
        forget.setText("Forget saved roster");
        forget.setOnClickListener(view -> forgetRoster());
        content.addView(forget);
        takeoverEnabled = new android.widget.CheckBox(this);
        takeoverEnabled.setText("Enable controller takeover with prepared peers");
        content.addView(takeoverEnabled);
        results = new TextView(this);
        content.addView(results);
        setContentView(content);
        SavedRoster.Profile saved = savedRoster.profile();
        if (saved == null) {
            results.setText("Enter the same roster and team key on all participating phones.");
        } else {
            localField.setText(Integer.toString(saved.local()));
            rosterField.setText(saved.roster());
            staticProfile.setChecked(saved.staticSts());
            keyField.setHint("Saved team key");
            results.setText("Saved roster ready. Tap Start UWB.");
        }
    }

    private EditText input(LinearLayout content, String hint, int type) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setInputType(type);
        content.addView(field);
        return field;
    }

    private void forgetRoster() {
        stop();
        try {
            savedRoster.clear();
            localField.setText("");
            rosterField.setText("");
            keyField.setText("");
            keyField.setHint("Shared team key (32 or 64 hex characters)");
            staticProfile.setChecked(false);
            rememberRoster.setChecked(false);
            results.setText("Saved roster removed.");
        } catch (GeneralSecurityException error) {
            results.setText("Could not remove the saved roster.");
        }
    }

    private void requestStart() {
        if (Build.VERSION.SDK_INT < 37) {
            results.setText("This bench prototype requires Android 17.");
            return;
        }
        if (checkSelfPermission(RANGING_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{RANGING_PERMISSION}, PERMISSION_REQUEST);
            return;
        }
        start();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == PERMISSION_REQUEST && grants.length == 1
                && grants[0] == PackageManager.PERMISSION_GRANTED) {
            start();
        }
    }

    private void start() {
        stop();
        byte[] teamKey = null;
        String problem = "Enter numeric roster IDs.";
        try {
            localNode = Integer.parseInt(localField.getText().toString().trim());
            TreeSet<Integer> roster = new TreeSet<>();
            for (String field : rosterField.getText().toString().split(",", -1)) {
                if (!roster.add(Integer.parseInt(field.trim()))) {
                    throw new IllegalArgumentException("Roster IDs must be unique.");
                }
            }
            if (roster.size() < 2 || roster.size() > MAX_ROSTER_SIZE
                    || roster.first() < 1 || roster.last() > 32766 || !roster.contains(localNode)) {
                throw new IllegalArgumentException("Enter 2–4 roster IDs from 1 to 32766, including this node.");
            }
            problem = "Enter a team key with exactly 32 or 64 hexadecimal characters.";
            String rosterText = roster.stream().map(String::valueOf).collect(Collectors.joining(","));
            SavedRoster.Profile profile = new SavedRoster.Profile(localNode, rosterText,
                    staticProfile.isChecked());
            String enteredKey = keyField.getText().toString().trim();
            if (enteredKey.isEmpty() && savedRoster.profile() != null) {
                problem = "Saved key unavailable for this roster. Enter the team key again.";
                teamKey = savedRoster.load(profile);
                android.util.Log.i("LSMeshRaw", "loaded saved roster peers=" + (roster.size() - 1));
            } else {
                teamKey = HexFormat.of().parseHex(enteredKey);
            }
            if (teamKey.length != 16 && teamKey.length != 32) {
                throw new IllegalArgumentException("Enter a 16- or 32-byte hex team key.");
            }
            problem = "Android ranging could not prepare these peers.";
            manager = getSystemService(RangingManager.class);
            if (manager == null) {
                throw new IllegalStateException("Android ranging service is unavailable.");
            }
            takeoverRequested = takeoverEnabled.isChecked();
            watchedKeeper = roster.first();
            if (takeoverRequested && (roster.size() < 3 || localNode == watchedKeeper)) {
                problem = "Controller takeover requires at least two peers and a lower-ID keeper.";
                throw new IllegalArgumentException(problem);
            }
            for (int peer : roster) {
                if (peer != localNode) {
                    links.put(peer, new Link(peer, teamKey));
                }
            }
            if (rememberRoster.isChecked() && !enteredKey.isEmpty()) {
                problem = "Could not save the roster. Check that the phone is unlocked.";
                savedRoster.save(profile, teamKey);
                keyField.setHint("Saved team key");
                rememberRoster.setChecked(false);
                android.util.Log.i("LSMeshRaw", "saved roster peers=" + links.size());
            }
            if (waitForUsb.isChecked()) {
                if (usbPowerState() != 1) {
                    problem = "Connect USB before arming.";
                    throw new IllegalArgumentException(problem);
                }
                armDeadline = SystemClock.elapsedRealtime() + UNPLUG_TIMEOUT_MILLIS;
                results.setText("Armed. Unplug USB to start ranging.");
                android.util.Log.i("LSMeshRaw", "armed peers=" + links.size()
                        + " staticSts=" + staticProfile.isChecked());
                main.postDelayed(this::awaitUsbDisconnect, 250);
            } else {
                openLinks();
            }
        } catch (IllegalArgumentException | IllegalStateException | GeneralSecurityException error) {
            stop();
            results.setText("Start failed. " + problem);
        } finally {
            if (teamKey != null) {
                Arrays.fill(teamKey, (byte) 0);
            }
            keyField.setText("");
        }
    }

    private int usbPowerState() {
        Intent state = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (state == null || !state.hasExtra(BatteryManager.EXTRA_PLUGGED)) {
            return -1;
        }
        return (state.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                & BatteryManager.BATTERY_PLUGGED_USB) != 0 ? 1 : 0;
    }

    private void awaitUsbDisconnect() {
        long now = SystemClock.elapsedRealtime();
        if (now >= armDeadline) {
            stop();
            results.setText("USB unplug wait expired. Enter the key to arm again.");
            return;
        }
        if (usbPowerState() == 0) {
            if (disconnectedAt < 0) {
                disconnectedAt = now;
                results.setText("USB unplugged. Waiting for peers to start.");
                android.util.Log.i("LSMeshRaw", "USB power disconnected");
            }
            if (now - disconnectedAt >= PEER_START_DELAY_MILLIS) {
                android.util.Log.i("LSMeshRaw", "starting armed links with USB power disconnected");
                openLinks();
                return;
            }
        } else {
            disconnectedAt = -1;
        }
        main.postDelayed(this::awaitUsbDisconnect, 250);
    }

    private void openLinks() {
        android.util.Log.i("LSMeshRaw", "opening links usbPower=" + usbPowerState()
                + " wifiSwitch=" + android.provider.Settings.Global.getInt(
                        getContentResolver(), "wifi_on", -1)
                + " bluetoothSwitch=" + android.provider.Settings.Global.getInt(
                        getContentResolver(), "bluetooth_on", -1));
        running = true;
        for (Link link : links.values()) {
            link.open();
        }
        renderFrame();
    }

    private void renderFrame() {
        if (!running) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        Link previousKeeper = links.get(watchedKeeper);
        if (takeoverRequested && !controllerTakeover && previousKeeper.received >= 0
                && !previousKeeper.isFresh(now)) {
            promoteToController(now);
        }
        List<Integer> heard = new ArrayList<>();
        heard.add(localNode);
        for (Link link : links.values()) {
            if (link.isFresh(now)) {
                heard.add(link.peer);
            }
        }
        heard.sort(Integer::compare);

        // Frame membership changes at a local frame boundary, never in a FiRa round.
        if (frameStart < 0 || now - frameStart >= SLOT_MILLIS * frameMembers.size()) {
            frameStart = now;
            if (!frameMembers.equals(heard)) {
                android.util.Log.i("LSMeshRaw", "frame timestamp=" + now + " keeper="
                        + (controllerTakeover ? localNode : heard.get(0)) + " members=" + heard);
            }
            frameMembers = List.copyOf(heard);
            keeper = controllerTakeover ? localNode : heard.get(0);
        }
        int slot = (int) ((now - frameStart) / SLOT_MILLIS);
        StringBuilder output = new StringBuilder()
                .append("Local keeper estimate: ").append(keeper)
                .append("\nHeard roster: ").append(heard)
                .append("\nApp frame: ").append(frameMembers.size()).append(" slots")
                .append("\nCurrent slot node: ").append(frameMembers.get(slot))
                .append("\nJoin schedule preview: ").append(JoinSuperframe.JOIN_SLOTS)
                .append(" mini-slots at ").append(JoinSuperframe.JOIN_START_MS)
                .append(" ms (simulation only)\n");
        for (Link link : links.values()) {
            output.append('\n').append(link.peer).append(": ").append(link.status);
            if (link.isFresh(now)) {
                output.append(String.format(Locale.ROOT, " · %.2f m", link.distanceMeters));
            }
        }
        results.setText(output);
        main.postDelayed(tick, 100);
    }

    private void promoteToController(long now) {
        controllerTakeover = true;
        frameStart = -1;
        android.util.Log.i("LSMeshRaw", "controller takeover timestamp=" + now
                + " lostKeeper=" + watchedKeeper);
        for (Link link : links.values()) {
            main.removeCallbacks(link.retryOpen);
            link.close();
            link.received = -1;
            link.sampleTimestamp = -1;
            if (link.peer == watchedKeeper) {
                link.status = "Keeper lost";
            } else {
                link.status = "Waiting for successor session";
                main.postDelayed(link.retryOpen, SUCCESSOR_ARM_DELAY_MILLIS);
            }
        }
    }

    private void stop() {
        running = false;
        controllerTakeover = false;
        takeoverRequested = false;
        main.removeCallbacksAndMessages(null);
        for (Link link : links.values()) {
            link.close();
            Arrays.fill(link.key, (byte) 0);
            if (link.successorKey != null) Arrays.fill(link.successorKey, (byte) 0);
        }
        links.clear();
        frameStart = -1;
        disconnectedAt = -1;
        frameMembers = List.of();
        results.setText("Stopped");
    }

    @Override
    protected void onStop() {
        stop();
        super.onStop();
    }

    private static UwbAddress addressFor(int node) {
        return UwbAddress.fromBytes(new byte[]{(byte) (node >>> 8), (byte) node});
    }

    private final class Link {
        final int peer;
        final int sessionId;
        final boolean initiator;
        final byte[] successorKey;
        final Runnable retryOpen = this::open;
        final boolean useStatic;
        final byte[] key;
        final RangingDevice peerDevice;
        RangingSession session;
        long received = -1;
        long sampleTimestamp = -1;
        double distanceMeters;
        String status = "Waiting";

        Link(int peer, byte[] teamKey) throws GeneralSecurityException {
            this.peer = peer;
            useStatic = staticProfile.isChecked();
            initiator = localNode < peer;
            sessionId = (Math.min(localNode, peer) << 15) | Math.max(localNode, peer);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(teamKey, "HmacSHA256"));
            key = Arrays.copyOf(mac.doFinal(ByteBuffer.allocate(4).putInt(sessionId).array()), useStatic ? 8 : 16);
            successorKey = takeoverRequested && peer != watchedKeeper
                    ? Arrays.copyOf(mac.doFinal(ByteBuffer.allocate(4)
                    .putInt(sessionId | SUCCESSOR_SESSION_BIT).array()), useStatic ? 8 : 16)
                    : null;
            peerDevice = new RangingDevice.Builder().setUuid(new UUID(0, peer)).build();
        }

        boolean isFresh(long now) {
            return received >= 0 && now - received < PRESENCE_TIMEOUT_MILLIS;
        }

        void open() {
            if (!running || session != null || (controllerTakeover && successorKey == null)) {
                return;
            }
            boolean actsAsController = controllerTakeover || initiator;
            int activeSessionId = controllerTakeover ? sessionId | SUCCESSOR_SESSION_BIT : sessionId;
            byte[] activeKey = controllerTakeover ? successorKey : key;
            status = "Opening";
            try {
                UwbRangingParams params = new UwbRangingParams.Builder(
                        activeSessionId, useStatic ? UwbRangingParams.CONFIG_UNICAST_DS_TWR
                                : UwbRangingParams.CONFIG_PROVISIONED_UNICAST_DS_TWR,
                        addressFor(localNode), addressFor(peer))
                        .setComplexChannel(new UwbComplexChannel.Builder()
                                .setChannel(9)
                                .setPreambleIndex(useStatic ? 9 + Math.min(localNode, peer) % 4 : 10)
                                .build())
                        .setSessionKeyInfo(activeKey.clone())
                        .build();
                RawRangingDevice device = new RawRangingDevice.Builder()
                        .setRangingDevice(peerDevice).setUwbRangingParams(params).build();
                RangingConfig configuration = actsAsController
                        ? new RawInitiatorRangingConfig.Builder().addRawRangingDevice(device).build()
                        : new RawResponderRangingConfig.Builder().setRawRangingDevice(device).build();
                int role = actsAsController ? RangingPreference.DEVICE_ROLE_INITIATOR
                        : RangingPreference.DEVICE_ROLE_RESPONDER;
                RangingPreference preference = new RangingPreference.Builder(role, configuration)
                        .setSessionConfig(new SessionConfig.Builder().setAngleOfArrivalNeeded(false)
                                .setSensorFusionParams(new android.ranging.SensorFusionParams.Builder()
                                        .setSensorFusionEnabled(false).build()).build())
                        .build();
                LinkCallback callback = new LinkCallback();
                session = manager.createRangingSession(getMainExecutor(), callback);
                callback.owner = session;
                session.start(preference);
            } catch (IllegalArgumentException | IllegalStateException | SecurityException error) {
                retry("Unavailable (" + error.getClass().getSimpleName() + ")");
            }
        }

        void retry(String reason) {
            close();
            status = reason;
            main.removeCallbacks(retryOpen);
            main.postDelayed(retryOpen, RETRY_MILLIS);
        }

        void close() {
            RangingSession previous = session;
            session = null;
            if (previous != null) {
                previous.close();
            }
        }

        private final class LinkCallback implements RangingSession.Callback {
            RangingSession owner;

            private boolean isCurrent() {
                return running && owner == session;
            }

            @Override
            public void onOpened() {
                if (isCurrent()) status = "Open";
            }

            @Override
            public void onStarted(RangingDevice device, int technology) {
                if (isCurrent()) {
                    status = "Ranging";
                    if (controllerTakeover) {
                        android.util.Log.i("LSMeshRaw", "successor controller started peer=" + peer);
                    }
                }
            }

            @Override
            public void onResults(RangingDevice device, RangingData data) {
                if (!isCurrent() || !peerDevice.equals(device)
                        || data.getRangingTechnology() != RangingManager.UWB
                        || data.getTimestampMillis() <= sampleTimestamp
                        || data.getDistance() == null) {
                    return;
                }
                double distance = data.getDistance().getMeasurement();
                android.util.Log.i("LSMeshRaw", "peer=" + peer + " timestamp=" + data.getTimestampMillis()
                        + " distance=" + distance);
                if (Double.isFinite(distance) && distance >= 0) {
                    sampleTimestamp = data.getTimestampMillis();
                    received = SystemClock.elapsedRealtime();
                    distanceMeters = distance;
                    status = "Ranging";
                }
            }

            @Override
            public void onStopped(RangingDevice device, int reason) {
                if (isCurrent()) retry("Stopped (" + reason + ")");
            }

            @Override
            public void onClosed(int reason) {
                if (isCurrent()) retry("Closed (" + reason + ")");
            }

            @Override
            public void onOpenFailed(int reason) {
                if (isCurrent()) retry("Open failed (" + reason + ")");
            }
        }
    }
}
