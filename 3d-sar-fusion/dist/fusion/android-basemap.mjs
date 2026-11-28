const panel = document.getElementById("android-basemap");
const enabled = location.hostname === "127.0.0.1" && new URLSearchParams(location.search).get("viewer") === "android";

if (enabled) {
  panel.hidden = false;
  const status = document.getElementById("android-map-status");
  const basemap = document.getElementById("android-map-layer");
  const view = document.getElementById("android-map-view");
  const buildings = document.getElementById("android-map-buildings");
  const massgis = document.getElementById("android-map-massgis");
  const parcels = document.getElementById("android-map-parcels");
  const floor = document.getElementById("android-map-floor");
  const esri = "https://server.arcgisonline.com/ArcGIS/rest/services/";
  const usgs = "https://basemap.nationalmap.gov/arcgis/rest/services/";
  const ma = "https://tiles.arcgis.com/tiles/hGdibHYSPO59RG1h/arcgis/rest/services/";
  const arcgis = url => url + "/MapServer/tile/{z}/{y}/{x}";
  const layers = {
    detail: [arcgis(esri + "World_Imagery"), 20, "Imagery © Esri"],
    clarity: [arcgis("https://clarity.maptiles.arcgis.com/arcgis/rest/services/World_Imagery"), 20, "Imagery © Esri Clarity"],
    satellite: [arcgis(esri + "World_Imagery"), 19, "Imagery © Esri"],
    hd: [arcgis(usgs + "USGSImageryOnly"), 16, "Imagery © USGS The National Map"],
    labels: [arcgis(usgs + "USGSImageryTopo"), 16, "© USGS The National Map"],
    "esri-terrain": [arcgis(esri + "World_Topo_Map"), 19, "Topo © Esri"],
    "osm-terrain": ["https://a.tile.opentopomap.org/{z}/{x}/{y}.png", 17, "© OpenTopoMap, © OpenStreetMap contributors"],
    massgis: [arcgis(ma + "orthos2023"), 20, "Imagery © MassGIS 2023"],
    parcels: [arcgis(ma + "MassGIS_Level3_Parcels"), 20, "Parcels © MassGIS"],
  };
  floor.addEventListener("click", () => document.getElementById("scene-title").scrollIntoView());
  try {
    const { Map, NavigationControl } = await import("../vendor/maplibre/maplibre-gl.mjs");
    let streetStyle = null;
    try {
      const response = await fetch("https://tiles.openfreemap.org/styles/bright", {
        signal: AbortSignal.timeout(6000), referrerPolicy: "no-referrer"
      });
      if (response.ok) streetStyle = await response.json();
    } catch {
      // Satellite remains available if the street style cannot be reached.
    }
    const map = new Map({
      container: "android-map-canvas",
      center: [-71.0589, 42.3601],
      zoom: 16,
      pitch: 0,
      style: streetStyle ?? { version: 8, sources: {}, layers: [
        { id: "background", type: "background", paint: { "background-color": "#172532" } }
      ] },
    });
    map.addControl(new NavigationControl({ showCompass: true }), "top-right");
    const ready = new Set();
    const failed = new Set();
    function annotate() {
      const id = basemap.value;
      const details = id === "street" ? "OpenFreeMap streets" : basemap.selectedOptions[0].text;
      status.textContent = ready.has(id) ? details + (view.value === "3d" ? " · 3D view" : " · 2D view") :
        failed.has(id) || id === "street" && !streetStyle ? details + " unavailable. Try another basemap." : "Loading " + details + "…";
      for (const [id, checkbox, label] of [["massgis", massgis, "MA aerial"], ["parcels", parcels, "MA parcels"]]) {
        if (checkbox.checked) status.textContent += " · " + label +
          (ready.has(id) ? "" : failed.has(id) ? " unavailable here" : " loading");
      }
      if (buildings.checked && (!streetStyle || failed.has("street") && !ready.has("street"))) status.textContent += " Buildings unavailable.";
    }
    function controls() {
      if (!map.getLayer("sar-satellite")) return;
      for (const id of Object.keys(layers)) {
        const show = id === "massgis" ? massgis.checked : id === "parcels" ? parcels.checked : basemap.value === id;
        map.setLayoutProperty("sar-" + id, "visibility", show ? "visible" : "none");
      }
      if (map.getLayer("sar-footprints")) {
        map.setLayoutProperty("sar-footprints", "visibility", buildings.checked && view.value === "2d" ? "visible" : "none");
        map.setLayoutProperty("sar-buildings", "visibility", buildings.checked && view.value === "3d" ? "visible" : "none");
      }
      map.easeTo({ pitch: view.value === "3d" ? 59 : 0, duration: matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 300 });
      annotate();
    }
    map.on("sourcedata", event => {
      const id = event.sourceId === "openmaptiles" ? "street" : event.sourceId?.startsWith("sar-") ? event.sourceId.slice(4) : null;
      if (id && event.tile?.state === "loaded") ready.add(id);
      annotate();
    });
    map.on("error", event => {
      const id = event.sourceId?.startsWith("sar-") ? event.sourceId.slice(4) : basemap.value;
      failed.add(id);
      annotate();
    });
    map.once("style.load", () => {
      for (const [id, [tiles, maxzoom, attribution]] of Object.entries(layers)) {
        const key = "sar-" + id;
        map.addSource(key, { type: "raster", tiles: [tiles], tileSize: 256, maxzoom, attribution });
        map.addLayer({ id: key, type: "raster", source: key, layout: { visibility: "none" },
          ...(id === "parcels" ? { minzoom: 15, paint: { "raster-opacity": .9 } } : {}) });
      }
      if (map.getSource("openmaptiles")) {
        const building = { source: "openmaptiles", "source-layer": "building", minzoom: 14 };
        map.addLayer({ ...building, id: "sar-footprints", type: "fill",
          paint: { "fill-color": "#7ec5e4", "fill-opacity": .28 } });
        map.addLayer({ ...building, id: "sar-buildings", type: "fill-extrusion", layout: { visibility: "none" },
          paint: { "fill-extrusion-color": "#9bbacc", "fill-extrusion-opacity": .63,
            "fill-extrusion-height": ["coalesce", ["get", "render_height"], 0],
            "fill-extrusion-base": ["coalesce", ["get", "render_min_height"], 0] } });
      } else {
        buildings.disabled = true;
        basemap.value = "satellite";
      }
      controls();
    });
    for (const control of [basemap, view, buildings, massgis, parcels]) control.addEventListener("change", controls);
  } catch {
    status.textContent = "Map renderer unavailable on this device. Position and relative ranging remain below.";
  }
}
