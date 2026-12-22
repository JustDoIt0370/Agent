const test = require("node:test");
const assert = require("node:assert/strict");
const lib = import("../src/main/resources/static/access-log-data.mjs");

test("combined 与 JSONL 归一化时区，丢弃身份字段与未知路径明文", async () => {
  const { parseAccessLog } = await lib;
  const combined = '10.0.0.1 - alice [01/Apr/2025:18:24:06 +0800] "GET /api/private/52?token=secret HTTP/1.1" 503 80 "-" "ua"';
  const json = JSON.stringify({ timestamp: "2025-04-01T10:24:06Z", method: "GET",
    path: "https://alice:secret@host/api/private/77#secret", status: "503", Authorization: "secret" });
  const result = parseAccessLog(combined + "\n\n" + json + "\nwrong");
  assert.equal(result.records.length, 2);
  assert.equal(result.skipped, 1);
  assert.equal(result.blanks, 1);
  assert.deepEqual(result.records[0], result.records[1]);
  assert.equal(result.records[0].path, "/api/~1/:id");
  assert.doesNotMatch(JSON.stringify(result.records), /10\.0\.0\.1|secret|alice|private|host/);
});

test("无效时间、空文件、文件和行数边界", async () => {
  const { parseAccessLog, readAccessLog } = await lib;
  const entry = { timestamp: "2025-02-30T15:00:00Z", method: "GET", path: "/", status: 200 };
  assert.equal(parseAccessLog(JSON.stringify(entry)).skipped, 1);
  assert.equal(parseAccessLog("").lines, 0);
  await assert.rejects(readAccessLog({ size: 9 * 1024 * 1024 }), /8 MiB/);
  assert.throws(() => parseAccessLog("\n".repeat(50001)), /50,000/);
});

test("状态筛选保留端点真实错误率与分布，钻取仅保留匹配样本", async () => {
  const { groupEndpoints } = await lib;
  const rows = [200, 404, 503, 200].map((status) => ({ method: "GET", path: "/api", status }));
  rows.push({ method: "POST", path: "/api", status: 503 }, { method: "POST", path: "/", status: 200 });
  const groups = groupEndpoints(rows, { status: "503", path: "api", order: "rate" });
  assert.deepEqual(groups.map((g) => g.key), ["POST /api", "GET /api"]);
  assert.deepEqual(groups.map((g) => g.rate), [1, 0.5]);
  assert.equal(groups[1].statuses.get(200), 2);
  assert.deepEqual(groups[1].samples.map((r) => r.status), [503]);
  assert.equal(groupEndpoints(rows, { method: "DELETE" }).length, 0);
});

test("稀疏窗口按 UTC 排序，半开边界正确，摘要只包含聚合数据", async () => {
  const { parseAccessLog, aggregateSummary, timeWindows } = await lib;
  const events = [
    ["2025-04-01T18:05:00+08:00", 503], ["2025-04-01T10:04:59.900Z", 404],
    ["2025-04-01T12:10:00Z", 200],
  ].map(([timestamp, status]) => JSON.stringify({ timestamp, method: "POST", path: "/secret?token=private", status }));
  const data = parseAccessLog(events.join("\n"));
  const summary = aggregateSummary(data, 5, false);
  assert.deepEqual(summary.windows.map((w) => [new Date(w.start).toISOString(), w.total, w.clientErrors, w.serverErrors]), [
    ["2025-04-01T10:00:00.000Z", 1, 1, 0], ["2025-04-01T10:05:00.000Z", 1, 0, 1], ["2025-04-01T12:10:00.000Z", 1, 0, 0],
  ]);
  assert.deepEqual(summary.endpoints[0].statusCounts, { 200: 1, 404: 1, 503: 1 });
  assert.doesNotMatch(JSON.stringify(summary), /private|secret|samples|10:04:59/);
  assert.equal(summary.source, "LOCAL_FILE");
  assert.equal(aggregateSummary(data, 1, true).source, "BUILT_IN_EXAMPLE");
  assert.throws(() => timeWindows([], 0), RangeError);
});
