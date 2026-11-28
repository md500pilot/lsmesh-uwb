import { localDirection } from "../fusion-live/aoa.mjs";

export function measuredGeometry(peers) {
  return peers.flatMap(peer => {
    if (peer.stale || !Number.isFinite(peer.meters) || peer.meters < 0) return [];
    const point = localDirection(peer.angle, peer.meters);
    return point ? [{ peer: peer.peer, point }] : [];
  });
}

export function projectLocal(point, orbitDeg, tiltDeg) {
  const orbit = orbitDeg * Math.PI / 180;
  const tilt = tiltDeg * Math.PI / 180;
  const horizontal = point.right * Math.cos(orbit) - point.forward * Math.sin(orbit);
  const depth = point.right * Math.sin(orbit) + point.forward * Math.cos(orbit);
  return [horizontal, depth * Math.sin(tilt) + point.up * Math.cos(tilt),
    depth * Math.cos(tilt) - point.up * Math.sin(tilt)];
}

export function drawUwbSpace(context, width, height, peers, anchor, color, orbit, tilt) {
  const geometry = measuredGeometry(peers);
  const extent = Math.max(0.5, ...geometry.map(({ point }) => point.up == null ? 0 :
    Math.hypot(point.right, point.forward, point.up)));
  const step = 10 ** Math.floor(Math.log10(extent));
  const edge = Math.ceil(extent / step) * step;
  const scale = Math.min(width * 0.32, height * 0.34) / edge;
  const floor = (right, forward) => ({ right, forward, up: 0 });
  const zero = floor(0, 0);
  const plot = point => {
    const [x, y, depth] = projectLocal(point, orbit, tilt);
    return [width / 2 + x * scale, height * 0.56 - y * scale, depth];
  };
  const line = (a, b, stroke, dash = []) => {
    const [x1, y1] = plot(a);
    const [x2, y2] = plot(b);
    context.strokeStyle = stroke;
    context.setLineDash(dash);
    context.beginPath();
    context.moveTo(x1, y1);
    context.lineTo(x2, y2);
    context.stroke();
    context.setLineDash([]);
  };
  const label = (point, text, fill) => {
    const [x, y] = plot(point);
    context.fillStyle = fill;
    const maxX = Math.max(8, width - context.measureText(text).width - 8);
    context.fillText(text, Math.max(8, Math.min(maxX, x + 8)), Math.max(14, y - 8));
  };
  const dot = (point, fill, size) => {
    const [x, y] = plot(point);
    context.fillStyle = fill;
    context.beginPath();
    context.arc(x, y, size, 0, Math.PI * 2);
    context.fill();
  };
  context.font = "12px system-ui";
  context.lineWidth = 1;
  for (let i = -4; i <= 4; i++) {
    const at = edge * i / 4;
    line(floor(-edge, at), floor(edge, at), "#233a49");
    line(floor(at, -edge), floor(at, edge), "#233a49");
  }
  for (const [tip, name, stroke] of [
    [floor(edge, 0), "Right", "#f5a58f"],
    [floor(0, edge), "Forward", "#85d8ad"],
    [{ ...zero, up: edge }, "Up", "#9fb6fd"],
  ]) {
    line(zero, tip, stroke);
    label(tip, name, stroke);
  }
  const points = [];
  for (const { peer, point } of geometry) {
    if (point.up != null) {
      points.push({ peer, point, depth: plot(point)[2] });
      continue;
    }
    const tip = floor(point.right * edge, point.forward * edge);
    line(zero, tip, color(peer), [5, 4]);
    label(tip, `${peer} · bearing only`, color(peer));
  }
  for (const { peer, point } of points.sort((a, b) => b.depth - a.depth)) {
    const shadow = floor(point.right, point.forward);
    const fill = color(peer);
    line(shadow, point, fill, [3, 4]);
    dot(shadow, "#577283", 2.5);
    context.lineWidth = 2;
    dot(point, fill, 5);
    label(point, peer, fill);
    context.lineWidth = 1;
  }
  dot(zero, "#f1f7fa", 4);
  label(zero, anchor, "#f1f7fa");
  context.fillStyle = "#b1c9d3";
  context.fillText(`Grid: ${Number((edge / 4).toPrecision(2))} m per division`, 12, height - 12);
  return points.length;
}
