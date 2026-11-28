package com.lsmesh.sarfusion;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;
import android.view.View;
import java.util.ArrayDeque;
import java.util.Locale;

final class IndoorMotion implements SensorEventListener {
    private record Pressure(long ns, float hpa, int sequence, int accuracy) {}
    private static final long SECOND = 1_000_000_000L;
    private static final long MAX_SKEW = 250_000_000L;
    private final SensorManager manager;
    private final Sensor pressure;
    private final Sensor linear;
    private final Sensor gyro;
    private final ArrayDeque<Pressure> pressures = new ArrayDeque<>();
    private int sequence;
    private volatile Pressure latestPressure;
    private long stillSince;
    private long linearNs;
    private long gyroNs;
    private double linearSquared;
    private double gyroSquared;
    private int referencePeer;
    private long referenceNs;
    private double referencePressure;

    IndoorMotion(View view) {
        manager = view.getContext().getSystemService(SensorManager.class);
        pressure = sensor(Sensor.TYPE_PRESSURE);
        linear = sensor(Sensor.TYPE_LINEAR_ACCELERATION);
        gyro = sensor(Sensor.TYPE_GYROSCOPE);
    }

    private Sensor sensor(int type) { return manager == null ? null : manager.getDefaultSensor(type); }

    void start() {
        if (manager == null) return;
        for (Sensor sensor : new Sensor[]{pressure, linear, gyro}) {
            if (sensor != null) manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI);
        }
    }

    void stop() {
        if (manager != null) manager.unregisterListener(this);
        pressures.clear();
        latestPressure = null;
        stillSince = linearNs = gyroNs = referenceNs = 0;
    }

    byte[] pressurePacket() {
        Pressure current = latestPressure;
        if (current == null || SystemClock.elapsedRealtimeNanos() - current.ns > SECOND) return null;
        return java.nio.ByteBuffer.allocate(20).putInt(current.sequence).putLong(current.ns)
            .putFloat(current.hpa).putInt(current.accuracy).array();
    }

    private boolean motionFresh(long now) {
        return linearNs > 0 && gyroNs > 0 && now - Math.min(linearNs, gyroNs) <= MAX_SKEW;
    }

    @Override public void onSensorChanged(SensorEvent event) {
        long time = event.timestamp;
        int type = event.sensor.getType();
        if (type == Sensor.TYPE_PRESSURE) {
            float value = event.values[0];
            if (!Float.isFinite(value) || value < 250 || value > 1150 || event.accuracy == 0 ||
                (!pressures.isEmpty() && time <= pressures.getLast().ns)) return;
            latestPressure = new Pressure(time, value, ++sequence, event.accuracy);
            pressures.addLast(latestPressure);
            while (!pressures.isEmpty() && time - pressures.getFirst().ns > 2 * SECOND) pressures.removeFirst();
            return;
        }
        double squared = 0;
        for (int i = 0; i < 3; i++) squared += event.values[i] * (double) event.values[i];
        if (!Double.isFinite(squared) || event.accuracy == 0) return;
        boolean uninterrupted = motionFresh(time);
        if (type == Sensor.TYPE_LINEAR_ACCELERATION && time > linearNs) {
            linearNs = time;
            linearSquared = squared;
        } else if (type == Sensor.TYPE_GYROSCOPE && time > gyroNs) {
            gyroNs = time;
            gyroSquared = squared;
        } else return;
        if (!motionFresh(time) || linearSquared > .30 * .30 || gyroSquared > .10 * .10) stillSince = 0;
        else if (stillSince == 0 || !uninterrupted) stillSince = time;
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {
        if (accuracy != 0) return;
        if (sensor == pressure) {
            pressures.clear();
            latestPressure = null;
        }
        else if (sensor == linear) linearNs = stillSince = 0;
        else if (sensor == gyro) gyroNs = stillSince = 0;
    }

    String baseline(int peer) {
        long now = SystemClock.elapsedRealtimeNanos();
        if (pressure == null || linear == null || gyro == null) return "Required pressure or motion sensor unavailable";
        if (!motionFresh(now) || stillSince == 0 || now - stillSince < SECOND) return "Hold both phones still at the same height";
        int count = 0;
        double sum = 0, low = Double.POSITIVE_INFINITY, high = 0;
        for (Pressure point : pressures) {
            if (now - point.ns > SECOND) continue;
            sum += point.hpa;
            low = Math.min(low, point.hpa);
            high = Math.max(high, point.hpa);
            count++;
        }
        if (count < 3 || now - pressures.getLast().ns > MAX_SKEW || high - low > .04)
            return "Wait for stable, fresh pressure";
        referencePressure = sum / count;
        referencePeer = peer;
        referenceNs = now;
        return null;
    }

    int peer() { return referencePeer; }

    String motionStatus() {
        long now = SystemClock.elapsedRealtimeNanos();
        if (linear == null || gyro == null) return "Motion sensors unavailable";
        if (!motionFresh(now)) return "Motion data unavailable";
        if (stillSince != 0 && now - stillSince >= SECOND) return "Low motion";
        return "Motion detected";
    }

    String estimate(long rangeNs, double slant, String peerName) {
        long now = SystemClock.elapsedRealtimeNanos();
        if (pressure == null) return "Pressure sensor unavailable";
        if (referenceNs == 0 || now - referenceNs > 300 * SECOND) return "Set a same-height peer reference";
        if (pressures.isEmpty() || now - pressures.getLast().ns > MAX_SKEW) return "Pressure data unavailable";
        double height = heightMeters(referencePressure, pressures.getLast().hpa);
        String vertical = String.format(Locale.US, "Pressure height %+.2f m", height);
        if (!Double.isFinite(slant) || rangeNs < referenceNs || now - rangeNs > SECOND || now < rangeNs)
            return vertical + " · waiting for " + peerName;
        double sum = 0, low = Double.POSITIVE_INFINITY, high = 0;
        int count = 0;
        for (Pressure point : pressures) {
            if (Math.abs(point.ns - rangeNs) > MAX_SKEW) continue;
            sum += point.hpa;
            low = Math.min(low, point.hpa);
            high = Math.max(high, point.hpa);
            count++;
        }
        if (count < 2 || high - low > .06) return vertical + " · pressure/range not aligned";
        height = heightMeters(referencePressure, sum / count);
        double horizontal = horizontalMeters(slant, height);
        if (!Double.isFinite(horizontal)) return vertical + " · range/height inconsistent";
        return String.format(Locale.US, "%s horizontal %.2f m · Δh %+.2f m", peerName, horizontal, height);
    }

    static double heightMeters(double reference, double sample) {
        return 44330 * (1 - Math.pow(sample / reference, .1903));
    }

    static double horizontalMeters(double slant, double vertical) {
        if (slant < 0 || Math.abs(vertical) > slant) return Double.NaN;
        return Math.sqrt((slant - vertical) * (slant + vertical));
    }
}
