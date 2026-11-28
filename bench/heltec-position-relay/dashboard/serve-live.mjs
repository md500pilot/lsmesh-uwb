import { execFile, spawn } from "node:child_process";
import { open, readFile } from "node:fs/promises";
import { createServer } from "node:http";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

const args = process.argv.slice(2);
const sar = args.includes("--sar");
const androidHandset = args.includes("--android-handset");
const bleLive = args.find(arg => arg.startsWith("--ble-live="))?.slice(11);
const gatewayPort = args.find(arg => /^--gateway=COM\d+$/i.test(arg))?.slice(10);
const requestedPort = args.find(arg => arg.startsWith("--port="))?.slice(7);
const port = requestedPort === undefined ? (sar ? 18769 : 8768) : Number(requestedPort);
if (!Number.isInteger(port) || port < 1024 || port > 65535) throw Error("Invalid local dashboard port");
const [adb, serial, controller] = args.filter(arg =>
  arg !== "--sar" && arg !== "--android-handset" && !arg.startsWith("--gateway=") && !arg.startsWith("--port=") && !arg.startsWith("--ble-live="));
if (androidHandset && (!sar || controller || bleLive)) {
  throw Error("Use --android-handset with --sar and one handset serial");
}
if (bleLive && (!sar || gatewayPort || adb)) throw Error("BLE input requires --sar and its own local server");
if (!bleLive && (!adb || !serial || !/^[A-Za-z0-9]+$/.test(serial) ||
    (controller && !/^[A-Za-z0-9]+$/.test(controller)))) {
  throw Error("Use node serve-live.mjs ADB_PATH S22_USB_SERIAL [S26_USB_SERIAL] [--sar] [--port=PORT]");
}
const run = promisify(execFile);
const model = bleLive ? null : await run(adb, ["-s", serial, "shell", "getprop", "ro.product.model"], { timeout: 2000 })
  .then(result => result.stdout.trim(), error => {
    if (!controller || !/device .* not found/i.test(error.stderr ?? "")) throw error;
    return null;
  });
