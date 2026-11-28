package com.lsmesh.sarfusion;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Locale;

public final class FusionActivity extends Activity {
    private static final String ORIGIN = "http://127.0.0.1:18769";
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private WebView dashboard;
    private TextView status;
    private boolean failed;
    private PeerPositionLink peerPosition;
    private ScrollView positionDashboard;
    private LocalRangeView localRanges;
    private Button recenter;
    private Button headingLock;
    private Button pressureButton;
    private PressureBluetooth pressureBluetooth;
    private PressureMotionCapture pressureMotion;
    private FusionRanging ranging;
    private Button startUwb;
    private Button scanRoster;
    private boolean handsetView;
    private String lastUwbStatus = "Open Roster setup to prepare UWB.";
    private static final int PRESSURE_PERMISSIONS = 72;
    private final android.os.Handler refresh = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable pollRanges = new Runnable() {
        @Override public void run() {
            if (localRanges.getVisibility() != View.VISIBLE) return;
            localRanges.refresh();
            refresh.postDelayed(this, 650);
        }
    };
    private final TextView[] positionTitles = new TextView[2];
    private final TextView[] positionDetails = new TextView[2];

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(16, 28, 35));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(5), dp(8), dp(5));
        TextView title = new TextView(this);
        title.setText("LS Mesh 3D SAR Fusion");
        title.setTextColor(Color.WHITE);
        title.setTextSize(19);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button reconnect = new Button(this);
        reconnect.setText("Desktop");
        reconnect.setOnClickListener(view -> connect());
        header.addView(reconnect);
        Button local = new Button(this);
        local.setText("Local");
        local.setOnClickListener(view -> openHandsetView());
        header.addView(local);
        if (android.os.Build.MODEL.equals("SM-F926U")) {
            Button direct = new Button(this);
            direct.setText("V2 BLE");
            direct.setOnClickListener(view -> openPeerPosition());
            header.addView(direct);
        }
        root.addView(header);

        LinearLayout controls = new LinearLayout(this);
        startUwb = new Button(this);
        startUwb.setText("Start UWB");
        startUwb.setOnClickListener(view -> {
            if (ranging.isRanging()) {
                ranging.stop();
                directStatus("UWB stopped. Refresh radio settings in Roster setup before restarting.");
            } else {
                if (!handsetView) openHandsetView();
                ranging.startPrepared();
            }
        });
        addCompactControl(controls, startUwb);
        Button setup = new Button(this);
        setup.setText("Roster setup");
        setup.setOnClickListener(view -> {
            if (!handsetView) {
                openHandsetView();
            }
            ranging.showSetup();
        });
        addCompactControl(controls, setup);
        Button rangeGraph = new Button(this);
        rangeGraph.setText("Range graph");
        rangeGraph.setOnClickListener(view -> openLocalRanges());
        addCompactControl(controls, rangeGraph);
        root.addView(controls);
        scanRoster = new Button(this);
        scanRoster.setText("Scan controller’s roster QR");
        scanRoster.setVisibility(View.GONE);
        scanRoster.setOnClickListener(view -> {
            if (!handsetView) openHandsetView();
            ranging.scanControllerRoster();
        });
        root.addView(scanRoster);
        ranging = new FusionRanging(this, this::directStatus);

        status = new TextView(this);
        status.setTextColor(Color.rgb(178, 203, 214));
        status.setPadding(dp(14), dp(4), dp(14), dp(8));
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        recenter = new Button(this);
        recenter.setText("Recenter");
        recenter.setOnClickListener(view -> localRanges.recenter());
        headingLock = new Button(this);
        headingLock.setText("Lock heading");
        headingLock.setOnClickListener(view -> headingLock.setText(
            localRanges.toggleHeadingLock() ? "Unlock heading" : "Lock heading"));
        statusRow.addView(headingLock);
        statusRow.addView(recenter);
        root.addView(statusRow);
        pressureButton = new Button(this);
        pressureButton.setText("Send pressure to PC");
        pressureButton.setOnClickListener(view -> togglePressureBluetooth());
        root.addView(pressureButton);

        dashboard = new WebView(this);
        dashboard.setBackgroundColor(Color.rgb(16, 28, 35));
        WebSettings settings = dashboard.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        dashboard.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !(allowed(request.getUrl()) || handsetView && nativeAsset(request.getUrl()));
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (nativeAsset(request.getUrl())) return handsetResource(request);
                if (allowed(request.getUrl()) || "GET".equals(request.getMethod()) && allowedMapTile(request.getUrl())) return null;
                return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) disconnected();
            }

            @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
                if (request.isForMainFrame()) disconnected();
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (!failed && handsetView && nativeAsset(Uri.parse(url))) {
                    dashboard.setVisibility(View.VISIBLE);
                } else if (!failed && allowed(Uri.parse(url))) {
                    dashboard.setVisibility(View.VISIBLE);
                    status.setText("Desktop Fusion feed · USB");
                }
            }
        });
        root.addView(dashboard, new LinearLayout.LayoutParams(-1, 0, 1));
        positionDashboard = makePositionDashboard();
        positionDashboard.setVisibility(View.GONE);
        root.addView(positionDashboard, new LinearLayout.LayoutParams(-1, 0, 1));
        localRanges = new LocalRangeView(this);
        pressureBluetooth = new PressureBluetooth(this, kind -> switch (kind) {
            case 0 -> localRanges.pressurePacket();
            case 1 -> pressureMotion.motionPacket(false);
            case 2 -> pressureMotion.motionPacket(true);
            case 3 -> localRanges.headingPacket();
            case 4 -> localRanges.rangePacket();
            default -> null;
        }, this::pressureStatus);
        pressureMotion = new PressureMotionCapture(this,
            message -> runOnUiThread(() -> android.widget.Toast.makeText(this, message,
                android.widget.Toast.LENGTH_LONG).show()));
        root.addView(localRanges, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        openHandsetView();
    }

    private void openLocalRanges() {
        handsetView = false;
        scanRoster.setVisibility(View.GONE);
        closePeerPosition();
        failed = true;
        dashboard.stopLoading();
        dashboard.setVisibility(View.GONE);
        positionDashboard.setVisibility(View.GONE);
        localRanges.setVisibility(View.VISIBLE);
        recenter.setVisibility(View.VISIBLE);
        headingLock.setVisibility(View.VISIBLE);
        localRanges.startCompass();
        pressureButton.setVisibility(View.VISIBLE);
        status.setText("Set peer reference");
        status.setOnClickListener(view -> localRanges.chooseIndoorReference());
        refresh.removeCallbacks(pollRanges);
        refresh.post(pollRanges);
    }

    private void addCompactControl(LinearLayout row, Button button) {
        int horizontalPadding = Math.round(4 * getResources().getDisplayMetrics().density);
        button.setPaddingRelative(horizontalPadding, button.getPaddingTop(),
            horizontalPadding, button.getPaddingBottom());
        button.setMaxLines(2);
        row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
    }

    private void pressureStatus(String message) {
        runOnUiThread(() -> {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show();
            if (pressureBluetooth.active()) pressureMotion.start();
            else pressureMotion.stop();
            pressureButton.setText(pressureBluetooth.active() ? "Stop pressure and IMU" : "Send pressure to PC");
            localRanges.setKeepScreenOn(pressureBluetooth.active());
        });
    }

    private void togglePressureBluetooth() {
        if (pressureBluetooth.active()) {
            stopPressureBluetooth();
            return;
        }
        var connect = android.Manifest.permission.BLUETOOTH_CONNECT;
        var advertise = android.Manifest.permission.BLUETOOTH_ADVERTISE;
        if (checkSelfPermission(connect) != android.content.pm.PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(advertise) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{connect, advertise}, PRESSURE_PERMISSIONS);
            return;
        }
        pressureBluetooth.start();
    }

    private void stopPressureBluetooth() {
        pressureBluetooth.stop();
        pressureMotion.stop();
        pressureButton.setText("Send pressure to PC");
        localRanges.setKeepScreenOn(false);
    }

    @Override protected void onResume() {
        super.onResume();
        if (localRanges.getVisibility() == View.VISIBLE) localRanges.startCompass();
        refresh.removeCallbacks(pollRanges);
        refresh.post(pollRanges);
    }

    @Override protected void onPause() {
        refresh.removeCallbacks(pollRanges);
        super.onPause();
    }


    private void connect() {
        handsetView = false;
        closePeerPosition();
        positionDashboard.setVisibility(View.GONE);
        localRanges.setVisibility(View.GONE);
        recenter.setVisibility(View.GONE);
        headingLock.setVisibility(View.GONE);
        pressureButton.setVisibility(View.GONE);
        stopPressureBluetooth();
        status.setOnClickListener(null);
        localRanges.stopCompass();
        failed = false;
        dashboard.setVisibility(View.INVISIBLE);
        status.setText("Connecting to desktop Fusion…");
        dashboard.loadUrl(ORIGIN + "/fusion/index.html?viewer=android");
    }

    private void openHandsetView() {
        if (handsetView && !failed) return;
        closePeerPosition();
        positionDashboard.setVisibility(View.GONE);
        localRanges.setVisibility(View.GONE);
        localRanges.stopCompass();
        recenter.setVisibility(View.GONE);
        headingLock.setVisibility(View.GONE);
        pressureButton.setVisibility(View.GONE);
        stopPressureBluetooth();
        status.setOnClickListener(null);
        handsetView = true;
        failed = false;
        dashboard.setVisibility(View.VISIBLE);
        directStatus(lastUwbStatus);
        dashboard.loadUrl("https://" + ASSET_HOST + "/fusion/index.html?viewer=standalone#demo-ranges");
    }

    private void directStatus(String message) {
        lastUwbStatus = message;
        if (handsetView) status.setText(message);
        boolean pending = ranging != null && ranging.isRanging();
        startUwb.setText(pending ? "Stop UWB" : "Start UWB");
        scanRoster.setVisibility(handsetView && ranging != null && ranging.isResponder() && !pending
            ? View.VISIBLE : View.GONE);
    }

    private static boolean nativeAsset(Uri url) {
        return "https".equals(url.getScheme()) && ASSET_HOST.equals(url.getHost())
            && url.getUserInfo() == null && url.getPort() == -1;
    }

    private WebResourceResponse handsetResource(WebResourceRequest request) {
        String path = request.getUrl().getPath();
        if ("GET".equals(request.getMethod()) && "/api/demo-ranges".equals(path)) {
            String json = ranging.snapshot();
            var response = new WebResourceResponse("application/json", "UTF-8", new ByteArrayInputStream(
                json.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            String model = android.os.Build.MODEL.replaceAll("[^a-zA-Z0-9 ._-]", "");
            response.setResponseHeaders(java.util.Map.of("Cache-Control", "no-store",
                "X-LSMESH-Range-Origin", model, "X-LSMESH-Range-Mode", "native-handset",
                "X-LSMESH-Plot-Generation", Long.toString(ranging.getPlotGeneration())));
            return response;
        }
        if ("GET".equals(request.getMethod()) && path != null && !path.contains("..")
                && path.matches("/(fusion|fusion-live|vendor/maplibre)/[a-zA-Z0-9_.-]+")) {
            String mime = path.endsWith(".mjs") ? "text/javascript"
                : path.endsWith(".css") ? "text/css" : "text/html";
            try {
                return new WebResourceResponse(mime, "UTF-8", getAssets().open(path.substring(1)));
            } catch (java.io.IOException ignored) {
                // The packaged asset set is intentionally limited to Fusion.
            }
        }
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
            java.util.Map.of(), new ByteArrayInputStream(new byte[0]));
    }

    private void openPeerPosition() {
        if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.BLUETOOTH_CONNECT}, 71);
            return;
        }
        var manager = getSystemService(android.bluetooth.BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            status.setText("Turn on Bluetooth to connect to V2 06");
            return;
        }
        var devices = adapter.getBondedDevices().stream()
            .filter(device -> "LSMESH-06".equals(device.getName()))
            .collect(java.util.stream.Collectors.toList());
        if (devices.size() != 1) {
            status.setText("Exactly one previously bonded LSMESH-06 board is required");
            return;
        }
        new android.app.AlertDialog.Builder(this)
            .setTitle("Use bonded V2 06?")
            .setMessage("This view receives node positions over the mesh. If Staging owns this board’s Bluetooth connection, disconnect that link first.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Connect", (dialog, which) -> {
                closePeerPosition();
                dashboard.stopLoading();
                failed = true;
                dashboard.setVisibility(View.GONE);
                localRanges.setVisibility(View.GONE);
                recenter.setVisibility(View.GONE);
                headingLock.setVisibility(View.GONE);
                pressureButton.setVisibility(View.GONE);
                stopPressureBluetooth();
                status.setOnClickListener(null);
                localRanges.stopCompass();
                positionDashboard.setVisibility(View.VISIBLE);
                peerPosition = new PeerPositionLink(this, devices.get(0), status::setText, this::showPositions);
            }).show();
    }

    private ScrollView makePositionDashboard() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(14), dp(8), dp(14), dp(16));
        scroll.addView(list);
        TextView heading = new TextView(this);
        heading.setText("Node positions");
        heading.setTextColor(Color.WHITE);
        heading.setTextSize(21);
        list.addView(heading);
        for (int i = 0; i < positionTitles.length; i++) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundColor(Color.rgb(24, 42, 52));
            card.setPadding(dp(12), dp(10), dp(12), dp(12));
            var layout = new LinearLayout.LayoutParams(-1, -2);
            layout.topMargin = dp(10);
            list.addView(card, layout);
            var title = new TextView(this);
            title.setTextSize(17);
            card.addView(title);
            positionTitles[i] = title;
            var details = new TextView(this);
            details.setTextColor(Color.rgb(218, 230, 236));
            details.setTextSize(14);
            card.addView(details);
            positionDetails[i] = details;
        }
        return scroll;
    }

    private void showPositions(List<PeerPositionLink.PositionRow> rows) {
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var fix = row.fix();
            String label = fix == null ? "Unavailable" : row.fresh() ? "Fresh" : "Stale";
            String name = row.node() == 22 ? "Galaxy S22 Ultra" : "Galaxy S26 Ultra";
            positionTitles[i].setText(name + " · " + row.node() + " · " + label);
            positionTitles[i].setTextColor(row.fresh() ? Color.rgb(109, 226, 157)
                : fix == null ? Color.rgb(178, 203, 214) : Color.rgb(255, 199, 112));
            String details = fix == null
                ? row.unavailable() ? "Phone reported position unavailable" : "Waiting for a phone position"
                : String.format(Locale.US,
                    "Local X east %.2f m  ·  Y north %.2f m\nFrame %s\nHorizontal uncertainty ±%.2f m  ·  %.1f s old",
                    fix.east(), fix.north(), fix.frame(), fix.uncertainty(), row.ageMs() / 1000.0);
            positionDetails[i].setText(details + "\nRaw Z unavailable  ·  Relative Z unavailable\nFloor unknown");
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == FusionRanging.REQUEST) {
            ranging.onPermissions();
            return;
        }
        if (request == PRESSURE_PERMISSIONS && results.length == 2 &&
                results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                results[1] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pressureBluetooth.start();
            return;
        }
        if (request == 71 && results.length > 0 &&
                results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) openPeerPosition();
    }

    private void closePeerPosition() {
        if (peerPosition == null) return;
        peerPosition.close();
        peerPosition = null;
    }

    private void disconnected() {
        failed = true;
        dashboard.setVisibility(View.INVISIBLE);
        status.setText(handsetView ? "The built-in Fusion view could not load."
            : "Desktop feed unavailable. Connect to the Fusion PC by USB and enable its local relay, then tap Reconnect.");
    }

    private static boolean allowed(Uri uri) {
        return "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())
            && uri.getPort() == 18769 && uri.getUserInfo() == null;
    }

    private static boolean allowedMapTile(Uri uri) {
        if (!"https".equals(uri.getScheme()) || uri.getUserInfo() != null ||
            uri.getPort() != -1 && uri.getPort() != 443 || uri.getPath() == null) return false;
        if ("server.arcgisonline.com".equals(uri.getHost())) {
            return uri.getPath().matches("/ArcGIS/rest/services/(World_Imagery|World_Topo_Map)/MapServer/tile/.*");
        }
        if ("clarity.maptiles.arcgis.com".equals(uri.getHost())) {
            return uri.getPath().startsWith("/arcgis/rest/services/World_Imagery/MapServer/tile/");
        }
        if ("tiles.arcgis.com".equals(uri.getHost())) {
            return uri.getPath().matches("/tiles/hGdibHYSPO59RG1h/arcgis/rest/services/(orthos2023|MassGIS_Level3_Parcels)/MapServer/tile/.*");
        }
        if ("basemap.nationalmap.gov".equals(uri.getHost())) {
            return uri.getPath().matches("/arcgis/rest/services/(USGSImageryOnly|USGSImageryTopo)/MapServer/tile/.*");
        }
        if ("a.tile.opentopomap.org".equals(uri.getHost())) return uri.getPath().matches("/[0-9]+/[0-9]+/[0-9]+\\.png");
        if (!"tiles.openfreemap.org".equals(uri.getHost())) return false;
        String path = uri.getPath();
        return path.equals("/styles/bright") || path.startsWith("/planet") ||
            path.startsWith("/natural_earth/") || path.startsWith("/sprites/") || path.startsWith("/fonts/");
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onDestroy() {
        ranging.close();
        closePeerPosition();
        dashboard.destroy();
        super.onDestroy();
    }

    @Override protected void onStop() {
        ranging.stop();
        if (handsetView) directStatus("UWB paused. Refresh radio settings in Roster setup before restarting.");
        stopPressureBluetooth();
        localRanges.stopCompass();
        if (peerPosition != null) {
            closePeerPosition();
            status.setText("V2 BLE paused · tap V2 BLE to reconnect");
        }
        super.onStop();
    }
}
