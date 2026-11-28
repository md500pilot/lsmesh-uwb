import { decodeAoa } from "./aoa.mjs";

const peers = new Set(["Galaxy S22 Ultra", "Galaxy S21 Ultra", "Galaxy Z Fold3", "Galaxy S26 Ultra"]);

export function decodeRanges(text, now, partialStart = false) {
  const lines = text.split(/\r?\n/);
  if (partialStart) lines.shift();
  lines.pop();
  const latest = new Map();
  let currentOrigin;
  for (const line of lines) {
    if (!line) continue;
    let frame;
    try { frame = JSON.parse(line); } catch { continue; }
    if (!["s26-usb", "handset-usb"].includes(frame?.source) || !Array.isArray(frame.ranges)) continue;
    const origin = frame.source === "s26-usb" ? "Galaxy S26 Ultra" : frame.origin;
    if (!peers.has(origin)) continue;
    for (const row of frame.ranges) {
      if (!row || !peers.has(row.peer) || row.peer === origin) continue;
      const ageMs = now - row.receivedMs;
      if (!Number.isFinite(ageMs) || ageMs < 0 || ageMs > 30000 ||
          !Number.isFinite(row.meters) || row.meters < 0 || row.meters >= 655 ||
          !(row.measurementNs > 0)) continue;
      if (currentOrigin !== origin) {
        latest.clear();
        currentOrigin = origin;
      }
      if (latest.has(row.peer) && row.receivedMs <= latest.get(row.peer).receivedMs) continue;
      const result = {peer: row.peer, origin, meters: row.meters, receivedMs: row.receivedMs, ageMs};
      const angle = ageMs <= 2000 ? decodeAoa(row) : null;
      if (angle) result.angle = angle;
      latest.set(row.peer, result);
    }
  }
  return [...latest.values()];
}
