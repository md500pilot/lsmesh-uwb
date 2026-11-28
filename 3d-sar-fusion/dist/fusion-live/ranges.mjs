import { decodeRanges } from "./range-data.mjs";
import { angleReadout, drawDirection } from "./aoa.mjs";
const plot = document.querySelector("#angles");
const originLabel = document.querySelector("#origin");
const frame = document.querySelector("#angle-frame");
const open = document.querySelector("#open");
const status = document.querySelector("#status");
const ranges = document.querySelector("#ranges");
const peers = ["Galaxy S22 Ultra", "Galaxy S21 Ultra", "Galaxy Z Fold3", "Galaxy S26 Ultra"];
let handle, timer, generation = 0;

function show(rows) {
  const origin = rows[0]?.origin || "Galaxy S26 Ultra";
  originLabel.textContent = `${origin} · local range origin`;
  plot.setAttribute("aria-label", `${origin} antenna-relative azimuth plot, antenna forward at top`);
  const angles = rows.filter(row => row.angle);
  plot.hidden = !angles.some(row => row.angle.azimuthDeg !== null);
  frame.hidden = !angles.length;
  const context = plot.getContext("2d");
  if (context && !plot.hidden) {
    context.clearRect(0, 0, plot.width, plot.height);
    const x = plot.width / 2, y = plot.height / 2;
    const radius = Math.min(x, y) - 15;
    const scale = radius / Math.max(0.5, ...angles.map(row => row.meters));
    context.fillStyle = "#eaf4f8";
    context.fillRect(x - 3, y - 3, 6, 6);
    context.font = "12px system-ui";
    context.fillText("Antenna forward", x - 48, 12);
    context.lineWidth = 2;
    for (const row of angles) {
      context.strokeStyle = ["#56e4ec", "#a9a8ff", "#f8b860", "#a2e9a8"][peers.indexOf(row.peer)];
      drawDirection(context, x, y, scale, radius, row, row.angle);
    }
  }
  ranges.replaceChildren(...peers.filter(peer => peer !== origin).flatMap(peer => {
    const name = document.createElement("dt");
    name.textContent = peer;
    const value = document.createElement("dd");
    const row = rows.find(row => row.peer === peer);
    value.textContent = row
      ? `${row.meters.toFixed(2)} m · ${(row.ageMs / 1000).toFixed(1)} s${row.ageMs > 8000 ? " · stale" : ""}`
      : "Awaiting range";
    if (row?.angle) value.textContent += angleReadout(row, row.angle);
    value.classList.toggle("stale", !row || row.ageMs > 8000);
    return [name, value];
  }));
}

async function refresh(current) {
  try {
    const file = await handle.getFile();
    const start = Math.max(0, file.size - 32768);
    const rows = decodeRanges(await file.slice(start).text(), Date.now(), start > 0);
    if (current !== generation) return;
    show(rows);
    status.textContent = rows.some(row => row.ageMs <= 8000)
      ? "Live handset measurements · local USB diagnostics" : "Waiting for fresh measurements";
  } catch {
    if (current !== generation) return;
    show([]);
    status.textContent = "Waiting for the local file to become readable";
  }
  if (current === generation) timer = setTimeout(() => refresh(current), 1000);
}

open.addEventListener("click", async () => {
  try {
    const [selected] = await window.showOpenFilePicker({
      multiple: false,
      types: [{description: "LS Mesh range feed", accept: {"application/x-ndjson": [".ndjson"]}}],
    });
    clearTimeout(timer);
    handle = selected;
    status.textContent = "Reading local ranges…";
    refresh(++generation);
  } catch (error) {
    if (error.name !== "AbortError") status.textContent = "Could not open the local range file";
  }
});

if (!("showOpenFilePicker" in window)) {
  open.disabled = true;
  status.textContent = "Use Chrome, Edge, or another browser with local file access.";
}
show([]);
