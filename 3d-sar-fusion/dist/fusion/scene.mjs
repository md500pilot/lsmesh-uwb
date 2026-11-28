const $ = id => document.getElementById("scene-" + id);
const palette = ["#56e4ec", "#f8b860", "#c4a4ff"];
const labels = ["S26 Ultra · self", "S22 Ultra · peer", "Peer 2"];
const duration = 36;
const floorHeight = 3.2;
const fixtures = [
  [[-7,-3,0],[-3,-3,0],[1,-3,0],[4,-1,1.6],[5,1,3.2],[6,4,3.2],[5,5,3.2]],
  [[-5,4,0],[-3,4,0],[-1,4,0],[1,4,0],[3,4,0],[4,3,0],[4,2,0]],
  [[6,-4,6.4],[4,-3,6.4],[2,-2,6.4],[0,0,6.4],[-2,0,6.4],[-3,1,6.4],[-4,3,6.4]],
];
const canvas = $("view");
const ctx = canvas.getContext("2d");
const latest = new Map();
const availability = new Map();
const tracks = new Map();
const ripples = new Map();
const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");
const rippleDurationMs = 1150;
const timestamp = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit", second: "2-digit", timeZoneName: "short" });
let playing = false;
let previousFrame;
let replaySeconds = 0;
let rippleFrame = null;

function receive({ kind, record }) {
  if (!["self", "peer", "fold"].includes(kind) || !record || typeof record !== "object") return;
  const { frame, eastM, northM, accuracyBudgetM, receiverUnixMs, quality, inputAgeNs,
    sequence, sourceUptimeSecondsModulo65536 } = record;
  const expected = kind === "peer" ? "PEER_GPS_REFERENCE" : "GPS_REFERENCED";
  const valid = quality === expected && typeof frame === "string" && frame.length > 0 &&
    [eastM, northM, accuracyBudgetM, receiverUnixMs, inputAgeNs].every(Number.isFinite) &&
    accuracyBudgetM >= 0 && inputAgeNs >= 0 && Number.isInteger(sequence);
  if (quality === "UNAVAILABLE" && Number.isFinite(receiverUnixMs)) {
    if (receiverUnixMs >= (availability.get(kind) ?? -Infinity)) availability.set(kind, receiverUnixMs);
    render();
    return;
  }
  if (!valid) return;
  const marker = { kind, frame, valid, quality, stamp: receiverUnixMs, uncertainty: accuracyBudgetM,
    sourceAgeMs: inputAgeNs / 1e6, point: [eastM, northM, null], sequence,
    sourceUptimeSecondsModulo65536 };
  const previous = latest.get(kind);
  if (previous && (receiverUnixMs < previous.stamp || previous.frame === frame &&
    previous.sequence === sequence && previous.sourceUptimeSecondsModulo65536 === sourceUptimeSecondsModulo65536)) return;
  latest.set(kind, marker);
  if (valid && isFresh(marker)) {
    const key = kind + ":" + frame;
    const track = tracks.get(key) ?? [];
    if (track.at(-1)?.sequence !== sequence || track.length === 0) {
      track.push({ point: marker.point, sequence });
      tracks.delete(key);
      tracks.set(key, track.slice(-60));
      if (tracks.size > 16) tracks.delete(tracks.keys().next().value);
    }
    const displayedFrame = $("frame").value;
    if (!reducedMotion.matches && $("source").value === "live" && (!displayedFrame || displayedFrame === frame)) {
      ripples.set(kind, performance.now());
    }
  }
  render();
}

function isFresh(marker) {
  const age = Date.now() - marker.stamp;
  return age >= -2000 && age + marker.sourceAgeMs <= 20_000;
}

function pointAt(track, seconds) {
  const segment = Math.min(track.length - 2, Math.floor(seconds / 6));
  const fraction = (seconds - segment * 6) / 6;
  return track[segment].map((value, i) => value + (track[segment + 1][i] - value) * fraction);
}

function replayMarkers(seconds) {
  return fixtures.map((track, i) => {
    const point = pointAt(track, seconds);
    return {
      label: i === 2 ? labels[i] + " · synthetic" : labels[i],
      color: palette[i], point, uncertainty: [0.65, 0.9, 1.2][i],
      trail: [...track.slice(0, 1 + Math.floor(seconds / 6)), point],
      time: seconds.toFixed(1) + " s elapsed",
      height: (Math.abs(point[2] % floorHeight) < 1e-6 ? "Floor " + (1 + Math.round(point[2] / floorHeight)) : "Between floors") +
        " / " + point[2].toFixed(1) + " m",
      status: "Synthetic", visible: true,
    };
  });
}

