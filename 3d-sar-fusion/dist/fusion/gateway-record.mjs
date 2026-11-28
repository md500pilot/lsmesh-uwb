export function decodeGatewayRecord(line, receivedAt = Date.now()) {
  const match = /^FUSION_POSE_V1 (22|26|6) (\d{1,4}) ([a-f0-9]{58})$/.exec(line.trim());
  if (!match) return null;
  const ageAtGateway = Number(match[2]);
  const encoded = match[3];
  const bytes = Uint8Array.from(encoded.match(/../g), pair => parseInt(pair, 16));
  const view = new DataView(bytes.buffer);
  const frame = encoded.slice(2, 34);
  const age = view.getUint16(19) + ageAtGateway;
  const accuracy = view.getUint16(25);
  if (bytes[0] !== 0x72 || age > 5000) return null;
  const s22 = match[1] === "22";
  const kind = s22 ? "peer" : match[1] === "6" ? "fold" : "self";
  if (/^0+$/.test(frame)) {
    if (accuracy !== 0 || view.getInt16(21) !== 0 || view.getInt16(23) !== 0) return null;
    return { kind, record: { quality: "UNAVAILABLE", receiverUnixMs: receivedAt } };
  }
  if (accuracy < 1 || accuracy > 3000) return null;
  return {
    kind,
    record: {
      quality: s22 ? "PEER_GPS_REFERENCE" : "GPS_REFERENCED",
      frame, sequence: view.getUint16(17), inputAgeNs: age * 1e6,
      eastM: view.getInt16(21) / 100, northM: view.getInt16(23) / 100,
      accuracyBudgetM: accuracy / 100, receiverUnixMs: receivedAt,
      sourceUptimeSecondsModulo65536: view.getUint16(27),
    },
  };
}
