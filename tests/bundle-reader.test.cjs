const { test } = require("node:test");
const assert = require("node:assert/strict");
const { validate, readBundle } = require("../src/main/resources/static/bundle-reader.js");
const bare = () => ({
  schemaVersion: 2,
  investigation: { id: "i1", status: "FAILED", steps: [], evidence: [], diagnosis: null },
});

test("读取已终止且没有结论的历史 v1 与 v2 包", async () => {
  for (const schemaVersion of [1, 2]) {
    const bundle = { ...bare(), schemaVersion, context: { recorded: false }, approval: null };
    assert.deepEqual(await readBundle(new Blob([JSON.stringify(bundle)])), bundle);
  }
});

test("拒绝评测报告、错绑的审批回执和大文件", async () => {
  assert.throws(() => validate({ schemaVersion: 1, attempts: [] }), /单次调查/);
  assert.throws(() => validate({ ...bare(), approval: { runId: "other" } }), /不匹配/);
  await assert.rejects(readBundle({ size: 17 * 1024 * 1024, text: () => assert.fail("oversized file read") }), /16 MiB/);
  await assert.rejects(readBundle(new Blob(["{"])), /无法读取 JSON/);
});

test("工具、引用和原始数据搜索共同生效，重复关键词不会把未引用证据算作引用", () => {
  const { indexEvidence, filterEvidence } = require("../src/main/resources/static/bundle-reader.js");
  const data = { spans: [{ name: "jdbc.query", outcome: "OK" }] };
  const run = {
    evidence: [
      { id: "EV-1", tool: "get_trace", data },
      { id: "EV-2", tool: "get_trace", data },
      { id: "EV-3", tool: "query_logs", data: ["jdbc.query"] },
    ],
    diagnosis: { evidenceIds: ["EV-1", "EV-1"] },
  };
  const index = indexEvidence(run);
  const found = filterEvidence(index, "get_trace", "other", " JDBC.QUERY ");
  assert.deepEqual(found.map((item) => item.entry.id), ["EV-2"]);
  assert.equal(filterEvidence(index, "", "cited", "query_logs").length, 0);
  assert.deepEqual(filterEvidence(index, "", "all", "ev-3").map((item) => item.entry.id), ["EV-3"]);
  assert.ok(indexEvidence({ ...run, diagnosis: null }).every((item) => !item.cited));
});