function liveMarkers() {
  const frames = [...new Set([...latest.values()].filter(record => record.valid).map(record => record.frame))];
  if (!frames.length) frames.push("");
  const selector = $("frame");
  const selected = selector.value;
  if (JSON.stringify(frames) !== JSON.stringify([...selector.options].map(option => option.value))) {
    selector.replaceChildren(...frames.map(frame => new Option(frame || "Waiting for position", frame)));
    if (frames.includes(selected)) selector.value = selected;
  }
  return ["self", "peer", "fold"].map((kind, i) => {
    const marker = latest.get(kind);
    const valid = marker?.valid;
    const unavailableAt = availability.get(kind);
    const fresh = valid && isFresh(marker) && !(unavailableAt >= marker.stamp);
    const visible = valid && selector.value === marker.frame;
    const received = Math.max(marker?.stamp ?? -Infinity, unavailableAt ?? -Infinity);
    return {
      label: kind === "fold" ? "Fold3 · V2 06" : labels[i], color: palette[i], visible, height: "Unavailable",
      time: Number.isFinite(received) ? timestamp.format(received) : "—",
      age: valid ? Math.floor(Math.max(0, Date.now() - marker.stamp + marker.sourceAgeMs) / 1000) + " s" : "—",
      uncertainty: valid ? marker.uncertainty : null, point: marker?.point,
      trail: tracks.get(kind + ":" + marker?.frame)?.map(sample => sample.point) ?? [],
      stale: valid && !fresh, rippleStart: fresh ? ripples.get(kind) : undefined,
      status: !valid ? Date.now() - unavailableAt < 20_000
        ? "Position unavailable · record received" : "Unavailable"
        : !fresh ? "Stale · last known" : !visible ? "Different coordinate frame" : "GPS-referenced",
    };
  });
}

function draw(markers, replay, now = performance.now()) {
  if (!ctx) return;
  const width = canvas.clientWidth;
  const height = canvas.clientHeight;
  if (!width || !height) return;
  const density = Math.min(2, window.devicePixelRatio || 1);
  const pixelWidth = Math.round(width * density);
  const pixelHeight = Math.round(height * density);
  if (canvas.width !== pixelWidth || canvas.height !== pixelHeight) {
    canvas.width = pixelWidth;
    canvas.height = pixelHeight;
  }
  ctx.setTransform(density, 0, 0, density, 0, 0);
  ctx.clearRect(0, 0, width, height);
  const visible = markers.filter(marker => marker.visible);
  const extent = replay ? 12 : Math.max(6, ...visible.flatMap(marker => [...marker.trail, marker.point]
    .map(point => Math.max(Math.abs(point[0]), Math.abs(point[1])) + marker.uncertainty)));
  const theta = Number($("rotation").value) * Math.PI / 180;
  const scale = Math.min(width * .36, height * .48) / extent;
  const project = ([x, y, z = 0]) => [
    width / 2 + scale * (x * Math.cos(theta) - y * Math.sin(theta)),
    height * (replay ? .68 : .52) + scale * (.52 * (x * Math.sin(theta) + y * Math.cos(theta)) - (z ?? 0)),
  ];
  function line(points, stroke, fill) {
    ctx.beginPath();
    points.forEach((point, i) => {
      const [x, y] = project(point);
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    });
    if (fill) {
      ctx.closePath();
      ctx.fillStyle = fill;
      ctx.fill();
    }
    ctx.strokeStyle = stroke;
    ctx.stroke();
  }
  ctx.lineWidth = 1;
  for (let i = -5; i <= 5; i++) {
    const v = i * extent / 5;
    const ink = i === 0 ? "#375e71" : "#1c3543";
    line([[-extent, v, 0], [extent, v, 0]], ink);
    line([[v, -extent, 0], [v, extent, 0]], ink);
  }
  if (replay) {
    const footprint = [[-8, -6], [8, -6], [8, 6], [-8, 6]];
    const floor = z => footprint.map(([x, y]) => [x, y, z]);
    const bottom = floor(0);
    const roof = floor(9.6);
    for (let i = 0; i < 4; i++) {
      const next = (i + 1) % 4;
      line([bottom[i], bottom[next], roof[next], roof[i]], "#578ca166", "#307b9914");
    }
    for (const z of [0, 3.2, 6.4, 9.6]) line(floor(z), "#77b6cd8c", "#61b6cf1d");
    const [doorX, doorY] = project([0, 0, 0]);
    ctx.fillStyle = "#bdced8";
    ctx.fillRect(doorX - 2, doorY - 2, 4, 4);
    ctx.font = "11px system-ui";
    ctx.fillText("Doorway · local origin", doorX + 6, doorY + 14);
  }
  ctx.font = "600 12px system-ui";
  for (const marker of visible) {
    const [x, y, z] = marker.point;
    const ring = Array.from({ length: 33 }, (_, i) => {
      const angle = i * Math.PI / 16;
      return [x + marker.uncertainty * Math.cos(angle), y + marker.uncertainty * Math.sin(angle), z];
    });
    ctx.lineWidth = 1;
    ctx.save();
    if (marker.stale) ctx.globalAlpha = .48;
    line(ring, marker.color + "aa", marker.color + "20");
    ctx.lineWidth = 2;
    line(marker.trail, marker.color + "b5");
    const [px, py] = project(marker.point);
    const progress = (now - marker.rippleStart) / rippleDurationMs;
    if (!reducedMotion.matches && progress >= 0 && progress < 1) {
      ctx.save();
      ctx.globalAlpha = .8 * (1 - progress);
      ctx.lineWidth = 2;
      ctx.strokeStyle = marker.color;
      ctx.beginPath();
      ctx.ellipse(px, py, 8 + 36 * progress, 4.2 + 18.9 * progress, 0, 0, 2 * Math.PI);
      ctx.stroke();
      ctx.restore();
    }
    ctx.beginPath();
    ctx.arc(px, py, 5, 0, 2 * Math.PI);
    ctx.fillStyle = marker.color;
    ctx.fill();
    ctx.fillText(marker.label.split(" · ")[0], px + 8, py - 9);
    ctx.restore();
  }
}

