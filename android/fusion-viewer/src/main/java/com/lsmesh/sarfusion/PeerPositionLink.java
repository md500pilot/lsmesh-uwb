package com.lsmesh.sarfusion;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

final class PeerPositionLink implements AutoCloseable {
    private static final UUID SERVICE = UUID.fromString("4b410001-5253-4849-454c-440000000000");
    private static final UUID CONTROL_WRITE = UUID.fromString("4b4100e3-5253-4849-454c-440000000000");
    private static final UUID CONTROL_NOTIFY = UUID.fromString("4b4100e4-5253-4849-454c-440000000000");
    private static final UUID CCC = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int MAX_AGE_MS = 5000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Consumer<String> status;
    private final Consumer<List<PositionRow>> positions;
    private BluetoothGatt link;
    private BluetoothGattCharacteristic peer;
    private BluetoothGattCharacteristic write;
    private boolean requestStarted;
    private boolean receiving;
    record PositionRow(int node, PeerPosition fix, long ageMs, boolean fresh, boolean unavailable) {}
    private record ReceivedPosition(PeerPosition fix, long arrivedMs, boolean unavailable) {}
    private final LinkedHashMap<Integer, ReceivedPosition> fixes = new LinkedHashMap<>();
    private record ReceivedDashboard(PeerDashboardRecord record, long arrivedMs) {}
    private final LinkedHashMap<Integer, ReceivedDashboard> ranges = new LinkedHashMap<>();
    private PeerDashboardRecord lastSynthetic;
    private byte syntheticSource;
    private long syntheticReceivedMs;

