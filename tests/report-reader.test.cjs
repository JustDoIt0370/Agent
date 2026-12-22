"use strict";

const assert = require("node:assert/strict");
const { readdirSync, readFileSync } = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const { indexReport, readReport } = require("../src/main/resources/static/report-reader.js");

const evalDir = path.join(__dirname, "../docs/eval");

test("archived CLI reports retain their original case scores, including attempts without a diagnosis", () => {
  for (const dir of [evalDir, path.join(evalDir, "holdout-v1"), path.join(evalDir, "ablation-changes")]) {
    const reports = readdirSync(dir).filter((name) => /^report-.*\.json$/.test(name));
    assert.ok(reports.length > 0);
    for (const name of reports) {
      const report = JSON.parse(readFileSync(path.join(dir, name), "utf8"));
      const index = indexReport(report);
      const scores = new Map(report.summary.perCase.map((summary) => [summary.caseId, summary]));
      for (const group of index.cases) {
        const expected = scores.get(group.item.id);
        assert.equal(group.passed, expected.passed, name + ": " + expected.caseId);
        assert.equal(group.attempts.length, expected.attempts);
        const failures = group.attempts.filter((a) => !a.passed);
        assert.equal(failures.length, expected.attempts - expected.passed);
      }
      assert.equal(index.total, report.summary.attempts);
    }
  }
});

test("a duplicate attempt cannot be counted as a missing repetition", () => {
  const dir = path.join(evalDir, "holdout-v1");
  const filename = readdirSync(dir).find((name) => /^report-.*\.json$/.test(name));
  const report = JSON.parse(readFileSync(path.join(dir, filename), "utf8"));
  const a = report.attempts[0];
  report.attempts.find((b) => b !== a && b.caseId === a.caseId).repetition = a.repetition;
  assert.throws(() => indexReport(report), /格式不完整/);
});

test("reader rejects oversized files before reading the body and handles invalid JSON", async () => {
  const large = { size: 17 * 1024 * 1024, text: () => assert.fail("should not read this file") };
  await assert.rejects(readReport(large), /16 MiB/);
  await assert.rejects(readReport(new Blob(["<html>"])), /无法解析 JSON/);
  assert.throws(() => indexReport({ attempts: [] }), /OpsPilot CLI/);
});
