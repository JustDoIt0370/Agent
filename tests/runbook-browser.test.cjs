const assert = require("node:assert/strict");
const test = require("node:test");
const { matches, url } = require("../src/main/resources/static/runbook-browser.js");

const book = {
  id: "RB-POOL-001", causeCode: "POOL_EXHAUSTION", title: "数据库连接池耗尽", symptom: "pool.acquire 超时",
  checks: ["区分连接等待和 SQL 变慢"], actionKey: "RELEASE_POOL_HOLDERS", actionLabel: "释放占用", tags: ["hikari"],
};

test("matches all terms across ID, symptoms, tags and steps", () => {
  assert.ok(matches(book, "rb-pool   等待 HIKARI"));
  assert.ok(matches(book, "pool.acquire"));
  assert.ok(matches(book, ""));
  assert.equal(matches(book, "hikari 无关症状"), false);
});

test("links preserve book and investigation identity and encode query values", () => {
  assert.equal(url("RB-SQL-001", "run-2"), "#books?id=RB-SQL-001&run=run-2");
  assert.equal(url(null, "run-2"), "#books?run=run-2");
  assert.equal(url("x&run=other", "bad/key"), "#books?id=x%26run%3Dother");
});

test("checklist records isolate investigations, versions, books and individual instructions", () => {
  const { progressKey } = require("../src/main/resources/static/runbook-browser.js");
  const first = progressKey(book, "run-2", "核实调用链");
  const alternatives = [
    progressKey(book, null, "核实调用链"),
    progressKey(book, "run-3", "核实调用链"),
    progressKey({ ...book, version: "2.0" }, "run-2", "核实调用链"),
    progressKey({ ...book, id: "RB-HTTP-001" }, "run-2", "核实调用链"),
    progressKey(book, "run-2", "复核指标"),
  ];
  assert.equal(new Set([first, ...alternatives]).size, 6);
});
