import { test } from "node:test";
import assert from "node:assert/strict";
import { decodeRanges } from "../3d-sar-fusion/dist/fusion-live/range-data.mjs";
import { angleReadout, localDirection } from "../3d-sar-fusion/dist/fusion-live/aoa.mjs";
import { measuredGeometry, projectLocal } from "../3d-sar-fusion/dist/fusion/uwb-space.mjs";

const reading = { peer: "Galaxy S22 Ultra", meters: 2, measurementNs: 1234, receivedMs: 10000 };
const sample = { source: "androidx-uwb", frame: "antenna-boresight", measurementNs: 1234,
  azimuthValid: true, azimuthDeg: 90, elevationValid: true, elevationDeg: 30 };
const frame = row => JSON.stringify({ source: "s26-usb", ranges: [row] }) + "\n";
const replay = (aoa, now = 10100) => decodeRanges(frame({ ...reading, aoa }), now)[0];

test("legacy ranges and expired or mismatched angles preserve range display", () => {
  for (const row of [replay(), replay(sample, 12001), replay({ ...sample, measurementNs: 1233 }),
    replay({ ...sample, frame: "north" }), replay({ ...sample, azimuthDeg: 181, elevationDeg: 91 })]) {
    assert.equal(row.meters, 2);
    assert.equal(row.angle, undefined);
  }
});

test("measured angles produce an antenna-relative point", () => {
  const row = replay(sample);
  const point = localDirection(row.angle, row.meters);
  assert.ok(Math.abs(point.right - Math.sqrt(3)) < 1e-10);
  assert.ok(Math.abs(point.forward) < 1e-10);
  assert.ok(Math.abs(point.up - 1) < 1e-10);
});

test("azimuth alone gives a ray and coarse vertical direction gives no elevation", () => {
  const row = replay({ ...sample, azimuthDeg: 0, elevationDeg: "above", elevationValid: false });
  assert.deepEqual(localDirection(row.angle, row.meters), { right: 0, forward: 1, up: null });
  assert.match(angleReadout(row, row.angle), /elevation unknown/);
  assert.doesNotMatch(angleReadout(row, row.angle), /right\/forward\/up/);
  assert.equal(localDirection(replay({ ...sample, azimuthValid: false }).angle, 2), null);
});

test("new range without angles replaces the previous angle for the same peer", () => {
  const feed = frame({ ...reading, aoa: sample }) + frame({ ...reading, receivedMs: 10001, measurementNs: 1235 });
  assert.equal(decodeRanges(feed, 10100)[0].angle, undefined);
});

test("3D plot separates measured height, bearing-only rays, and stale readings", () => {
  const full = replay(sample);
  const bearing = replay({ ...sample, elevationValid: false });
  const geometry = measuredGeometry([full, bearing, { ...full, stale: true }, replay()]);
  assert.equal(geometry.length, 2);
  assert.ok(Math.abs(geometry[0].point.up - 1) < 1e-10);
  assert.equal(geometry[1].point.up, null);
  const elevated = projectLocal(geometry[0].point, 0, 20);
  const ground = projectLocal({ ...geometry[0].point, up: 0 }, 0, 20);
  assert.ok(elevated[1] > ground[1]);
  assert.notDeepEqual(projectLocal(geometry[0].point, 90, 20), elevated);
});
