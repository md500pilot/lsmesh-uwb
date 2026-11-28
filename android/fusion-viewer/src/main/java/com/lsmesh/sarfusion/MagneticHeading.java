package com.lsmesh.sarfusion;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;
import android.view.Surface;
import android.view.View;

final class MagneticHeading implements SensorEventListener {
    private final View view;
    private final SensorManager manager;
    private final Sensor sensor;
    private final float[] matrix = new float[9];
    private final float[] screenMatrix = new float[9];
    private final float[] angles = new float[3];
    private boolean active;
    private int rotation = -1;
    private long sampleNs;
    private long validNs;
    private volatile byte[] latestPacket;

    byte[] packet() { return latestPacket; }

    private double yaw;
    private double accuracyDegrees;
    private String quality = "waiting for sensor";

    MagneticHeading(View view) {
        this.view = view;
        manager = view.getContext().getSystemService(SensorManager.class);
        sensor = manager == null ? null : manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
    }

    void start() {
        if (active || sensor == null) return;
        active = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI);
        quality = active ? "waiting for sensor" : "sensor unavailable";
    }

    void stop() {
        if (active) manager.unregisterListener(this);
        active = false;
        validNs = 0;
        sampleNs = 0;
        latestPacket = null;
    }

    double radians() { return usable() ? yaw : Double.NaN; }

    private boolean usable() {
        long ageNs = SystemClock.elapsedRealtimeNanos() - validNs;
        return active && validNs != 0 && ageNs >= 0 && ageNs < 1_500_000_000L;
    }

    String status() {
        if (sensor == null) return "fused compass unavailable";
        if (!usable()) return validNs == 0 ? quality : "sensor data stale";
        return Double.isFinite(accuracyDegrees)
            ? String.format(java.util.Locale.US, "estimated ±%.0f°", accuracyDegrees)
            : "estimated accuracy unavailable";
    }

    @Override public void onSensorChanged(SensorEvent event) {
        var display = view.getDisplay();
        if (!active || display == null || event.timestamp <= sampleNs) return;
        int screenRotation = display.getRotation();
        int axisX = SensorManager.AXIS_X, axisY = SensorManager.AXIS_Y;
        switch (screenRotation) {
            case Surface.ROTATION_90 -> { axisX = SensorManager.AXIS_Y; axisY = SensorManager.AXIS_MINUS_X; }
            case Surface.ROTATION_180 -> { axisX = SensorManager.AXIS_MINUS_X; axisY = SensorManager.AXIS_MINUS_Y; }
            case Surface.ROTATION_270 -> { axisX = SensorManager.AXIS_MINUS_Y; axisY = SensorManager.AXIS_X; }
            default -> { }
        }
        SensorManager.getRotationMatrixFromVector(matrix, event.values);
        if (!SensorManager.remapCoordinateSystem(matrix, axisX, axisY, screenMatrix)) return;
        double uncertainty = event.values.length > 4 && event.values[4] >= 0
            ? Math.toDegrees(event.values[4]) : Double.NaN;
        if (Math.hypot(screenMatrix[1], screenMatrix[4]) < .25) {
            quality = "tilt phone flatter";
            validNs = 0;
            latestPacket = null;
        } else if (event.accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW || uncertainty > 25) {
            quality = "low accuracy · calibrate away from metal";
            validNs = 0;
            latestPacket = null;
        } else {
            double measured = SensorManager.getOrientation(screenMatrix, angles)[0];
            if (!Double.isFinite(measured)) return;
            double dt = (event.timestamp - sampleNs) / 1e9;
            if (!usable() || rotation != screenRotation) yaw = measured;
            else yaw = Math.IEEEremainder(yaw + Math.min(1, dt / .20)
                * Math.IEEEremainder(measured - yaw, 2 * Math.PI), 2 * Math.PI);
            validNs = event.timestamp;
            accuracyDegrees = uncertainty;
            latestPacket = java.nio.ByteBuffer.allocate(20).putLong(validNs)
                .putFloat((float) ((Math.toDegrees(yaw) + 360) % 360))
                .putFloat((float) uncertainty).putFloat(event.accuracy).array();
        }
        rotation = screenRotation;
        sampleNs = event.timestamp;
        view.invalidate();
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {
        if (accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) {
            validNs = 0;
            latestPacket = null;
            quality = "low accuracy · calibrate away from metal";
            view.invalidate();
        }
    }
}