const viewerModels = new Map([
  ["SM-G998U1", "Galaxy S21 Ultra"],
  ["SM-G998U", "Galaxy S21 Ultra"],
  ["SM-S908U", "Galaxy S22 Ultra"],
  ["SM-S948U1", "Galaxy S26 Ultra"],
  ["SM-F926U", "Galaxy Z Fold3"],
]);
const androidOrigin = androidHandset ? viewerModels.get(model) : null;
if (androidHandset && !androidOrigin) throw Error("Select a supported, authorized viewer handset");
if (!androidHandset && model !== null && model !== "SM-S908U") throw Error("Select the authorized S22 Ultra receiver");
if (!bleLive && controller) {
  const info = await run(adb, ["-s", controller, "shell", "getprop", "ro.product.model"], { timeout: 2000 });
  if (info.stdout.trim() !== "SM-S948U1") throw Error("Select the authorized S26 Ultra controller");
}
const assets = new Map([
  ["/", ["index.html", "text/html"]],
  ["/style.css", ["style.css", "text/css"]],
  ["/app.mjs", ["app.mjs", "text/javascript"]],
  ["/vertical-replay-data.mjs", ["vertical-replay-data.mjs", "text/javascript"]],
  ["/protocol.mjs", ["protocol.mjs", "text/javascript"]]
]);
const sarRoot = new URL("../../../3d-sar-fusion/dist/", import.meta.url);
const triangleModule = await import(new URL("fusion/range-triangle.mjs", sarRoot));
async function readHandsetRanges(device) {
  if (!device) throw Error("No handset configured");
  const startedAt = performance.now();
  const { stdout } = await run(adb, ["-s", device, "shell",
    "cat /proc/uptime; run-as com.lsmesh.uwbstaging cat files/demo-distances.json"],
  { timeout: 2000, maxBuffer: 4096, windowsHide: true });
  const finishedAt = performance.now();
  const [uptime, snapshot] = stdout.trim().split(/\r?\n/, 2);
  const { writtenMonotonicMs, readings, mode, generation } = JSON.parse(snapshot);
  const uptimeMs = Number(uptime.split(" ")[0]) * 1000;
  const ageMs = uptimeMs - writtenMonotonicMs;
  if (!Number.isFinite(ageMs) || ageMs < -100 || ageMs > 2000 || !Array.isArray(readings)) {
    throw Error("Stale handset readings");
  }
  return {
    mode, generation,
    readings: readings.filter(reading =>
      Number.isFinite(reading.meters) && reading.meters >= 0 && reading.meters < 655 &&
      Number.isSafeInteger(reading.samples)).map(reading => ({
      ...reading, earliestMs: startedAt - (uptimeMs - reading.receivedMonotonicMs) - 10,
      latestMs: finishedAt - (uptimeMs - reading.receivedMonotonicMs) + 10,
    })),
  };
}
const blePeers = new Map([["21", "Galaxy S21 Ultra"], ["22", "Galaxy S22 Ultra"], ["6", "Galaxy Z Fold3"]]);
async function readBleRanges() {
  const file = await open(bleLive);
  try {
    const { size } = await file.stat();
    const start = Math.max(0, size - 128 * 1024);
    const buffer = Buffer.alloc(size - start);
    const { bytesRead } = await file.read(buffer, 0, buffer.length, start);
    const lines = buffer.toString("utf8", 0, bytesRead).split(/\r?\n/);
    if (start) lines.shift();
    lines.pop(); // The last row may be mid-write.
    const latest = new Map();
    const now = Date.now();
    for (const line of lines) {
      const [receivedNs, measurementNs, node, kind, value, , , peerId] = line.split(",");
      if (node !== "26" || kind !== "uwb_range_m" || !blePeers.has(peerId)) continue;
      const ageMs = now - Number(receivedNs) / 1e6;
      const meters = Number(value);
      if (!Number.isFinite(ageMs) || ageMs < 0 || ageMs > 30_000 ||
          !Number.isFinite(meters) || meters < 0 || meters >= 655 || !(Number(measurementNs) > 0)) continue;
      latest.set(peerId, { peer: blePeers.get(peerId), meters, ageMs: Math.round(ageMs), stale: ageMs > 8000 });
    }
    return [...latest.values()];
  } finally {
    await file.close();
  }
}
const gatewayRecords = new Map();
const wifiReports = new Map();
if (sar && !bleLive && process.env.LSMESH_PRIVATE_BACKHAUL_CONFIG) {
  const { startPrivateBackhaul } = await import("./wifi-backhaul.mjs");
  await startPrivateBackhaul(process.env.LSMESH_PRIVATE_BACKHAUL_CONFIG, wifiReports);
}
let gatewayReady = false;
if (sar && gatewayPort) {
  const bridge = spawn("python", ["-u", fileURLToPath(new URL("read-gateway.py", import.meta.url)), gatewayPort],
    { stdio: ["ignore", "pipe", "inherit"], windowsHide: true });
  createInterface({ input: bridge.stdout }).on("line", line => {
    if (line === "READY") gatewayReady = true;
    const node = /^FUSION_POSE_V1 (6|22|26) \d{1,4} [a-f0-9]{58}$/.exec(line)?.[1];
    if (gatewayReady && node) gatewayRecords.set(node, { line, receivedAt: Date.now() });
  });
  bridge.on("error", () => { gatewayReady = false; });
  bridge.on("exit", () => { gatewayReady = false; });
  process.on("exit", () => bridge.kill());
}
const types = {
  html: "text/html", mjs: "text/javascript", js: "text/javascript", css: "text/css",
  json: "application/json", png: "image/png", svg: "image/svg+xml", wasm: "application/wasm",
  jpeg: "image/jpeg", jpg: "image/jpeg", webp: "image/webp", woff2: "font/woff2",
};