function animateRipples(now) {
  rippleFrame = null;
  for (const [kind, started] of ripples) {
    if (now - started >= rippleDurationMs) ripples.delete(kind);
  }
  if ($("source").value !== "live") return;
  draw(liveMarkers(), false, now);
  if (ripples.size && !reducedMotion.matches) rippleFrame = requestAnimationFrame(animateRipples);
}

function render() {
  const handset = $("source").value === "handset";
  document.getElementById("scene-gateway-content").hidden = handset;
  if (handset) {
    $("status").textContent = "Live UWB · reporting handset’s antenna frame";
    return;
  }
  const replay = $("source").value === "replay";
  const seconds = Number($("time").value);
  const markers = replay ? replayMarkers(seconds) : liveMarkers();
  $("frame-label").hidden = replay;
  $("playback").hidden = !replay;
  $("clock").textContent = seconds.toFixed(1) + " s";
  $("status").textContent = replay ? "Synthetic replay · example structure and tracks" :
    markers.some(marker => marker.visible && !marker.stale) ? "Local V2 gateway · horizontal projection, height unavailable" :
      markers.some(marker => marker.visible) ? "Last known positions · waiting for a fresh fix" : "No fresh position in this frame";
  $("markers").replaceChildren(...markers.map(marker => {
    const row = document.createElement("tr");
    for (const value of [marker.label, marker.height, marker.uncertainty == null ? "—" :
      marker.uncertainty.toFixed(2) + " m", marker.time, marker.age ?? "—", marker.status]) {
      const cell = document.createElement("td");
      cell.textContent = value;
      row.append(cell);
    }
    row.firstChild.style.color = marker.color;
    return row;
  }));
  draw(markers, replay);
  if (!replay && ripples.size && !reducedMotion.matches && rippleFrame === null) {
    rippleFrame = requestAnimationFrame(animateRipples);
  }
}

function stopReplay() {
  playing = false;
  previousFrame = undefined;
  $("play").textContent = "Play replay";
}

function playback(now) {
  if (!playing) return;
  replaySeconds = Math.min(duration, replaySeconds + (previousFrame == null ? 0 : (now - previousFrame) / 1000));
  $("time").value = replaySeconds.toFixed(1);
  previousFrame = now;
  render();
  if (replaySeconds >= duration) stopReplay();
  else requestAnimationFrame(playback);
}

$("source").addEventListener("change", () => { stopReplay(); render(); });
$("rotation").addEventListener("input", render);
$("frame").addEventListener("change", render);
$("time").addEventListener("input", () => { replaySeconds = Number($("time").value); render(); });
$("play").addEventListener("click", () => {
  if (playing) return stopReplay();
  if (Number($("time").value) >= duration) $("time").value = "0";
  replaySeconds = Number($("time").value);
  playing = true;
  $("play").textContent = "Pause replay";
  requestAnimationFrame(playback);
});
window.addEventListener("fusion-gateway-record", event => receive(event.detail));
reducedMotion.addEventListener("change", () => {
  if (reducedMotion.matches) {
    ripples.clear();
    if (rippleFrame !== null) cancelAnimationFrame(rippleFrame);
    rippleFrame = null;
  }
  render();
});
new ResizeObserver(render).observe(canvas);
window.setInterval(() => {
  if ($("source").value === "live") render();
}, 1000);
render();