    PeerPositionLink(Context context, BluetoothDevice device, Consumer<String> status,
                     Consumer<List<PositionRow>> positions) {
        this.status = status;
        this.positions = positions;
        status.accept("Connecting to bonded V2 06…");
        renderPositions();
        main.postDelayed(refresh, 500);
        link = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE);
        if (link == null) fail("V2 06 connection did not start");
        else main.postDelayed(timeout, 8000);
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt gatt, int result, int state) {
            main.post(() -> {
                if (link != gatt) return;
                if (result != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                    fail("V2 06 disconnected");
                } else if (state == BluetoothProfile.STATE_CONNECTED && !gatt.discoverServices()) {
                    fail("Could not discover the V2 06 service");
                } else if (state == BluetoothProfile.STATE_CONNECTED) {
                    status.accept("V2 06 connected · discovering Fusion service");
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt gatt, int result) {
            main.post(() -> {
                if (link != gatt) return;
                if (result != BluetoothGatt.GATT_SUCCESS || gatt.getService(SERVICE) == null) {
                    fail("V2 06 Fusion service unavailable");
                    return;
                }
                var service = gatt.getService(SERVICE);
                peer = service.getCharacteristic(CONTROL_NOTIFY);
                write = service.getCharacteristic(CONTROL_WRITE);
                if (peer == null || write == null || peer.getDescriptor(CCC) == null) {
                    fail("V2 06 Fusion transport unavailable");
                    return;
                }
                main.removeCallbacks(timeout);
                status.accept("V2 06 service found · preparing encrypted subscription");
                if (gatt.requestMtu(64)) main.postDelayed(timeout, 5000);
                else fail("V2 06 could not negotiate the BLE packet size");
            });
        }

        @Override public void onMtuChanged(BluetoothGatt gatt, int mtu, int result) {
            main.post(() -> {
                if (link != gatt || peer == null) return;
                main.removeCallbacks(timeout);
                if (result != BluetoothGatt.GATT_SUCCESS || mtu < 33 ||
                        !gatt.setCharacteristicNotification(peer, true) ||
                        gatt.writeDescriptor(peer.getDescriptor(CCC), BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) != 0) {
                    fail("V2 06 notification setup failed");
                } else main.postDelayed(timeout, 5000);
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int result) {
            main.post(() -> {
                if (link != gatt || !CCC.equals(descriptor.getUuid())) return;
                main.removeCallbacks(timeout);
                if (result == BluetoothGatt.GATT_SUCCESS) poll();
                else fail("V2 06 rejected notification subscription");
            });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int result) {
            main.post(() -> {
                if (link != gatt || characteristic != write) return;
                if (result != BluetoothGatt.GATT_SUCCESS) fail("V2 06 rejected the encrypted viewer request");
                else main.postDelayed(PeerPositionLink.this::poll, 3000);
            });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                byte[] value) {
            if (value.length != 30) return;
            main.post(() -> {
                if (link != gatt || characteristic != peer) return;
                main.removeCallbacks(timeout);
                main.postDelayed(timeout, 5000);
                receiving = true;
                PeerDashboardRecord dashboard = PeerDashboardRecord.decode(value);
                if (dashboard != null) {
                    if (value[1] == 0x78) {
                        int pair = Byte.toUnsignedInt(value[0]) * 256 + Byte.toUnsignedInt(value[3]);
                        var previous = ranges.get(pair);
                        if (previous == null || dashboard.sourceTimeNs() != previous.record().sourceTimeNs()) {
                            ranges.put(pair, new ReceivedDashboard(dashboard, SystemClock.elapsedRealtime()));
                            android.util.Log.i("LSMESHDashboard", "range source=" + Byte.toUnsignedInt(value[0])
                                + " peer=" + Byte.toUnsignedInt(value[3]) + " originNs=" + dashboard.sourceTimeNs()
                                + " reportedAgeMs=" + dashboard.ageMs());
                        }
                    } else if (lastSynthetic == null || dashboard.sourceTimeNs() != lastSynthetic.sourceTimeNs()
                            || value[0] != syntheticSource) {
                        lastSynthetic = dashboard;
                        syntheticSource = value[0];
                        syntheticReceivedMs = SystemClock.elapsedRealtime();
                        android.util.Log.i("LSMESHDashboard", "synthetic source=" + Byte.toUnsignedInt(value[0])
                            + " originNs=" + dashboard.sourceTimeNs() + " reportedAgeMs=" + dashboard.ageMs());
                    }
                    render();
                    return;
                }
                PeerPosition position = PeerPosition.decode(value);
                if (position != null) {
                    var previous = fixes.get(position.node());
                    if (!position.hasFix()) {
                        fixes.put(position.node(), new ReceivedPosition(previous == null ? null : previous.fix(),
                            previous == null ? 0 : previous.arrivedMs(), true));
                    } else if (previous == null || !sameSample(position, previous.fix())) {
                        fixes.put(position.node(), new ReceivedPosition(position, SystemClock.elapsedRealtime(), false));
                    }
                }
                render();
            });
        }
    };

    private final Runnable timeout = () -> fail("V2 06 did not answer the viewer subscription");
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (receiving) render();
            else renderPositions();
            main.postDelayed(this, 500);
        }
    };

    private static boolean sameSample(PeerPosition next, PeerPosition previous) {
        return previous != null && next.frame().equals(previous.frame()) &&
            next.sequence() == previous.sequence() &&
            next.sourceUptimeSeconds() == previous.sourceUptimeSeconds();
    }

    private void renderPositions() {
        long now = SystemClock.elapsedRealtime();
        positions.accept(List.of(row(22, now), row(26, now)));
    }

    private PositionRow row(int node, long now) {
        var entry = fixes.get(node);
        if (entry == null || entry.fix() == null)
            return new PositionRow(node, null, 0, false, entry != null);
        long age = entry.fix().ageMs() + now - entry.arrivedMs();
        return new PositionRow(node, entry.fix(), age,
            receiving && !entry.unavailable() && age <= MAX_AGE_MS, entry.unavailable());
    }

    private void poll() {
        if (link == null || write == null) return;
        if (link.getDevice().getBondState() != BluetoothDevice.BOND_BONDED ||
                link.writeCharacteristic(write, new byte[]{0x7a}, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) != 0)
            fail("Bonded V2 06 could not start the encrypted viewer request");
        else if (!requestStarted) {
            requestStarted = true;
            main.removeCallbacks(timeout);
            main.postDelayed(timeout, 5000);
        }
    }

    private void render() {
        renderPositions();
        var details = new StringBuilder();
        for (var range : ranges.values()) details.append(displayDashboard(range.record(), range.arrivedMs()));
        details.append(displayDashboard(lastSynthetic, syntheticReceivedMs));
        status.accept("V2 06 BLE connected" + details);
    }

    private String displayDashboard(PeerDashboardRecord record, long receivedMs) {
        if (record == null) return "";
        long age = record.ageMs() + SystemClock.elapsedRealtime() - receivedMs;
        return String.format(Locale.US, "\n%s · %.1f s old%s",
            record.summary(), age / 1000.0, age > MAX_AGE_MS ? " · stale" : "");
    }

    private void fail(String message) {
        close();
        renderPositions();
        main.postDelayed(refresh, 500);
        status.accept(message);
    }

    @Override public void close() {
        receiving = false;
        main.removeCallbacksAndMessages(null);
        if (link != null) {
            BluetoothGatt old = link;
            link = null;
            old.disconnect();
            old.close();
        }
    }
}
