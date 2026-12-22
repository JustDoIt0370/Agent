const assert = require("node:assert/strict");
const { test } = require("node:test");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const vm = require("node:vm");

const source = readFileSync(join(__dirname, "../src/main/resources/static/telemetry.js"), "utf8");
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[c]);
const { rangePicker, prometheusChart } = vm.runInNewContext(source + "\n({ rangePicker, prometheusChart })", {
  $: () => ({}), esc,
});
const snapshot = { start: 100, end: 190, step: 15, unit: "req/s" };
const point = (timestamp, value) => ({ timestamp, value, raw: value === null ? "NaN" : String(value) });

test("each archived series, including the seventh instance, is selectable by complete labels", () => {
  const series = Array.from({ length: 7 }, (_, i) => ({
    labels: { instance: "worker-" + i, job: "<checkout>", __name__: "up" }, points: [],
  }));
  const html = rangePicker({ series });
  assert.equal((html.match(/<option /g) || []).length, 7);
  assert.match(html, /worker-6/);
  assert.match(html, /&lt;checkout&gt;/);
});

test("missing and skipped samples break the plotted line and preserve the original raw sample", () => {
  const series = { labels: {}, points: [
    point(100, -0.1), point(115, -0.2), point(130, null), point(145, 0), point(190, 0.1),
  ] };
  const html = prometheusChart(series, snapshot);
  const path = html.match(/<path d="([^"]+)"/)[1];
  assert.equal(path.match(/M/g).length, 3);
  assert.equal(path.match(/L/g).length, 1);
  assert.match(html, /有限采样 4\/5/);
  assert.match(html, /缺失值（NaN）/);
  assert.match(html, /req\/s/);
});

test("non-finite and constant series keep a readable scale without fabricating observations", () => {
  const missing = prometheusChart({ points: [point(100, null)] }, snapshot);
  assert.doesNotMatch(missing, /<circle|<svg/);
  assert.match(missing, /查看范围采样（1 个）/);
  const flat = prometheusChart({ points: [point(100, 0.001), point(115, 0.001)] }, snapshot);
  assert.match(flat, /最小值 0.001 · 最大值 0.001/);
  assert.doesNotMatch(flat.match(/<path d="([^"]+)"/)[1], /NaN|Infinity/);
});
