import { angleReadout, decodeAoa, drawDirection } from "../fusion-live/aoa.mjs";
import { drawUwbSpace } from "./uwb-space.mjs";

const viewerMode = new URLSearchParams(location.search).get("viewer");
const nativeViewer = location.hostname === "appassets.androidplatform.net" && viewerMode === "standalone";
if (location.hostname === "127.0.0.1" || nativeViewer) {
  const section = document.getElementById("demo-ranges");
  const readings = document.getElementById("demo-range-readings");
  const source = document.getElementById("demo-range-source");
  const title = document.getElementById("demo-ranges-title");
  const plot = document.getElementById("demo-range-plot");
  const context = plot.getContext("2d");
  const rotationEdges = document.getElementById("rotation-edge-readings");
  const geometry = document.getElementById("rotation-geometry");
  const positionSource = document.getElementById("scene-source");
  const plotMode = document.getElementById("uwb-plot-mode");
  const orbitControls = document.getElementById("uwb-orbit-controls");
  const orbit = document.getElementById("uwb-orbit");
  const tilt = document.getElementById("uwb-tilt");
  const names = ["Galaxy S22 Ultra", "Galaxy Z Fold3", "Galaxy S21 Ultra"];
  const colors = ["#56e4ec", "#f8b860", "#a9a8ff", "#a2e9a8"];
  const allNames = [...names, "Galaxy S26 Ultra"];
  const shortNames = ["S22", "Fold3", "S21", "S26"];
  const androidViewer = viewerMode === "android";
  if (androidViewer || nativeViewer) {
    document.querySelector("#android-live-uwb").hidden = false;
    section.classList.add("android-proximity");
  }
  let origin = null;
  let manualPlotMode = false;
  let plotGeneration = null;
  let latest = { peers: [], triangle: {}, anchor: "Handset" };
  if (androidViewer) title.textContent = "Handset proximity";
  positionSource.querySelector('option[value="handset"]').hidden = false;
  function showHandset() {
    positionSource.value = "handset";
    positionSource.dispatchEvent(new Event("change"));
  }
  function renderLatest() {
    if (!section.hidden) renderPlot(latest.peers, latest.triangle, latest.anchor);
  }
  function syncSource() {
    section.hidden = positionSource.value !== "handset";
    renderLatest();
  }
  positionSource.addEventListener("change", syncSource);
  const selectForHash = () => {
    if (location.hash === "#demo-ranges") {
      showHandset();
      requestAnimationFrame(() => section.scrollIntoView());
    }
  };
  window.addEventListener("hashchange", selectForHash);
  document.getElementById("android-live-uwb").addEventListener("click", showHandset);
  plotMode.addEventListener("input", () => {
    manualPlotMode = true;
    renderLatest();
  });
  for (const control of [orbit, tilt]) control.addEventListener("input", renderLatest);
  new ResizeObserver(renderLatest).observe(plot);
  if (androidViewer || nativeViewer || location.hash === "#demo-ranges") showHandset();
  selectForHash();

  function renderPlot(peers, triangle, anchor) {
    if (!context || !plot.clientWidth || !plot.clientHeight) return;
    const width = plot.clientWidth;
    const height = plot.clientHeight;
    const density = Math.min(devicePixelRatio, 2);
    plot.width = Math.round(width * density);
    plot.height = Math.round(height * density);
    context.scale(density, density);
    const spatial = plotMode.value === "spatial";
    orbitControls.hidden = !spatial;
    if (spatial) {
      const count = drawUwbSpace(context, width, height, peers, anchor,
        peer => colors[nativeViewer ? peers.findIndex(row => row.peer === peer) % colors.length
          : allNames.indexOf(peer)] ?? "#b1c9d3", Number(orbit.value), Number(tilt.value));
      plot.setAttribute("aria-label", `3D relative UWB plot in the ${anchor} antenna frame, ${count} measured points`);
      plot.dataset.measuredPoints = String(count);
      geometry.textContent = count > 0
        ? `${count} measured ${count === 1 ? "point" : "points"} in the ${anchor} antenna frame. Dashed vertical lines show height relative to the handset.`
        : "Waiting for a valid range, azimuth, and elevation to plot a 3D point.";
      if (peers.some(peer => peer.angle?.azimuthDeg == null)) {
        geometry.textContent += " Switch to Top-down for range-only rings.";
      }
      return;
    }
    delete plot.dataset.measuredPoints;
    geometry.textContent = triangle.points
      ? "Relative triangle only. S26 is the origin. The bearing and mirror side are illustrative."
      : (triangle.reason ? triangle.reason + ". " : "") +
        `The ${anchor} defines local origin (0, 0). Range rings show distance from the handset.` +
        (peers.some(peer => peer.angle) ? " Android UWB angles use the reporting antenna frame, forward at top." : "");
    if (triangle.points) {
      const extent = Math.max(.03, ...triangle.points.flatMap(point => point.map(Math.abs)));
      const scale = Math.min(width, height) * .34 / extent;
      const points = triangle.points.map(([east, north]) => [width / 2 + east * scale, height * .7 - north * scale]);
      context.strokeStyle = "#56e4ec";
      context.lineWidth = 2;
      context.beginPath();
      points.forEach(([x, y], i) => i ? context.lineTo(x, y) : context.moveTo(x, y));
      context.closePath();
      context.stroke();
      context.font = "13px system-ui";
      points.forEach(([x, y], i) => {
        context.fillStyle = ["#e8f3f7", ...colors][i];
        context.beginPath();
        context.arc(x, y, 4, 0, 2 * Math.PI);
        context.fill();
        context.fillText(["S26 (0, 0)", "S22", "Fold3"][i], x + 8, y - 8);
      });
      plot.setAttribute("aria-label", "Relative triangle with illustrative orientation");
      return;
    }
    const hasDirection = peers.some(peer => peer.angle?.azimuthDeg != null);
    plot.setAttribute("aria-label", hasDirection
      ? `Ranges and azimuths in the ${anchor} antenna frame, forward at top.`
      : `Live ranges centered on the ${anchor}. Peer bearings are unknown.`);
    const x = width / 2;
    const y = height / 2;
    const limit = Math.max(0, Math.min(x, y) - 28);
    const maximum = Math.max(0.5, ...peers.map(peer => peer.meters));
    context.strokeStyle = "#294050";
    context.beginPath();
    context.moveTo(x - limit - 12, y);
    context.lineTo(x + limit + 12, y);
    context.moveTo(x, y - limit - 12);
    context.lineTo(x, y + limit + 12);
    context.stroke();
    for (const peer of peers) {
      context.beginPath();
      context.arc(x, y, limit * peer.meters / maximum, 0, Math.PI * 2);
      const index = nativeViewer ? peers.indexOf(peer) % colors.length : allNames.indexOf(peer.peer);
      context.setLineDash(index === 0 ? [] : [6, 4]);
      context.strokeStyle = colors[index];
      context.lineWidth = 2;
      context.stroke();
      context.setLineDash([]);
      if (peer.angle) drawDirection(context, x, y, limit / maximum, limit, peer, peer.angle);
    }
    context.fillStyle = "#e8f3f7";
    context.beginPath();
    context.arc(x, y, 4, 0, Math.PI * 2);
    context.fill();
    context.font = "13px system-ui";
    context.fillText(anchor + " (0, 0)", x + 9, y - 10);
  }

  async function refresh() {
    let peers = [];
    let mode = "";
    let triangle = {};
    try {
      const response = await fetch("/api/demo-ranges", { cache: "no-store", signal: AbortSignal.timeout(2500) });
      const reporter = response.headers.get("X-LSMESH-Range-Origin");
      if (allNames.includes(reporter) || nativeViewer && reporter) origin = reporter;
      if (response.status === 200) {
        peers = await response.json();
        peers = peers.map(peer => ({ ...peer, angle: decodeAoa(peer) }));
        mode = response.headers.get("X-LSMESH-Range-Mode");
        if (nativeViewer) {
          const generation = response.headers.get("X-LSMESH-Plot-Generation");
          if (generation !== null && generation !== plotGeneration) {
            if (generation !== "0") plotMode.value = "spatial";
            plotGeneration = generation;
          }
        }
        if (mode === "rotation") {
          const edges = await fetch("/api/rotation-triangle", { cache: "no-store", signal: AbortSignal.timeout(2500) });
          if (edges.status === 200) triangle = await edges.json();
        }
      }
    } catch {
      // A disconnected handset has no live distances.
    }
    const pair = mode?.startsWith("pair-");
    const s22 = pair || mode === "s22-held";
    const anchor = nativeViewer ? (origin || "This phone") : origin ? shortNames[allNames.indexOf(origin)] : s22 ? "S22" : androidViewer ? "Handset" : "S26";
    const visibleNames = nativeViewer ? peers.map(peer => peer.peer) : origin ? allNames.filter(name => name !== origin && (names.includes(name) || peers.some(peer => peer.peer === name))) :
      pair ? [names[1]] : s22 ? names.slice(1) : names;
    title.textContent = origin ? origin + " · Live UWB" : pair ? "S22–Fold3 · Live UWB" : anchor + " · Live UWB";
    source.textContent = nativeViewer ? (peers.length ? "Live UWB · built-in phone session" : "Waiting for a fresh UWB measurement") : mode === "s26-ble" ?
      (peers.some(peer => !peer.stale) ? "Live S26 UWB ranges · Windows Bluetooth LE" : "Waiting for fresh S26 Bluetooth ranges") :
      mode === "fusion-usb-proof" ? "Controller UWB ranges over USB diagnostics · sampled · position unavailable" :
      peers.length === 0 ? "Waiting for handset readings over USB diagnostics" :
      ({rotation:"Controller rotation","pair-rotation":"S22–Fold3 controller rotation","pair-held":"Held S22–Fold3 session",
        "s22-held":"Held S22 session"}[mode]
        ?? (origin ? origin : "Held S26 session")) + " · live handset ranges over USB diagnostics";
    readings.replaceChildren(...visibleNames.map((name, index) => {
      const peer = peers.find(row => row.peer === name);
      const row = document.createElement("li");
      row.style.color = colors[nativeViewer ? index % colors.length : allNames.indexOf(name)];
      if (peer) {
        const inches = Math.round(peer.meters / 0.0254);
        const detail = mode === "s26-ble" || mode === "fusion-usb-proof"
          ? `${peer.stale ? "Stale · " : ""}${(peer.ageMs / 1000).toFixed(1)} s since receipt`
          : `${peer.samples} samples`;
        row.textContent = `${name} · ${peer.meters.toFixed(2)} m · ${Math.floor(inches / 12)} ft ${inches % 12} in · ${detail}`;
        if (peer.angle) row.textContent += angleReadout(peer, peer.angle);
      } else {
        row.textContent = `${name} · Waiting for a fresh range`;
      }
      return row;
    }));
    rotationEdges.hidden = !triangle.edges;
    rotationEdges.replaceChildren(...(triangle.edges ?? []).filter(Boolean).map(edge => {
      const row = document.createElement("li");
      row.textContent = `${edge.name} · ${edge.meters.toFixed(2)} m · at most ${(edge.ageMs / 1000).toFixed(1)} s old`;
      return row;
    }));
    latest = { peers: peers.filter(peer => !peer.stale), triangle, anchor };
    if (!nativeViewer && !manualPlotMode && latest.peers.length) {
      plotMode.value = latest.peers.some(peer => peer.angle?.azimuthDeg != null) ? "spatial" : "plan";
    }
    renderLatest();
    setTimeout(refresh, 850);
  }
  refresh();
}
