import { decodeGatewayRecord } from "./gateway-record.mjs?v=three-phone";

const source = document.getElementById("scene-source");
const button = document.getElementById("gateway-usb");
const status = document.getElementById("gateway-usb-status");
if (location.hostname !== "127.0.0.1") {
  source.querySelector('[value="live"]').remove();
  source.value = "replay";
  source.dispatchEvent(new Event("change"));
} else {
  document.getElementById("gateway-usb-controls").hidden = false;
  button.disabled = !navigator.serial;
  if (!navigator.serial) status.textContent = "This browser does not expose Web Serial.";
  let port, reader;
  let desktopBridge = false;
  const delivered = new Map();
  async function pollDesktopBridge() {
    if (!port && !reader) {
      try {
        const response = await fetch("/api/gateway-usb", { cache: "no-store", signal: AbortSignal.timeout(2000) });
        if (response.status === 200) {
          const records = await response.json();
          desktopBridge = true;
          button.disabled = true;
          status.textContent = records.length
            ? "Gateway 05 USB · receiving phone records"
            : "Gateway 05 USB · waiting for fresh phone records";
          for (const entry of records) {
            const record = decodeGatewayRecord(entry.line, entry.receivedAt);
            if (record && delivered.get(record.kind) !== entry.receivedAt) {
              delivered.set(record.kind, entry.receivedAt);
              window.dispatchEvent(new CustomEvent("fusion-gateway-record", { detail: record }));
            }
          }
        } else if (desktopBridge) {
          desktopBridge = false;
          button.disabled = !navigator.serial;
          status.textContent = "Gateway 05 USB bridge disconnected";
        }
      } catch {
        if (desktopBridge) status.textContent = "Waiting for the local gateway service";
      }
    }
    setTimeout(pollDesktopBridge, 1000);
  }
  pollDesktopBridge();
  button.addEventListener("click", async () => {
    if (reader) {
      await reader.cancel();
      return;
    }
    button.disabled = true;
    try {
      port = await navigator.serial.requestPort({ filters: [{ usbVendorId: 0x303a }] });
      await port.open({ baudRate: 115200 });
      const send = async text => {
        const writer = port.writable.getWriter();
        try { await writer.write(new TextEncoder().encode(text)); }
        finally { writer.releaseLock(); }
      };
      reader = port.readable.getReader();
      await send("I");
      status.textContent = "Checking the gateway identity";
      const abort = setTimeout(() => reader?.cancel().catch(() => {}), 4000);
      button.disabled = false;
      button.textContent = "Disconnect USB";
      const decoder = new TextDecoder();
      let buffer = "", identified = false;
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split("\n");
        buffer = lines.pop().slice(-512);
        for (const line of lines) {
          if (!identified && line.includes("ID LSMESH-05 node_id=5 V7.30.153")) {
            clearTimeout(abort);
            identified = true;
            await send("v");
            status.textContent = "Gateway 05 connected · waiting for phone positions";
          }
          if (!identified) continue;
          const record = decodeGatewayRecord(line);
          if (record) {
            status.textContent = "Gateway 05 is receiving phone records";
            window.dispatchEvent(new CustomEvent("fusion-gateway-record", { detail: record }));
          }
        }
      }
      clearTimeout(abort);
      status.textContent = identified ? "Gateway disconnected" : "Could not verify gateway 05";
    } catch {
      status.textContent = "Could not open the selected USB gateway.";
    } finally {
      reader?.releaseLock();
      reader = undefined;
      await port?.close().catch(() => {});
      port = undefined;
      button.disabled = false;
      button.textContent = "Connect gateway 05";
    }
  });
}