createServer(async (request, response) => {
  response.setHeader("Cache-Control", "no-store");
  const expectedHost = request.headers.host === "127.0.0.1:" + port ||
    (androidOrigin && request.headers.host === "127.0.0.1:18769");
  if (!expectedHost ||
      (request.headers["sec-fetch-site"] && !["same-origin", "none"].includes(request.headers["sec-fetch-site"]))) {
    response.writeHead(403).end();
    return;
  }
  if (request.method !== "GET") {
    response.writeHead(405).end();
    return;
  }
  const route = request.url.split("?", 1)[0];
  const item = sar ? undefined : assets.get(route);
  if (item) {
    try {
      response.writeHead(200, { "Content-Type": item[1] }).end(await readFile(new URL("dist/" + item[0], import.meta.url)));
    } catch {
      response.destroy();
    }
  } else if (sar && route === "/api/gateway-usb") {
    if (!gatewayReady) response.writeHead(204).end();
    else {
      const records = [...gatewayRecords.values()].filter(record => Date.now() - record.receivedAt <= 5000);
      response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(records));
    }
  } else if (sar && route === "/api/wifi-backhaul") {
    const reports = [...wifiReports.values()].filter(report => Date.now() - report.receivedAt <= 3500);
    if (!reports.length) response.writeHead(204).end();
    else response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(reports));
  } else if (sar && route === "/api/demo-ranges") {
    if (bleLive) {
      const peers = await readBleRanges().catch(() => []);
      response.writeHead(200, { "Content-Type": "application/json", "X-LSMESH-Range-Mode": "s26-ble" })
        .end(JSON.stringify(peers));
      return;
    }
    if (androidOrigin) response.setHeader("X-LSMESH-Range-Origin", androidOrigin);
    try {
      const { readings, mode } = await readHandsetRanges(controller || serial);
      const peers = readings.filter(reading =>
        ["Galaxy S21 Ultra", "Galaxy S22 Ultra", "Galaxy Z Fold3", ...(androidOrigin ? ["Galaxy S26 Ultra"] : [])]
          .includes(reading.peer) && reading.peer !== androidOrigin &&
          (!androidOrigin || (reading.latestMs >= performance.now() - 2000 &&
            reading.earliestMs <= performance.now())))
        .map(({ peer, meters, samples, measurementNs, receivedMonotonicMs, earliestMs, aoa }) => ({
          peer, meters, samples, measurementNs,
          aoa: performance.now() - earliestMs +
            Math.max(0, receivedMonotonicMs - measurementNs / 1e6) <= 2000 ? aoa : undefined,
        }));
      const rangeMode = androidOrigin ? "android-handset" : ["rotation", "pair-rotation", "pair-held"].includes(mode)
        ? mode : controller ? "held" : "s22-held";
      response.writeHead(200, { "Content-Type": "application/json", "X-LSMESH-Range-Mode": rangeMode })
        .end(JSON.stringify(peers));
    } catch {
      response.writeHead(204).end();
    }
  } else if (sar && !bleLive && route === "/api/rotation-triangle") {
    try {
      const [s26, s22] = await Promise.all([readHandsetRanges(controller), readHandsetRanges(serial)]);
      const result = triangleModule.rotationTriangle(s26, s22, performance.now());
      response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(result));
    } catch {
      response.writeHead(204).end();
    }
  } else if (!bleLive && (route === "/api/pose" || route === "/api/peer")) {
    const peer = route === "/api/peer";
    if (peer && !controller) {
      response.writeHead(204).end();
      return;
    }
    try {
      const { stdout } = await run(adb, ["-s", peer ? controller : serial, "shell", "run-as", "com.lsmesh.uwbstaging",
        "cat", peer ? "files/relay-peer-reference.json" : "files/relay-pose.json"],
      { timeout: 2000, maxBuffer: 2048, windowsHide: true });
      const pose = JSON.parse(stdout);
      response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(pose));
    } catch {
      response.writeHead(204).end();
    }
  } else if (sar && /^\/[A-Za-z0-9_.\/-]*$/.test(route) && !route.split("/").some(part => part.startsWith("."))) {
    const relative = ["/", "/Command47.html"].includes(route) ? "index.html" : route.slice(1);
    try {
      const data = await readFile(new URL(relative, sarRoot));
      response.writeHead(200, { "Content-Type": types[relative.split(".").at(-1)] ?? "application/octet-stream" }).end(data);
    } catch {
      response.writeHead(404).end();
    }
  } else {
    response.writeHead(404).end();
  }
}).listen(port, "127.0.0.1", () => console.log("Fusion dashboard at http://127.0.0.1:" + port + "/"));
