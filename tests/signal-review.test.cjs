const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const path = require("node:path");

const root = path.join(__dirname, "..");
const script = fs.readFileSync(path.join(root, "src/main/resources/static/signal-review.js"), "utf8");
const render = vm.runInNewContext(script + "\nsignalReview", { esc: String });
const report = require("../docs/eval/holdout-v1/report-2026-11-07T04-04-51.926760Z-ffd17ae9.json");

test("阈值复核分别展示同一窗口里的两个独立耗时信号", () => {
  const run = report.attempts.find((a) => a.caseId.startsWith("h06") && !a.passed).investigation;
  assert.equal(run.diagnosis.causeCode, "DOWNSTREAM_TIMEOUT");
  const html = render(run);
  assert.equal(html.match(/达到阈值/g).length, 2);
  assert.match(html, /163\.3 ms/);
  assert.match(html, /EV-\d+ DOWNSTREAM_TIMEOUT/);
  const metric = structuredClone(run.evidence.find((entry) => entry.tool === "get_metrics"));
  metric.data.serviceSlo.SLOW_SQL.meanSqlMsGte = 999;
  const onlyMetrics = render({ evidence: [metric] });
  assert.equal(onlyMetrics.match(/达到阈值/g).length, 1);
  assert.match(onlyMetrics, /尚无链路/);
});

test("旧调查或空窗口不会显示阈值判定", () => {
  assert.equal(render({ evidence: [] }), "");
  for (const data of [{ samples: 20 }, { samples: 0, serviceSlo: {} }]) {
    assert.doesNotMatch(render({ evidence: [{ tool: "get_metrics", data }] }), /低于阈值|达到阈值/);
  }
});
