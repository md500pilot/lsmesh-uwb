export function decodeAoa(row) {
  const angle = row.aoa;
  if (angle?.source !== "androidx-uwb" || angle.frame !== "antenna-boresight" ||
      !Number.isSafeInteger(angle.measurementNs) || angle.measurementNs <= 0 ||
      angle.measurementNs !== row.measurementNs) return null;
  const degrees = (valid, value, limit) =>
    valid === true && Number.isFinite(value) && Math.abs(value) <= limit ? value : null;
  const azimuthDeg = degrees(angle.azimuthValid, angle.azimuthDeg, 180);
  const elevationDeg = degrees(angle.elevationValid, angle.elevationDeg, 90);
  if (azimuthDeg === null && elevationDeg === null) return null;
  return { source: angle.source, frame: angle.frame, measurementNs: angle.measurementNs,
    azimuthDeg, elevationDeg };
}

export function localDirection(angle, meters) {
  if (angle?.azimuthDeg == null) return null;
  const azimuth = angle.azimuthDeg * Math.PI / 180;
  const elevation = angle.elevationDeg === null ? null : angle.elevationDeg * Math.PI / 180;
  const distance = elevation === null ? 1 : meters * Math.cos(elevation);
  return {
    right: distance * Math.sin(azimuth),
    forward: distance * Math.cos(azimuth),
    up: elevation === null ? null : meters * Math.sin(elevation),
  };
}

export function angleReadout(row, angle) {
  const label = [
    angle.azimuthDeg === null ? "azimuth unknown" : `azimuth ${angle.azimuthDeg.toFixed(1)}°`,
    angle.elevationDeg === null ? "elevation unknown" : `elevation ${angle.elevationDeg.toFixed(1)}°`,
  ].join(" · ");
  const point = localDirection(angle, row.meters);
  if (point?.up != null) {
    return ` · ${label} · local right/forward/up (${[point.right, point.forward, point.up]
      .map(value => value.toFixed(2)).join(", ")}) m`;
  }
  return ` · ${label}`;
}

export function drawDirection(context, x, y, scale, rayLength, row, angle) {
  const point = localDirection(angle, row.meters);
  if (!point) return;
  const radius = point.up === null ? rayLength : scale;
  const endX = x + radius * point.right;
  const endY = y - radius * point.forward;
  context.save();
  context.setLineDash(point.up === null ? [4, 3] : []);
  context.beginPath();
  context.moveTo(x, y);
  context.lineTo(endX, endY);
  context.stroke();
  if (point.up !== null) {
    context.beginPath();
    context.arc(endX, endY, 4, 0, 2 * Math.PI);
    context.fillStyle = context.strokeStyle;
    context.fill();
  }
  context.restore();
}
