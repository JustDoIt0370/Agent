const { test } = require("node:test");
const assert = require("node:assert/strict");
const { recordedMetrics, compareMeasurements } = require("../src/main/resources/static/compare-runs.js");

test("compare rate in percentage points and keep missing evidence out of deltas", () => {
  const evidence = [
    {tool: "get_metrics", data: {windowId: "old", samples: 99, errorRate: 1}},
    {tool: "get_metrics", data: {windowId: "new", samples: 0}},
    {tool: "get_metrics", data: {windowId: "new", samples: 4, errorRate: 0.5, meanSqlMs: 125}},
  ];
  const first = recordedMetrics({windowId: "new", evidence});
  const rows = compareMeasurements(first, {data: {errorRate: 0, samples: 8}});
  assert.deepEqual(rows.find(r => r[0] === "错误率"), ["错误率", "50 %", "0 %", "-50 个百分点"]);
  assert.deepEqual(rows.find(r => r[0] === "平均 SQL 耗时"), ["平均 SQL 耗时", "125 ms", "未记录", "未记录"]);
  assert.equal(recordedMetrics({evidence: []}), undefined);
});
