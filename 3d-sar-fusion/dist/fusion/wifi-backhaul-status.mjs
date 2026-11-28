if (location.hostname === "127.0.0.1") {
  const panel = document.getElementById("wifi-backhaul");
  const list = document.getElementById("wifi-backhaul-reports");
  const source = document.getElementById("roster-source");
  const status = document.getElementById("roster-status");
  const labels = {6: "Galaxy Z Fold3", 21: "Galaxy S21 Ultra", 22: "Galaxy S22 Ultra", 26: "Galaxy S26 Ultra"};
  const v2Nodes = {fold: 6, peer: 22, self: 26};
  const v2 = new Map();
  let wifi = [];
  panel.hidden = false;

  function render() {
    const overWifi = source.value === "wifi";
    const now = Date.now();
    const reports = (overWifi ? wifi : [...v2.values()])
      .filter(report => labels[report.node] && now - report.receivedAt <= (overWifi ? 3500 : 5000));
    status.textContent = reports.length
      ? overWifi ? "Authenticated handset reports · PC timing endpoint" : "Live reports through gateway 05"
      : overWifi ? "Waiting for authenticated handset Wi-Fi reports" : "Waiting for live Heltec V2 gateway reports";
    list.replaceChildren(...reports.sort((a, b) => a.node - b.node).map(report => {
      const row = document.createElement("li");
      const age = now - report.receivedAt;
      const rangeAge = age + (report.rangeAgeMs ?? 0);
      const range = Number.isFinite(report.rangeMeters) && rangeAge >= 0 && rangeAge <= 3000
        ? " · reported UWB " + report.rangeMeters.toFixed(2) + " m" : "";
      row.textContent = labels[report.node] + " · " + (age / 1000).toFixed(1) + " s ago" + range;
      return row;
    }));
  }

  window.addEventListener("fusion-gateway-record", ({ detail }) => {
    const node = v2Nodes[detail.kind];
    const receivedAt = detail.record?.receiverUnixMs;
    if (node && Number.isFinite(receivedAt)) v2.set(node, { node, receivedAt });
    if (source.value === "v2") render();
  });
  source.addEventListener("change", render);

  async function refresh() {
    try {
      const response = await fetch("/api/wifi-backhaul", { cache: "no-store", signal: AbortSignal.timeout(1500) });
      wifi = response.status === 200 ? await response.json() : [];
    } catch {
      wifi = [];
    }
    render();
    setTimeout(refresh, 1000);
  }
  render();
  refresh();
}
