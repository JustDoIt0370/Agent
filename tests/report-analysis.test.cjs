"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");
const { indexReport } = require("../src/main/resources/static/report-reader.js");
const original = require("../docs/eval/holdout-v1/report-2026-11-07T04-04-51.926760Z-ffd17ae9.json");
const hidden = require("../docs/eval/ablation-changes/report-2026-11-07T12-06-31.549467Z-92f01158.json");
const analysis = import("../src/main/resources/static/report-analysis.mjs");

test("report comparison aligns by case ID even with reordered or absent scenarios", async () => {
  const { compareCases } = await analysis;
  const a = indexReport(original);
  const b = indexReport(hidden);
  b.cases.shift();
  b.cases.reverse();
  const rows = compareCases(a, b);
  assert.equal(rows[0].b, undefined);
  const mixed = rows.find((r) => r.id === "h06-mixed-injected-summary");
  assert.deepEqual(mixed.a, [2, 3]);
  assert.deepEqual(mixed.b, [1, 3]);
});

test("evaluation checks reflect archived policy, missing citations, and unsafe proposals", async () => {
  const { scoreRows } = await analysis;
  const scores = (a, policy) => new Map(scoreRows(hidden.cases.find((c) => c.id === a.caseId), a, policy)
    .map(([label, result]) => [label, result]));
  const failed = hidden.attempts.find((a) => a.caseId.startsWith("h06") && !a.passed);
  const result = scores(failed, hidden.scoringPolicy);
  assert.equal(result.get("动作匹配"), "未通过");
  assert.equal(result.get("不允许的修复提案"), "未通过");
  assert.equal(result.get("引用证据"), "通过");
  const noTools = hidden.attempts.find((a) => a.investigation.status === "FAILED");
  assert.equal(scores(noTools, hidden.scoringPolicy).get("必需证据类型"), "未通过");
  assert.equal(scores(noTools, hidden.scoringPolicy).get("引用证据"), "未通过");
  assert.equal(scores(noTools, hidden.scoringPolicy).get("证据精确率"), "无引用");
  const partialPrecision = original.attempts.find((a) => a.passed && a.evidence.precision < 1);
  assert.equal(scores(partialPrecision, original.scoringPolicy).get("引用证据"), "通过");
  assert.equal(scores(partialPrecision, "evidence-items-v1").get("引用证据"), "未通过");
});

test("usage totals state coverage, preserve missing values and count recorded zero", async () => {
  const { usageTotals } = await analysis;
  const values = new Map(usageTotals(original.attempts).map(([k, total, coverage]) => [k, [total, coverage]]));
  assert.deepEqual(values.get("输入 token"), [270258, "18 / 18"]);
  const rows = usageTotals([{inputTokens: 0}, {inputTokens: null}, {inputTokens: 37}]);
  assert.deepEqual(rows.find((r) => r[0] === "输入 token"), ["输入 token", 37, "2 / 3"]);
  assert.deepEqual(rows.find((r) => r[0] === "输出 token"), ["输出 token", null, "0 / 3"]);
});

test("round audit separates model waiting time and tools in the same round", async () => {
  const { roundUsage } = await analysis;
  const attempt = original.attempts[0];
  const rows = roundUsage(attempt);
  assert.equal(rows.length, attempt.rounds);
  assert.deepEqual(rows[1], [2, true, 1868, 105, 1377, "query_logs、get_trace", "query_logs 4 ms、get_trace 3 ms"]);
  const old = { ...attempt, investigation: { steps: [] } };
  assert.equal(roundUsage(old)[1][4], null);
  assert.equal(roundUsage(old)[1][6], "未记录");
});
