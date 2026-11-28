package com.lsmesh.sarfusion;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

final class LocalRangeView extends View {
    private static final Uri SOURCE = Uri.parse("content://com.lsmesh.uwbstaging.ranges/latest");
    private static final Uri DUAL = Uri.parse("content://com.lsmesh.uwbstaging.ranges/dual");
    private static final Uri WIFI = Uri.parse("content://com.lsmesh.uwbstaging.ranges/wifi");
    private static final long FRESH_MS = 2000, EXPIRE_MS = 10000;
    private static final int FRESH = 0xff67deec, STALE = 0xfffdc379, LIGHT = 0xffe3f3f8;
    private record Edge(int first, int second, double meters, long timeMs, boolean local,
                        long mappedNs, long uncertaintyNs, int keeper) {
        String key() { return Math.min(first, second) + ":" + Math.max(first, second); }
    }
    private record Point(double x, double y) {}
    private record Layout(Map<Integer, Point> points, boolean fitted) {}
    private final int self = switch (Build.MODEL) {
        case "SM-F926U" -> 6;
        case "SM-G998U1" -> 21;
        case "SM-S908U" -> 22;
        case "SM-S948U1" -> 26;
        default -> 0;
    };
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final java.util.concurrent.atomic.AtomicInteger nextRange = new java.util.concurrent.atomic.AtomicInteger();
    private volatile List<Edge> edges = List.of();
    private long observedMs;
    private static final int RING_COUNT = 7;
    private static final double MIN_VIEWPORT_METERS = .05;
    private static final double MAX_VIEWPORT_METERS = 1024;
    private double viewportMeters;
    private boolean manualZoom;
    private double yaw;
    private final MagneticHeading compass;
    private final IndoorMotion indoor;
    private boolean headingLocked;
    private double headingReference = Double.NaN;
    private double headingOffset;
    private int headingRotation = -1;
    private double elevation = Math.PI / 6;
    private final ScaleGestureDetector pinch;
    private final GestureDetector orbit;
    private Layout layout = new Layout(Map.of(), false);
    private String lastFitStatus = "";
    private String fitStatus = "";

