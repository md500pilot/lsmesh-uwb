package com.lsmesh.sarfusion;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.ParcelUuid;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntFunction;

@SuppressLint("MissingPermission")
final class PressureBluetooth {
    private static final UUID SERVICE = UUID.fromString("ca314e20-36f2-472e-82a4-4a610e210f30");
    private static final UUID[] READINGS = {
        UUID.fromString("ca314e21-36f2-472e-82a4-4a610e210f30"), // pressure
        UUID.fromString("ca314e22-36f2-472e-82a4-4a610e210f30"), // linear acceleration
        UUID.fromString("ca314e23-36f2-472e-82a4-4a610e210f30"), // angular velocity
        UUID.fromString("ca314e24-36f2-472e-82a4-4a610e210f30"), // magnetic heading
        UUID.fromString("ca314e25-36f2-472e-82a4-4a610e210f30")  // direct UWB range
    };
    private final Context context;
    private final IntFunction<byte[]> sample;
    private final Consumer<String> status;
    private volatile BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;

    PressureBluetooth(Context context, IntFunction<byte[]> sample, Consumer<String> status) {
        this.context = context;
        this.sample = sample;
        this.status = status;
    }

    private final AdvertiseCallback advertisement = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settings) {
            if (server != null) status.accept("Pressure BLE on");
        }

        @Override public void onStartFailure(int errorCode) {
            stop();
            status.accept("Pressure advertising failed (" + errorCode + ")");
        }
    };

    void start() {
        if (server != null) return;
        var manager = context.getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        advertiser = adapter == null || !adapter.isEnabled() ? null : adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            status.accept("Bluetooth advertising unavailable");
            return;
        }
        server = manager.openGattServer(context, new BluetoothGattServerCallback() {
            @Override public void onServiceAdded(int result, BluetoothGattService service) {
                context.getMainExecutor().execute(() -> {
                    if (server == null) return;
                    if (result != BluetoothGatt.GATT_SUCCESS) {
                        stop();
                        status.accept("Pressure GATT setup failed");
                        return;
                    }
                    advertiser.startAdvertising(new AdvertiseSettings.Builder()
                        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).setConnectable(true).build(),
                        new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(SERVICE)).build(), advertisement);
                });
            }

            @Override public void onCharacteristicReadRequest(BluetoothDevice device, int requestId,
                    int offset, BluetoothGattCharacteristic characteristic) {
                var current = server;
                if (current == null) return;
                int kind = java.util.Arrays.asList(READINGS).indexOf(characteristic.getUuid());
                if (device.getBondState() != BluetoothDevice.BOND_BONDED || kind < 0) {
                    current.sendResponse(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, offset, null);
                    return;
                }
                byte[] bytes = sample.apply(kind);
                if (kind > 0 && bytes != null) {
                    long age = android.os.SystemClock.elapsedRealtimeNanos() - java.nio.ByteBuffer.wrap(bytes).getLong();
                    if (age < 0 || age > 2_000_000_000L) bytes = null;
                }
                if (bytes == null && kind > 0) bytes = new byte[20];
                if (bytes == null) current.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null);
                else if (offset != 0) current.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                else current.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, bytes);
            }
        });
        var service = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        for (UUID reading : READINGS) {
            service.addCharacteristic(new BluetoothGattCharacteristic(reading,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED));
        }
        if (server == null || !server.addService(service)) {
            stop();
            status.accept("Pressure GATT unavailable");
        }
    }

    boolean active() { return server != null; }

    void stop() {
        if (advertiser != null) advertiser.stopAdvertising(advertisement);
        advertiser = null;
        BluetoothGattServer current = server;
        server = null;
        if (current != null) current.close();
    }
}
