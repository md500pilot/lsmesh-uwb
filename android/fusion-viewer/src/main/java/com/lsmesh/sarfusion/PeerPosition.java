package com.lsmesh.sarfusion;

import java.nio.ByteBuffer;
import java.util.UUID;

record PeerPosition(int node, UUID frame, int sequence, int sourceUptimeSeconds, int ageMs,
                    double east, double north, double uncertainty) {
    static PeerPosition decode(byte[] payload) {
        if (payload == null || payload.length != 30 || (payload[0] != 22 && payload[0] != 26) ||
                payload[1] != 0x72) return null;
        ByteBuffer data = ByteBuffer.wrap(payload);
        data.position(2);
        UUID frame = new UUID(data.getLong(), data.getLong());
        int sequence = Short.toUnsignedInt(data.getShort());
        int age = Short.toUnsignedInt(data.getShort());
        double east = data.getShort() / 100.0;
        double north = data.getShort() / 100.0;
        int uncertainty = Short.toUnsignedInt(data.getShort());
        int uptime = Short.toUnsignedInt(data.getShort());
        if (age > 5000 || (frame.equals(new UUID(0, 0))
            ? east != 0 || north != 0 || uncertainty != 0 : uncertainty < 1 || uncertainty > 3000)) return null;
        return new PeerPosition(payload[0], frame, sequence, uptime, age, east, north, uncertainty / 100.0);
    }

    boolean hasFix() {
        return frame.getMostSignificantBits() != 0 || frame.getLeastSignificantBits() != 0;
    }
}
