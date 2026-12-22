const assert = require("node:assert/strict");
const { test } = require("node:test");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const vm = require("node:vm");

const source = readFileSync(join(__dirname, "../src/main/resources/static/telemetry.js"), "utf8");
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[c]);
const compare = vm.runInNewContext(source + "\ncompareSnapshots", { $: () => ({}), esc });
const series = (labels, value, timestamp) => ({ labels, points: [{ timestamp, value, raw: value === null ? "+Inf" : String(value) }] });
const snapshot = (end, rows) => ({
  source: "PROMETHEUS", sourceHost: "localhost", job: "shop", queryId: "latency", expression: 'rate{job="shop"}', unit: "s",
  createdAt: new Date(end * 1000).toISOString(), start: end - 60, end, step: 15,
  range: { status: "SUCCESS", message: "读取成功", warnings: [], truncated: false, series: rows },
});
const a = { instance: "blue", job: "shop" }, b = { job: "shop", instance: "green" };

test("aligns all labels regardless of order without comparing new or absent instances to zero", () => {
  const left = snapshot(100, [series(a, 3, 100)]);
  const right = snapshot(160, [series(b, 7, 160), series({ job: "shop", instance: "blue" }, 5, 160)]);
  const html = compare(left, right);
  assert.match(html, /<td>\+2<\/td>/);
  assert.match(html, /未返回此序列/);
  assert.match(html, /无法计算/);
  assert.doesNotMatch(html, /<td>\+7<\/td>/);
});

test("guards mismatched queries and unit changes even on the same host", () => {
  const left = snapshot(100, [series(a, 1, 100)]);
  for (const key of ["sourceHost", "job", "queryId", "expression", "unit"]) {
    assert.doesNotMatch(compare(left, { ...left, [key]: "different" }), /<table>/);
  }
});

test("a missing final evaluation, ambiguous labels or non-finite last value cannot be treated as a current reading", () => {
  const left = snapshot(100, [series(a, 3, 100)]);
  const right = snapshot(160, [series(a, null, 160)]);
  right.range.series[0].points.unshift({ timestamp: 145, value: 12, raw: "12" });
  assert.match(compare(left, right), /缺失值（\+Inf）/);
  assert.match(compare(left, right), /无法计算/);
  right.range.series[0].points.pop();
  assert.match(compare(left, right), /窗口末次采样缺失/);
  assert.match(compare(left, right), /无法计算/);
  right.range.series.push(series(a, 9, 160));
  assert.match(compare(left, right), /标签重复/);
  assert.doesNotMatch(compare(left, right), /<td>\+6<\/td>/);
});
