package com.lsmesh.sarfusion;

import java.nio.ByteBuffer;
import java.util.Locale;

record PeerDashboardRecord(String summary, long ageMs, long sourceTimeNs) {
    static PeerDashboardRecord decode(byte[] value) {
        if (value == null || value.length != 30 || (value[0] != 22 && value[0] != 26) || value[2] != 1) return null;
        ByteBuffer bytes = ByteBuffer.wrap(value);
        long sourceTimeNs = bytes.getLong(4);
        int ageMs = Short.toUnsignedInt(bytes.getShort(20));
        if (sourceTimeNs <= 0 || ageMs > 5000) return null;
        if (value[1] == 0x78) {
            int peer = value[3];
            int mm = bytes.getInt(12);
            if ((peer != 6 && peer != 22 && peer != 26) || peer == value[0] || mm < 0 || mm >= 655000 || value[22] != 0) return null;
            for (int i = 23; i < value.length; ++i) if (value[i] != 0) return null;
            return new PeerDashboardRecord(String.format(Locale.US,
                "Measured UWB range · node %d ↔ %d · %.3f m · source timestamp %d ns · quality unavailable",
                value[0], peer, mm / 1000.0, sourceTimeNs), ageMs, sourceTimeNs);
        }
        if (value[1] == 0x79 && value[3] == 1) {
            int lat = bytes.getInt(12), lon = bytes.getInt(16);
            int uncertainty = Short.toUnsignedInt(bytes.getShort(26));
            if (lat < -900000000 || lat > 900000000 || lon < -1800000000 || lon > 1800000000 || uncertainty == 0) return null;
            return new PeerDashboardRecord(String.format(Locale.US,
                "SYNTHETIC GPS TEST · node %d · %.7f°, %.7f° · %.2f m altitude · ±%.2f m · demonstration only",
                value[0], lat / 1e7, lon / 1e7, bytes.getInt(22) / 1000.0, uncertainty / 100.0), ageMs, sourceTimeNs);
        }
        return null;
    }
}
