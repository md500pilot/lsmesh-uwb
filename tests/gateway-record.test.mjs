import assert from "node:assert/strict";
import { decodeGatewayRecord } from "../3d-sar-fusion/dist/fusion/gateway-record.mjs";

const buffer = Buffer.alloc(29);
buffer[0] = 0x72;
buffer[1] = 1;
buffer.writeUInt16BE(26, 17);
buffer.writeUInt16BE(500, 19);
buffer.writeInt16BE(-123, 21);
buffer.writeInt16BE(456, 23);
buffer.writeUInt16BE(75, 25);
buffer.writeUInt16BE(900, 27);
const line = (node, age) => `FUSION_POSE_V1 ${node} ${age} ${buffer.toString("hex")}`;
const peer = decodeGatewayRecord(line(22, 350), 123456);
assert.equal(peer.kind, "peer");
assert.equal(peer.record.eastM, -1.23);
assert.equal(peer.record.northM, 4.56);
assert.equal(peer.record.accuracyBudgetM, 0.75);
assert.equal(peer.record.inputAgeNs, 850000000);
assert.equal(peer.record.receiverUnixMs, 123456);
assert.equal(decodeGatewayRecord(line(26, 350)).kind, "self");
assert.equal(decodeGatewayRecord(line(6, 350)).kind, "fold");
assert.equal(decodeGatewayRecord(line(22, 4501)), null);
assert.equal(decodeGatewayRecord(line(8, 0)), null);
assert.equal(decodeGatewayRecord("standalone board telemetry"), null);
buffer.fill(0, 1, 17);
assert.equal(decodeGatewayRecord(line(22, 100)), null);
buffer.fill(0, 21, 27);
assert.deepEqual(decodeGatewayRecord(line(22, 100), 222), {
  kind: "peer", record: { quality: "UNAVAILABLE", receiverUnixMs: 222 },
});
assert.deepEqual(decodeGatewayRecord(line(6, 100), 222), {
  kind: "fold", record: { quality: "UNAVAILABLE", receiverUnixMs: 222 },
});
