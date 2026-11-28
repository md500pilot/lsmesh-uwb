import { readFile } from "node:fs/promises";
import { createServer } from "node:http";

const port = 18786;
const root = new URL("../3d-sar-fusion/dist/", import.meta.url);
const url = `http://127.0.0.1:${port}`;
let samples = 0;

const server = createServer(async (request, response) => {
  const path = new URL(request.url, url).pathname;
  if (request.method !== "GET") return response.writeHead(405).end();
  if (path === "/") return response.writeHead(302, { Location: "/fusion/index.html#demo-ranges" }).end();
  if (path === "/api/demo-ranges") {
    const stamp = Math.round(performance.now() * 1e6) + 1;
    const step = ++samples / 5;
    const rows = [
      ["Galaxy Z Fold3", 2.2, -46, 25 + 9 * Math.sin(step)],
      ["Galaxy S21 Ultra", 1.9, 35 + 14 * Math.sin(step), -21],
      ["Galaxy S26 Ultra", 2.8, null, null],
    ].map(([peer, meters, azimuthDeg, elevationDeg]) => ({
      peer, meters, samples, measurementNs: stamp,
      aoa: azimuthDeg === null ? undefined : {
        source: "androidx-uwb", frame: "antenna-boresight", measurementNs: stamp,
        azimuthValid: true, azimuthDeg, elevationValid: true, elevationDeg,
      },
    }));
    return response.writeHead(200, {
      "Content-Type": "application/json",
      "X-LSMESH-Range-Mode": "synthetic-replay",
      "X-LSMESH-Range-Origin": "Galaxy S22 Ultra",
    }).end(JSON.stringify(rows));
  }
  if (path.startsWith("/api/")) return response.writeHead(204).end();
  const type = { html: "text/html", mjs: "text/javascript", css: "text/css" }[path.split(".").pop()];
  if (!type || !/^\/(?:fusion(?:-live)?|vendor\/maplibre)\/[\w.-]+$/.test(path)) {
    return response.writeHead(404).end();
  }
  try {
    const content = await readFile(new URL(path.slice(1), root));
    response.writeHead(200, { "Content-Type": type }).end(content);
  } catch (error) {
    response.writeHead(error.code === "ENOENT" ? 404 : 500).end();
  }
});

server.listen(port, "127.0.0.1", () => console.log(`Synthetic UWB Fusion demo: ${url}`));
