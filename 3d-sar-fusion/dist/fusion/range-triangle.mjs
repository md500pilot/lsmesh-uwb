export function rotationTriangle(s26, s22, nowMs) {
  if (s26.mode !== "rotation" || s22.mode !== "rotation" || !Number.isInteger(s26.generation) ||
      s26.generation !== s22.generation) return { reason: "Waiting for a shared rotation" };
  const readings = [
    s26.readings.find(row => row.peer === "Galaxy S22 Ultra"),
    s26.readings.find(row => row.peer === "Galaxy Z Fold3"),
    s22.readings.find(row => row.peer === "Galaxy Z Fold3"),
  ];
  const edges = readings.map((reading, i) => {
    if (!reading || !Number.isFinite(reading.earliestMs) || !Number.isFinite(reading.latestMs) ||
        reading.latestMs > nowMs + 100 || nowMs - reading.earliestMs > 2000) return null;
    return { name: ["S26 ↔ S22", "S26 ↔ Fold3", "S22 ↔ Fold3"][i],
      meters: reading.meters, ageMs: Math.max(0, Math.floor(nowMs - reading.earliestMs)) };
  });
  if (edges.some(edge => edge === null)) return { edges, reason: "Waiting for three fresh ranges" };
  const skewMs = Math.max(...readings.map(row => row.latestMs)) - Math.min(...readings.map(row => row.earliestMs));
  if (skewMs > 1250) return { edges, reason: "Ranges were measured too far apart" };
  const [a, b, c] = edges.map(edge => edge.meters);
  if (Math.min(a, b, c) <= 0 || !(Math.abs(b - c) < a && a < b + c)) {
    return { edges, reason: "Measured ranges do not form a triangle" };
  }
  const x = (a ** 2 + b ** 2 - c ** 2) / (2 * a);
  const ySquared = b ** 2 - x ** 2;
  if (ySquared <= 0) return { edges, reason: "Ranges form a degenerate triangle" };
  return { edges, points: [[0, 0], [a, 0], [x, Math.sqrt(ySquared)]] };
}
