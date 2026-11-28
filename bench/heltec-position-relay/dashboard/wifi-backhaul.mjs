import { createServer } from "node:https";
import { readFile } from "node:fs/promises";
import { timingSafeEqual } from "node:crypto";

const nodes = new Set([6, 21, 22, 26]);
const hex = /^[0-9a-f]{64}$/i;

export function backhaulHandler(tokens, reports) {
  const credentials = Object.entries(tokens).map(([node, token]) => {
    if (!nodes.has(Number(node)) || !hex.test(token)) throw Error("Invalid device credentials");
    return [Number(node), Buffer.from(token, "hex")];
  });
  if (!credentials.length || new Set(credentials.map(([, token]) => token.toString("hex"))).size !== credentials.length)
    throw Error("Use a distinct token for each authorized handset");
  return async (req, res) => {
    res.setHeader("Cache-Control", "no-store");
    if (req.url !== "/v1/backhaul" || req.method !== "POST") return res.writeHead(404).end();
    const token = /^Bearer ([0-9a-f]{64})$/i.exec(req.headers.authorization ?? "")?.[1];
    const credential = token && credentials.find(([, expected]) =>
      timingSafeEqual(expected, Buffer.from(token, "hex")));
    if (!credential) return res.writeHead(401).end();
    const receivedMs = Math.floor(performance.now());
    try {
      let body = "";
      for await (const chunk of req) {
        body += chunk.toString("utf8");
        if (body.length > 512) return res.writeHead(413).end();
      }
      const sample = JSON.parse(body);
      const [node] = credential;
      if (sample.node !== node) return res.writeHead(403).end();
      const report = { node, receivedAt: Date.now() };
      if (sample.rangeMeters !== undefined) {
        if (!Number.isFinite(sample.rangeMeters) || sample.rangeMeters < 0 || sample.rangeMeters >= 655 ||
            !Number.isInteger(sample.rangeAgeMs) || sample.rangeAgeMs < 0 || sample.rangeAgeMs > 2000)
          return res.writeHead(400).end();
        report.rangeMeters = sample.rangeMeters;
        report.rangeAgeMs = sample.rangeAgeMs;
      }
      if (sample.pose !== undefined) {
        if (typeof sample.pose !== "string" || !/^72[a-f0-9]{56}$/.test(sample.pose)) return res.writeHead(400).end();
        report.pose = sample.pose;
      }
      reports.set(node, report);
      const sentMs = Math.floor(performance.now());
      return res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ receivedMs, sentMs }));
    } catch {
      return res.writeHead(400).end();
    }
  };
}

export async function startPrivateBackhaul(configuration, reports) {
  const config = JSON.parse(await readFile(configuration, "utf8"));
  const ip = String(config.bind).split(".");
  const octets = ip.map(Number);
  const privateAddress = ip.length === 4 && ip.every((part, index) => /^\d{1,3}$/.test(part) && octets[index] <= 255) &&
    (octets[0] === 10 || octets[0] === 172 && octets[1] >= 16 && octets[1] <= 31 ||
      octets[0] === 192 && octets[1] === 168);
  if (!privateAddress || !Number.isInteger(config.port) || config.port < 1024 || config.port > 65535)
    throw Error("Configure an explicit private IPv4 address and nonprivileged port");
  const handler = backhaulHandler(config.tokens, reports);
  const [key, cert] = await Promise.all([readFile(config.keyFile), readFile(config.certFile)]);
  const server = createServer({ key, cert, minVersion: "TLSv1.2", requestTimeout: 3000 }, handler);
  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(config.port, config.bind, resolve);
  });
  return server;
}
