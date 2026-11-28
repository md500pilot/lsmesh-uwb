package com.lsmesh.sarfusion;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

final class PressureMotionCapture {
    private final Context context;
    private final Consumer<String> status;
    private volatile Session current;

    byte[] motionPacket(boolean gyro) {
        Session session = current;
        return session == null ? null : gyro ? session.latestGyro : session.latestLinear;
    }

    PressureMotionCapture(Context context, Consumer<String> status) {
        this.context = context;
        this.status = status;
    }

    void start() {
        if (current != null) return;
        var manager = context.getSystemService(SensorManager.class);
        if (manager == null) {
            status.accept("Motion logging unavailable");
            return;
        }
        var thread = new HandlerThread("Pressure and IMU capture");
        thread.start();
        Session session = new Session(manager, thread);
        current = session;
        session.handler.post(session::open);
    }

    void stop() {
        Session session = current;
        current = null;
        if (session != null) session.handler.post(session::close);
    }

    private final class Session implements SensorEventListener {
        private final SensorManager manager;
        private final HandlerThread thread;
        private final Handler handler;
        private final float[] rotation = new float[9];
        private BufferedWriter writer;
        private volatile byte[] latestGyro;
        private volatile byte[] latestLinear;
        private long attitudeNs;
        private long lastFlushNs;

        Session(SensorManager manager, HandlerThread thread) {
            this.manager = manager;
            this.thread = thread;
            handler = new Handler(thread.getLooper());
        }

        void open() {
            try {
                var dir = context.getFilesDir().toPath().resolve("pressure-motion");
                Files.createDirectories(dir);
                writer = Files.newBufferedWriter(dir.resolve("motion-" + System.currentTimeMillis() + ".csv"),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                writer.write("stream,acquisition_elapsed_ns,callback_elapsed_ns,accuracy,x,y,z,w,world_up_m_s2\n");
                for (int type : new int[]{Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LINEAR_ACCELERATION,
                        Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_PRESSURE}) {
                    Sensor sensor = manager.getDefaultSensor(type);
                    if (sensor != null) manager.registerListener(this, sensor,
                        type == Sensor.TYPE_PRESSURE ? SensorManager.SENSOR_DELAY_UI : 20000, handler);
                }
            } catch (IOException failure) {
                status.accept("Could not start motion log");
                close();
            }
        }

        @Override public void onSensorChanged(SensorEvent event) {
            if (writer == null) return;
            long callback = SystemClock.elapsedRealtimeNanos();
            long acquired = event.timestamp;
            int type = event.sensor.getType();
            String stream = switch (type) {
                case Sensor.TYPE_ACCELEROMETER -> "accelerometer_m_s2";
                case Sensor.TYPE_LINEAR_ACCELERATION -> "linear_accel_m_s2";
                case Sensor.TYPE_GYROSCOPE -> "gyroscope_rad_s";
                case Sensor.TYPE_GAME_ROTATION_VECTOR -> "game_rotation_vector";
                case Sensor.TYPE_PRESSURE -> "pressure_hpa";
                default -> throw new IllegalArgumentException("Unexpected capture sensor");
            };
            if (type == Sensor.TYPE_GAME_ROTATION_VECTOR && event.accuracy != 0 && acquired > attitudeNs) {
                SensorManager.getRotationMatrixFromVector(rotation, event.values);
                attitudeNs = acquired;
            }
            if ((type == Sensor.TYPE_GYROSCOPE || type == Sensor.TYPE_LINEAR_ACCELERATION) &&
                    event.accuracy != 0) {
                byte[] packet = java.nio.ByteBuffer.allocate(20).putLong(acquired)
                    .putFloat(event.values[0]).putFloat(event.values[1]).putFloat(event.values[2]).array();
                if (type == Sensor.TYPE_GYROSCOPE) latestGyro = packet;
                else latestLinear = packet;
            }
            try {
                writer.write(stream + "," + acquired + "," + callback + "," + event.accuracy);
                for (int axis = 0; axis < 4; axis++) {
                    writer.write(",");
                    if (axis < event.values.length && (axis < 3 || type == Sensor.TYPE_GAME_ROTATION_VECTOR))
                        writer.write(Float.toString(event.values[axis]));
                }
                writer.write(",");
                if (type == Sensor.TYPE_LINEAR_ACCELERATION && attitudeNs > 0 &&
                    acquired - attitudeNs >= 0 && acquired - attitudeNs <= 100_000_000L) {
                    writer.write(Float.toString(rotation[6] * event.values[0] +
                        rotation[7] * event.values[1] + rotation[8] * event.values[2]));
                }
                writer.newLine();
                if (callback - lastFlushNs >= 1_000_000_000L) {
                    writer.flush();
                    lastFlushNs = callback;
                }
            } catch (IOException failure) {
                status.accept("Motion log write failed");
                close();
            }
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {
            if (sensor.getType() == Sensor.TYPE_GAME_ROTATION_VECTOR && accuracy == 0) attitudeNs = 0;
        }

        void close() {
            manager.unregisterListener(this);
            if (writer != null) {
                try { writer.close(); }
                catch (IOException failure) { status.accept("Motion log close failed"); }
                writer = null;
            }
            thread.quitSafely();
        }
    }
}