    LocalRangeView(Context context) {
        super(context);
        compass = new MagneticHeading(this);
        indoor = new IndoorMotion(this);
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                if (!Float.isFinite(factor) || factor <= 0) return false;
                manualZoom = true;
                viewportMeters = Math.max(MIN_VIEWPORT_METERS,
                    Math.min(MAX_VIEWPORT_METERS, visibleMeters() / factor));
                invalidate();
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
        orbit = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onScroll(MotionEvent down, MotionEvent move, float dx, float dy) {
                yaw = Math.IEEEremainder(yaw - dx / getWidth() * 2 * Math.PI, 2 * Math.PI);
                elevation = Math.max(Math.PI / 12, Math.min(Math.PI / 3,
                    elevation + dy / getHeight() * Math.PI));
                invalidate();
                return true;
            }
        });
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        pinch.onTouchEvent(event);
        if (event.getPointerCount() > 1) {
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            orbit.onTouchEvent(cancel);
            cancel.recycle();
        } else if (!pinch.isInProgress()) {
            orbit.onTouchEvent(event);
        }
        return true;
    }

    byte[] pressurePacket() { return indoor.pressurePacket(); }
    byte[] headingPacket() { return compass.packet(); }

    byte[] rangePacket() {
        long now = SystemClock.elapsedRealtime();
        var local = edges.stream().filter(edge -> edge.local && now - edge.timeMs <= FRESH_MS
            && now >= edge.timeMs && edge.mappedNs > 0).toList();
        if (local.isEmpty()) return null;
        Edge edge = local.get(Math.floorMod(nextRange.getAndIncrement(), local.size()));
        return java.nio.ByteBuffer.allocate(20).putLong(edge.mappedNs).putFloat((float) edge.meters)
            .putFloat(self).putFloat(edge.first == self ? edge.second : edge.first).array();
    }


    void startCompass() {
        compass.start();
        indoor.start();
    }

    void stopCompass() {
        compass.stop();
        indoor.stop();
        headingReference = Double.NaN;
    }

    void chooseIndoorReference() {
        var peers = new ArrayList<Integer>();
        for (Edge edge : edges) {
            if (!edge.local || age(edge) > FRESH_MS) continue;
            peers.add(edge.first == self ? edge.second : edge.first);
        }
        if (peers.isEmpty()) {
            android.widget.Toast.makeText(getContext(), "Waiting for a direct peer range",
                android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = peers.stream().map(LocalRangeView::name).toArray(String[]::new);
        new android.app.AlertDialog.Builder(getContext())
            .setTitle("Set same-height reference")
            .setMessage("Hold both phones still at the same height. Keep the selected peer fixed after capture. Pressure height is relative and drifts.")
            .setPositiveButton("Choose peer", (dialog, which) ->
                new android.app.AlertDialog.Builder(getContext())
                    .setTitle("Keep this peer fixed")
                    .setItems(names, (picker, index) -> {
                        String problem = indoor.baseline(peers.get(index));
                        android.widget.Toast.makeText(getContext(),
                            problem == null ? "Reference set for " + names[index] : problem,
                            android.widget.Toast.LENGTH_SHORT).show();
                    }).setNegativeButton("Cancel", null).show())
            .setNegativeButton("Cancel", null).show();
    }

    private String indoorStatus() {
        int peer = indoor.peer();
        Edge edge = link(self, peer);
        return indoor.estimate(edge != null && edge.local ? edge.mappedNs : 0,
            edge != null && edge.local ? edge.meters : Double.NaN, name(peer));
    }

    boolean toggleHeadingLock() {
        headingLocked = !headingLocked;
        if (!headingLocked) {
            yaw = Math.IEEEremainder(yaw + headingOffset, 2 * Math.PI);
            headingOffset = 0;
        }
        headingReference = Double.NaN;
        invalidate();
        return headingLocked;
    }

    private double cameraYaw(double heading) {
        if (!headingLocked) return yaw;
        var display = getDisplay();
        int rotation = display == null ? -1 : display.getRotation();
        if (!Double.isFinite(heading) || rotation != headingRotation) {
            headingReference = Double.NaN;
        }
        headingRotation = rotation;
        if (Double.isFinite(heading)) {
            if (!Double.isFinite(headingReference)) headingReference = heading + headingOffset;
            headingOffset = Math.IEEEremainder(headingReference - heading, 2 * Math.PI);
        }
        return yaw + headingOffset;
    }

    private String headingLabel(double heading) {
        String label = Double.isFinite(heading)
            ? "Magnetic heading " + Math.floorMod((int) Math.round(Math.toDegrees(heading)), 360) + "°"
            : "Magnetic heading unavailable";
        return label + " · " + compass.status();
    }

    void recenter() {
        headingReference = Double.NaN;
        headingOffset = 0;
        yaw = 0;
        elevation = Math.PI / 6;
        viewportMeters = 0;
        manualZoom = false;
        fitViewport();
        invalidate();
    }

    private double visibleMeters() { return viewportMeters > 0 ? viewportMeters : 1.0; }

    private void fitViewport() {
        if (manualZoom || getWidth() == 0 || getHeight() == 0) return;
        double farthest = 0;
        for (Edge edge : edges) {
            if ((edge.first == self || edge.second == self) && age(edge) <= FRESH_MS) {
                farthest = Math.max(farthest, edge.meters);
            }
        }
        if (farthest == 0) return;
        if (viewportMeters == 0) {
            double left = 0, right = 0;
            for (Point point : layout.points.values()) {
                left = Math.min(left, point.x);
                right = Math.max(right, point.x);
            }
            float radius = sceneRadius();
            boolean singlePeer = layout.points.size() <= 2;
            double span = singlePeer ? farthest : right - left;
            float target = sceneWidth() * (singlePeer ? 1f / 3 : 2f / 3);
            viewportMeters = Math.max(MIN_VIEWPORT_METERS,
                Math.max(farthest / .88, span * radius / target));
        } else if (farthest > viewportMeters) {
            viewportMeters = Math.min(MAX_VIEWPORT_METERS, Math.max(farthest * 1.12, viewportMeters * 1.5));
        }
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        fitViewport();
    }

    private boolean wideScene() { return getWidth() > getHeight() * 1.6f; }
    private float sceneWidth() { return getWidth() * (wideScene() ? .53f : 1f); }
    private boolean compactScene(float dp) { return !wideScene() && getHeight() < 390 * dp; }
    private int visibleEdgeRows(float dp) {
        return Math.min(edges.size(), Math.max(1, (int) (getHeight() / dp / 90)));
    }
    private RectF sceneBounds(float dp) {
        if (wideScene()) return new RectF(getWidth() - sceneWidth(), 0, getWidth(), getHeight());
        float top = (compactScene(dp) ? 80 : 158) * dp;
        int rows = Math.max(1, visibleEdgeRows(dp)) + (edges.size() > visibleEdgeRows(dp) ? 1 : 0);
        float bottom = getHeight() - (rows * 19 + 16) * dp;
        return new RectF(0, Math.min(top, Math.max(0, bottom - 1)), getWidth(), Math.max(1, bottom));
    }
    private float sceneRadius() {
        RectF bounds = sceneBounds(getResources().getDisplayMetrics().density);
        return Math.min(bounds.width() * .44f,
            bounds.height() * .45f / Math.max(.5f, (float) Math.sin(elevation)));
    }

    private Point project(Point point, double tilt, double cosine, double sine) {
        return new Point(point.x * cosine - point.y * sine,
            (point.x * sine + point.y * cosine) * tilt);
    }

    void refresh() {
        observedMs = SystemClock.elapsedRealtime();
        var latest = new LinkedHashMap<String, Edge>();
        for (Edge edge : edges) if (age(edge) <= EXPIRE_MS) latest.put(edge.key(), edge);
        readLocal(latest, SOURCE);
        readLocal(latest, DUAL);
        try (var in = getContext().getContentResolver().openInputStream(WIFI)) {
            if (in != null) {
                var rows = new JSONArray(readSnapshot(in));
                for (int i = 0; i < Math.min(12, rows.length()); i++) {
                    var row = rows.getJSONObject(i);
                    put(latest, new Edge(row.getInt("source"), row.getInt("target"),
                        row.getInt("millimeters") / 1000.0, row.getLong("receivedMs"), false,
                        row.optLong("mappedLocalNs"), row.optLong("uncertaintyNs", -1), row.optInt("keeper")));
                }
            }
        } catch (IOException | SecurityException | org.json.JSONException ignored) {
            // A missing Wi-Fi report does not imply the peer went offline.
        }
        edges = new ArrayList<>(latest.values());
        fitStatus = "Missing compatible measured links";
        layout = arrange();
        fitViewport();
        if (!lastFitStatus.equals(fitStatus)) {
            android.util.Log.i("LSMeshCloud", fitStatus);
            lastFitStatus = fitStatus;
        }
        String description = "Handset-centered range graph. " + mode() + ". Actual positions unavailable.";
        description += "\n" + headingLabel(compass.radians()) + "\n" + indoorStatus()
            + " · " + indoor.motionStatus();
        for (Edge edge : edges) description += "\n" + label(edge);
        setContentDescription(description);
        invalidate();
    }

    private void readLocal(Map<String, Edge> latest, Uri source) {
        try (var in = getContext().getContentResolver().openInputStream(source)) {
            if (in != null) {
                var data = new JSONObject(readSnapshot(in));
                long timestamp = data.getLong("writtenMonotonicMs");
                var readings = data.getJSONArray("readings");
                for (int i = 0; i < Math.min(4, readings.length()); i++) {
                    var row = readings.getJSONObject(i);
                    put(latest, new Edge(self, node(row.getString("peer")), row.getDouble("meters"),
                        row.optLong("receivedMonotonicMs", timestamp), true,
                        row.optLong("measurementNs"), 0, 0));
                }
            }
        } catch (IOException | SecurityException | org.json.JSONException ignored) {
            // Missing producers do not make the last measurement new.
        }
    }

    private void put(Map<String, Edge> latest, Edge edge) {
        if (!known(edge.first) || !known(edge.second) || edge.first == edge.second ||
            !Double.isFinite(edge.meters) || edge.meters < 0 || edge.meters >= 655 ||
            age(edge) < 0 || age(edge) > EXPIRE_MS) return;
        var prior = latest.get(edge.key());
        if (prior == null || prior.local == edge.local && edge.timeMs > prior.timeMs ||
            edge.local && !prior.local && age(edge) <= FRESH_MS ||
            !edge.local && prior.local && age(prior) > FRESH_MS && age(edge) <= FRESH_MS) {
            latest.put(edge.key(), edge);
        }
    }

    private long age(Edge edge) { return observedMs - edge.timeMs; }

    private Layout arrange() {
        var nodes = new TreeSet<Integer>();
        for (Edge edge : edges) {
            nodes.add(edge.first);
            nodes.add(edge.second);
        }
        nodes.remove(self);
        var points = new LinkedHashMap<Integer, Point>();
        points.put(self, new Point(0, 0));
        if (nodes.size() >= 2) {
            Layout fitted = fitCloud(nodes);
            if (fitted != null) return fitted;
        }
        int i = 0;
        for (int node : nodes) {
            double angle = nodes.size() == 1 ? -Math.PI / 4 : -Math.PI * .95 + i * Math.PI * .9 / (nodes.size() - 1);
            Edge direct = link(self, node);
            if (direct != null) {
                points.put(node, new Point(direct.meters * Math.cos(angle), direct.meters * Math.sin(angle)));
            }
            i++;
        }
        return new Layout(points, false);
    }

    private Layout fitCloud(TreeSet<Integer> nodes) {
        var all = new ArrayList<>(nodes);
        all.add(self);
        long oldest = Long.MAX_VALUE, newest = Long.MIN_VALUE;
        double span = 0;
        int clockKeeper = 0;
        for (int i = 0; i < all.size(); i++) for (int j = 0; j < i; j++) {
            Edge edge = link(all.get(i), all.get(j));
            if (edge == null || edge.meters <= 0 || age(edge) > FRESH_MS) return null;
            if (edge.mappedNs <= 0 || edge.uncertaintyNs < 0 ||
                (!edge.local && (edge.keeper == 0 || clockKeeper != 0 && edge.keeper != clockKeeper))) {
                fitStatus = "Waiting for compatible measurement clocks";
                return null;
            }
            if (!edge.local) clockKeeper = edge.keeper;
            oldest = Math.min(oldest, edge.mappedNs - edge.uncertaintyNs);
            newest = Math.max(newest, edge.mappedNs + edge.uncertaintyNs);
            span = Math.max(span, edge.meters);
        }
        if (newest - oldest > 250_000_000L) {
            fitStatus = "Measurement window exceeds 250 ms";
            return null;
        }
        fitStatus = "Measured distances do not close";
        int anchor = nodes.stream().max((a, b) ->
            Double.compare(link(self, a).meters, link(self, b).meters)).orElseThrow();
        double baseline = link(self, anchor).meters;
        var points = new LinkedHashMap<Integer, Point>();
        points.put(self, new Point(0, 0));
        points.put(anchor, new Point(baseline, 0));
        Integer firstOffAxis = null;
        for (int node : nodes) {
            if (node == anchor) continue;
            double fromSelf = link(self, node).meters, fromAnchor = link(anchor, node).meters;
            double x = (baseline * baseline + fromSelf * fromSelf - fromAnchor * fromAnchor) / (2 * baseline);
            double ySquared = fromSelf * fromSelf - x * x;
            if (ySquared <= 0) return null;
            double y = Math.sqrt(ySquared);
            if (firstOffAxis == null) firstOffAxis = node;
            else {
                Point p = points.get(firstOffAxis);
                double cross = link(node, firstOffAxis).meters;
                double same = Math.abs(Math.hypot(x - p.x, y - p.y) - cross);
                double opposite = Math.abs(Math.hypot(x - p.x, -y - p.y) - cross);
                if (Math.min(same, opposite) > Math.max(.015, span * .10)) return null;
                if (opposite < same) y = -y;
            }
            points.put(node, new Point(x, y));
        }
        fitStatus = "Relative fit: measurement window within 250 ms";
        return new Layout(points, true);
    }

    private Edge link(int a, int b) {
        for (Edge edge : edges)
            if (edge.first == a && edge.second == b || edge.first == b && edge.second == a) return edge;
        return null;
    }

    private static String readSnapshot(InputStream input) throws IOException {
        var data = new ByteArrayOutputStream();
        var buffer = new byte[1024];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (data.size() + count > 8192) throw new IOException("Oversized range snapshot");
            data.write(buffer, 0, count);
        }
        return new String(data.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int node(String name) {
        return switch (name) {
            case "Galaxy Z Fold3" -> 6;
            case "Galaxy S21 Ultra" -> 21;
            case "Galaxy S22 Ultra" -> 22;
            case "Galaxy S26 Ultra" -> 26;
            default -> 0;
        };
    }

    private static boolean known(int node) { return node == 6 || node == 21 || node == 22 || node == 26; }
    private static String name(int node) {
        return switch (node) {
            case 6 -> "Fold3";
            case 21 -> "S21";
            case 22 -> "S22";
            case 26 -> "S26";
            default -> "This handset";
        };
    }

    private String mode() {
        return layout.fitted ? "Relative point cloud · Z=0 · orientation and mirror illustrative" :
            "Range spokes · bearings illustrative";
    }

    private String label(Edge edge) {
        return String.format(Locale.US, "%s–%s  %.2f m  ·  %s%.1f s%s",
            name(edge.first), name(edge.second), edge.meters, age(edge) > FRESH_MS ? "Stale " : "",
            age(edge) / 1000.0, edge.local ? "" : " since Wi-Fi receipt");
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float dp = getResources().getDisplayMetrics().density;
        float w = getWidth(), h = getHeight();
        RectF scene = sceneBounds(dp);
        float x = scene.centerX(), y = scene.centerY();
        float radius = sceneRadius();
        double range = visibleMeters();
        float scale = radius / (float) range;
        float tilt = (float) Math.sin(elevation);
        double heading = compass.radians();
        double cameraYaw = cameraYaw(heading);
        double cosine = Math.cos(cameraYaw), sine = Math.sin(cameraYaw);
        canvas.drawColor(0xff101c23);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextSize(17 * dp);
        paint.setColor(LIGHT);
        canvas.drawText("Handset-centered range graph", 14 * dp, 26 * dp, paint);
        paint.setTextSize(12 * dp);
        paint.setColor(0xffa8c0cc);
        canvas.drawText(mode(), 14 * dp, 47 * dp, paint);
        if (compactScene(dp)) {
            canvas.drawText(String.format(Locale.US, "Outer ring %.2f m", range), 14 * dp, 65 * dp, paint);
        } else {
            canvas.drawText(fitStatus, 14 * dp, 64 * dp, paint);
            canvas.drawText(String.format(Locale.US, "Outer ring %.2f m  ·  %.3f m per ring", range, range / RING_COUNT), 14 * dp, 81 * dp, paint);
            canvas.drawText(headingLabel(heading), 14 * dp, 98 * dp, paint);
            if (headingLocked && !Double.isFinite(heading)) {
                canvas.drawText("Heading lock paused", 14 * dp, 115 * dp, paint);
            }
            canvas.drawText(indoorStatus(), 14 * dp, 132 * dp, paint);
            canvas.drawText(indoor.motionStatus(), 14 * dp, 149 * dp, paint);
        }
        if (Double.isFinite(heading)) {
            float cx = w - 28 * dp, cy = 47 * dp;
            canvas.save();
            canvas.rotate((float) -Math.toDegrees(heading), cx, cy);
            paint.setColor(FRESH);
            paint.setStrokeWidth(2 * dp);
            canvas.drawLine(cx, cy + 8 * dp, cx, cy - 8 * dp, paint);
            canvas.drawLine(cx, cy - 8 * dp, cx - 4 * dp, cy - 3 * dp, paint);
            canvas.drawLine(cx, cy - 8 * dp, cx + 4 * dp, cy - 3 * dp, paint);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("N", cx, cy - 12 * dp, paint);
            paint.setTextAlign(Paint.Align.LEFT);
            canvas.restore();
        }

        canvas.save();
        canvas.clipRect(scene);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp);
        paint.setColor(0xff253e4b);
        for (int i = 1; i <= RING_COUNT; i++) {
            float r = radius * i / RING_COUNT;
            canvas.drawOval(x - r, y - r * tilt, x + r, y + r * tilt, paint);
        }
        paint.setStrokeWidth(2 * dp);
        for (Edge edge : edges) {
            if (!layout.fitted && edge.first != self && edge.second != self) continue;
            Point a = layout.points.get(edge.first), b = layout.points.get(edge.second);
            if (a == null || b == null) continue;
            boolean stale = age(edge) > FRESH_MS;
            paint.setColor(stale ? STALE : FRESH);
            paint.setPathEffect(stale ? new DashPathEffect(new float[] {5 * dp, 4 * dp}, 0) : null);
            a = project(a, tilt, cosine, sine);
            b = project(b, tilt, cosine, sine);
            canvas.drawLine(x + (float)a.x * scale, y + (float)a.y * scale,
                x + (float)b.x * scale, y + (float)b.y * scale, paint);
        }
        paint.setPathEffect(null);
        paint.setStyle(Paint.Style.FILL);
        for (var entry : layout.points.entrySet()) {
            Point p = project(entry.getValue(), tilt, cosine, sine);
            float px = x + (float)p.x * scale, py = y + (float)p.y * scale;
            float r = (entry.getKey() == self ? 10 : 7) * dp;
            paint.setShader(new RadialGradient(px - r * .3f, py - r * .3f, r * 1.5f,
                new int[] {0xffefffff, entry.getKey() == self ? 0xff42c6df : 0xff708fda, 0xff25335a},
                null, Shader.TileMode.CLAMP));
            canvas.drawCircle(px, py, r, paint);
            paint.setShader(null);
        }
        paint.setColor(LIGHT);
        paint.setTextAlign(Paint.Align.CENTER);
        var placedLabels = new ArrayList<RectF>();
        for (var entry : layout.points.entrySet()) {
            Point p = project(entry.getValue(), tilt, cosine, sine);
            float px = x + (float)p.x * scale, py = y + (float)p.y * scale;
            String text = entry.getKey() == self ? "This handset" : name(entry.getKey());
            float half = paint.measureText(text) / 2 + 3 * dp;
            px = Math.max(w - sceneWidth() + half, Math.min(w - half, px));
            float below = py + 22 * dp;
            float above = py - 12 * dp;
            for (float baseline : new float[] {below, above, above - 15 * dp, below + 15 * dp}) {
                var bounds = new RectF(px - half, baseline - 13 * dp, px + half, baseline + 2 * dp);
                if (placedLabels.stream().anyMatch(other -> RectF.intersects(bounds, other))) continue;
                if (!canvas.quickReject(bounds)) {
                    paint.setColor(LIGHT);
                    canvas.drawText(text, px, baseline, paint);
                    placedLabels.add(bounds);
                    break;
                }
            }
        }
        canvas.restore();
        paint.setTextAlign(Paint.Align.LEFT);
        float step = 19 * dp;
        int shown = visibleEdgeRows(dp);
        int hidden = edges.size() - shown;
        float labelY = h - ((Math.max(1, shown) + (hidden > 0 ? 1 : 0)) * step + 9 * dp);
        if (edges.isEmpty()) {
            paint.setColor(0xffa8c0cc);
            canvas.drawText("Waiting for actual UWB ranges", 14 * dp, labelY, paint);
        }
        for (Edge edge : edges.stream().sorted(java.util.Comparator.comparing(
                e -> e.first != self && e.second != self)).limit(shown).toList()) {
            paint.setColor(age(edge) > FRESH_MS ? STALE : FRESH);
            canvas.drawText(label(edge), 14 * dp, labelY, paint);
            paint.setStrokeWidth(dp);
            canvas.drawLine(14 * dp, labelY + 4 * dp,
                14 * dp + (wideScene() ? w - sceneWidth() - 28 * dp : w - 28 * dp)
                    * (float) Math.min(1, edge.meters / range), labelY + 4 * dp, paint);
            labelY += step;
        }
        if (hidden > 0) {
            paint.setColor(0xffa8c0cc);
            canvas.drawText("+" + hidden + " more links in graph", 14 * dp, labelY, paint);
        }
    }
}
