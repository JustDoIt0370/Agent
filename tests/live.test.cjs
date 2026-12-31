const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const folder = path.join(__dirname, "../src/main/resources/static");
const source = ["signal-review.js", "run-view.js", "live-questions.js"].map((name) => fs.readFileSync(path.join(folder, name), "utf8")).join("\n");
// live.js 末尾绑定页面事件，这里只取前面的纯函数。
const live = fs.readFileSync(path.join(folder, "live.js"), "utf8").split("function qualityView")[0].replace('"use strict";', "");
const replay = fs.readFileSync(path.join(folder, "live-replay.js"), "utf8").split("let replayDrawn")[0].replace('"use strict";', "");
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
const page = vm.runInNewContext(
  source + "\n" + live + "\n" + replay + "\n({ bookResults, usageView, replaySummary, replayMatrix, liveSignals, hotspotTable, logSummary, runbookText, liveConclusion, causeName, serviceState, duration, waiting, answerText, checkTable, exchangeView, inspectionView, diagnosisCard })",
  { esc, names: { HEALTHY: "健康", SLOW_DATABASE: "数据库慢" }, books: [] },
);
const text = (html) => html.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim();

const signal = (id, state, extra = {}) => ({ id, title: id, unit: "ms", value: 1, threshold: 2, earlier: null, state, ...extra });
const snapshot = (signals, extra = {}) => ({
  signals, rising: [], hotspots: [],
  breaches: signals.filter((s) => s.state === "BREACH").map((s) => s.id),
  missing: signals.filter((s) => s.state === "NO_DATA").map((s) => s.id),
  ...extra,
});

test("异常和明显升高的信号直接可见，其余收起；没有异常时全部列出", () => {
  const data = snapshot([signal("a", "OK"), signal("b", "BREACH"), signal("c", "OK")], { rising: ["c"] });
  const [shown, folded] = page.liveSignals(data).split("<details>");
  assert.match(text(shown), /b 越界.*c 升高/);
  assert.match(text(folded), /其余 1 项信号.*a 正常/);
  assert.doesNotMatch(page.liveSignals(snapshot([signal("a", "OK")])), /<details>/);
});

test("同一来源的多项异常合并成一行，名称按文本显示", () => {
  const spot = (id, name, perSecond) => ({ signal: id, by: "接口", name, value: 1, perSecond });
  const data = snapshot([signal("errors", "BREACH"), signal("latency", "BREACH")], {
    hotspots: [spot("errors", "GET /<img>", 10), spot("latency", "GET /<img>", 10), spot("latency", "GET /b", null)],
  });
  const html = page.hotspotTable(data);
  assert.equal(html.match(/scope="row"/g).length, 2);
  assert.doesNotMatch(html, /<img>/);
  assert.match(text(html), /errors 1 ms latency 1 ms 10 次\/秒/);
  const down = snapshot([signal("up", "BREACH", { title: "实例状态（最差的一个）", unit: "0/1", value: 0 })], {
    hotspots: [{ signal: "up", by: "实例", name: "10.0.0.8:8080", value: 0, perSecond: null }],
  });
  assert.match(text(page.hotspotTable(down)), /实例 10\.0\.0\.8:8080 不可达 —$/);
  assert.equal(page.hotspotTable(snapshot([])), "");
});

test("已经停止的错误会明确说明，不当成正在发生", () => {
  const html = page.logSummary({ note: "最近 15 分钟的日志", topErrors: [
    { message: "正在发生", count: 5, recent: 5 }, { message: "<b>旧错误</b>", count: 900, recent: 0 },
  ] });
  assert.match(text(html), /最近 2 分钟 5 次.*正在发生.*最近 2 分钟没有再出现.*合计 900 次/);
  assert.doesNotMatch(html, /<b>旧错误/);
});

test("手册的标题、有序和无序列表都能正确显示", () => {
  const html = page.runbookText("说明一段。\n\n## 排查\n1. 看慢日志\n2. 看<锁>\n\n## 建议\n- 不要调大连接池");
  assert.equal(html, "<p>说明一段。</p><h4>排查</h4><ol><li>看慢日志</li><li>看&lt;锁&gt;</li></ol><h4>建议</h4><ul><li>不要调大连接池</li></ul>");
});

test("搜索手册时说明是怎么找到的，没有配置向量模型时提醒可能找不到", () => {
  const hit = { id: "TEAM-1", title: "主从<延迟>", source: "SEMANTIC", content: "刚写入的读不到。" };
  assert.match(text(page.bookResults([hit], true)), /^最相关的 1 本： 主从&lt;延迟&gt; TEAM-1 · 意思相近 刚写入的读不到。$/);
  assert.match(text(page.bookResults([], false)), /^没有找到相关的手册。没有配置向量模型，只按关键词查找/);
});

test("运行情况分开显示自己完成和由规则接手的次数，没有调用过工具时不算比例", () => {
  const row = { mode: "MODEL", runs: 20, finished: 15, takenOver: 4, failed: 1, medianMs: 12340, p95Ms: 58000, meanTokens: 15200, toolCalls: 80, toolErrors: 4, rejected: 3 };
  assert.match(text(page.usageView([row])), /模型 20 15（75%） 4 1 12\.3 秒 \/ 58\.0 秒 15,200 4（5%） 3 统计最近 100 次/);
  const rules = { ...row, mode: "BASELINE", takenOver: 0, meanTokens: 0, toolCalls: 0, toolErrors: 0 };
  assert.match(text(page.usageView([rules])), /规则 20 15（75%） — 1 12\.3 秒 \/ 58\.0 秒 — — 3/);
  assert.equal(page.usageView([]), "");
});

test("结论逐行显示并突出行首名称，模型输出不会变成标签", () => {
  const html = page.liveConclusion("数据库慢。\n主要来源：接口 GET /a\n\n<script>：x");
  assert.equal(html.match(/<p>/g).length, 3);
  assert.match(html, /<b>主要来源<\/b>：接口/);
  assert.doesNotMatch(html, /<script>/);
});

test("模型的回答只还原列表和加粗，已有的证据编号可以点开", () => {
  const html = page.answerText("排队是**次生**现象（EV-001），另见 EV-009。\n1. 看慢日志\n2. 看<锁>\n之后再复查", new Set(["EV-001"]), "r1");
  assert.match(html, /<b>次生<\/b>现象（<button[^>]*data-open-evidence="record-r1-EV-001">EV-001<\/button>），另见 EV-009/);
  assert.match(html, /<ul><li>看慢日志<\/li><li>看&lt;锁&gt;<\/li><\/ul><p>之后再复查<\/p>$/);
});

test("小数和行首的加粗不会被当成列表标记", () => {
  const show = (answer) => page.answerText(answer, new Set(), "r1");
  assert.equal(show("0.8% 的请求失败"), "<p>0.8% 的请求失败</p>");
  assert.equal(show("**结论**：数据库慢"), "<p><b>结论</b>：数据库慢</p>");
  assert.equal(show("10.0.0.8:8080 不可达"), "<p>10.0.0.8:8080 不可达</p>");
  assert.equal(show("- **先**看\n2.再看\n3、最后看\n• 完"), "<ul><li><b>先</b>看</li><li>再看</li><li>最后看</li><li>完</li></ul>");
});

test("逐项核对同时用文字说明判断结果，没有数据时不显示表格", () => {
  const html = page.checkTable([{ title: "数据库慢", verdict: "FOUND", reason: "占用 900 ms" }, { title: "下游异常", verdict: "EXCLUDED", reason: "<b>" }]);
  assert.match(text(html), /逐项核对 2 种原因.*数据库慢 成立 占用 900 ms 下游异常 已排除 &lt;b&gt;/);
  assert.equal(page.checkTable([]), "");
});

test("还没有答复、失败和已答复的问题显示不同内容", () => {
  const view = (extra) => text(page.exchangeView({ id: "r1" }, {
    question: "<为什么>", askedAt: new Date(Date.now() - 30000).toISOString(), answer: null, error: null, evidence: [], tokens: 1200, durationMs: 3400, ...extra,
  }, new Set()));
  assert.match(view({}), /^&lt;为什么&gt; 正在回答，已等 (29|30|31) 秒…$/);
  assert.match(view({ error: "模型调用失败" }), /模型调用失败$/);
  assert.match(view({ answer: "好" }), /好 .* 3\.4 秒 · 1,200 tokens$/);
  assert.match(view({ answer: "好", evidence: [{ id: "EV-005", tool: "search_runbooks", data: [] }] }), /读取了 1 项数据.*排查手册.*没有相关手册/);
});

test("巡检只列出需要关注的服务，正常的合并成一行", () => {
  const service = (name, level, ...findings) => ({ service: name, owner: "", level, findings: findings.map((text) => ({ level, text })) });
  const report = { createdAt: "2026-12-23T01:00:00Z", unconfirmed: 2, services: [service("shop", "WATCH", "内存<上涨>"), service("pay", "GOOD"), service("cart", "GOOD")] };
  const shown = text(page.inspectionView({ time: "09:00", running: false, report }, true));
  assert.match(shown, /每天 09:00 自动巡检并发到群里。 .*shop ↑ 需要关注 内存&lt;上涨&gt; 其余正常：pay、cart 过去 24 小时有 2 次诊断/);
  assert.match(text(page.inspectionView({ time: "", running: false }, false)), /没有开启定时巡检.*还没有巡检记录/);
  const fine = text(page.inspectionView({ time: "", running: true, report: { ...report, unconfirmed: 0, services: [service("pay", "GOOD")] } }, true));
  assert.match(fine, /^正在巡检，下面是上一次的结果。.*全部正常：pay$/);
});

test("真实服务没有异常时不说成健康", () => {
  const run = (windowId) => ({ windowId, diagnosis: { causeCode: "HEALTHY" } });
  assert.equal(page.causeName(run("live:shop")), "未发现异常");
  assert.equal(page.causeName(run("w1")), "健康");
});

test("服务状态优先说明最严重的情况，缺数据不算正常", () => {
  const state = (signals, extra) => page.serviceState(snapshot(signals, extra)).tone;
  const core = ["up", "error_ratio", "mean_latency_ms"].map((id) => signal(id, "OK"));
  assert.equal(state(core), "good");
  assert.equal(state(core, { rising: ["mean_latency_ms"] }), "watch");
  assert.equal(state([...core, signal("request_rate", "INFO", { value: 0 })]), "idle");
  assert.equal(state([signal("up", "OK"), signal("error_ratio", "NO_DATA")]), "idle");
  assert.match(page.serviceState(snapshot([signal("up", "BREACH"), signal("error_ratio", "BREACH")])).text, /不可达/);
});

test("持续时间按分钟和小时显示", () => {
  const at = (minutes) => new Date(Date.UTC(2026, 0, 1, 0, minutes)).toISOString();
  assert.equal(page.duration(at(0), at(0)), "不到 1 分钟");
  assert.equal(page.duration(at(0), at(59)), "59 分钟");
  assert.equal(page.duration(at(0), at(125)), "2 小时 5 分钟");
});

test("告警刚触发时说明还要等多久，时间到了或开始诊断后不再提示", () => {
  const ago = (seconds) => new Date(Date.now() - seconds * 1000).toISOString();
  // 刚触发的告警共用同一次调查，等待时间仍从较早的一条算起；其他调查的告警不影响。
  const text = (alert, created, status) => page.waiting(
    [{ runId: "a", startsAt: ago(0) }, { runId: "a", startsAt: ago(alert) }, { runId: "b", startsAt: ago(59) }],
    { id: "a", createdAt: ago(created), status },
    60,
  );
  assert.match(text(10, 5, "PENDING"), /约 (49|50) 秒后诊断/);
  assert.match(text(1, 30, "PENDING"), /约 (29|30) 秒后诊断/);
  assert.equal(text(70, 65, "PENDING"), "");
  assert.equal(text(10, 5, "RUNNING"), "");
});

test("趋势图的刻度是整齐的数，且不低于最大值", () => {
  const chart = fs.readFileSync(path.join(folder, "trend-chart.js"), "utf8");
  const niceTop = vm.runInNewContext(chart + "\nniceTop");
  for (const [value, top] of [[661, 1000], [450, 500], [1, 1], [0.06, 0.1], [0, 1], [8, 10], [2.1, 4]]) {
    assert.ok(Math.abs(niceTop(value) - top) < 1e-9, value + " -> " + niceTop(value));
  }
});

const replayed = (id, verdict, extra = {}) => ({
  caseId: id, title: id, builtin: true, expected: "SLOW_DATABASE", predicted: "SLOW_DATABASE", verdict, missing: [], summary: "", durationMs: 12, tokens: 0, ...extra,
});
const report = (id, results, extra = {}) => ({
  id, startedAt: "2026-01-02T03:04:05Z", finishedAt: "2026-01-02T03:05:05Z", mode: "BASELINE", model: "", total: 2, results, ...extra,
});

test("回放评测的概览按结果计数，没有做完时写明进度", () => {
  const model = report("r2", [replayed("a", "CORRECT", { tokens: 3000, durationMs: 4000 })], { mode: "MODEL", model: "some-model", promptVersion: "live prompt v4" });
  const rules = report("r1", [replayed("a", "CORRECT"), replayed("b", "WRONG")]);
  const state = { builtin: 2, confirmed: 1, reports: [model, rules] };
  const shown = text(page.replaySummary(state, state.reports));
  assert.match(shown, /共 3 道题：2 道录自示例服务，加上你们确认过原因的 1 次故障/);
  assert.match(shown, /some-model 提示词 v4 · .* 中途停止，完成 1 \/ 2 1 \/ 1 0 0 0 4\.0 秒 3,000/);
  assert.match(shown, /规则 .* 1 \/ 2 1 0 0 12 毫秒 —/);
  const running = { ...model, finishedAt: null };
  assert.match(text(page.replaySummary({ ...state, current: running }, [running])), /正在进行，完成 1 \/ 2/);
  assert.doesNotMatch(page.replaySummary({ builtin: 2, confirmed: 0, reports: [] }, []), /<table/);
});

test("逐题对照并排显示最近几次，判错和没有指出位置都写明", () => {
  const before = report("r1", [replayed("a", "WRONG", { predicted: "HEALTHY" }), replayed("b", "HANDED_OFF")]);
  const after = report("r2", [replayed("a", "CORRECT", { title: "<i>慢查询</i>", missing: ["/orders"] })]);
  const html = page.replayMatrix([after, before]);
  assert.doesNotMatch(html, /<i>/);
  assert.match(text(html), /慢查询.* 数据库慢 ✓ 正确 没有指出“\/orders” ✕ 错误 判成健康 b 数据库慢 — → 转人工/);
  assert.match(html, /data-report="r1" data-case="b"/);
});

test("把握度只在大模型自己给出结论时显示", () => {
  const run = {
    id: "r1", windowId: "live:order-service", mode: "MODEL", evidence: [],
    diagnosis: { causeCode: "SLOW_DATABASE", summary: "慢查询", confidence: 0.83, actionKey: "NONE", evidenceIds: [] },
  };
  assert.match(text(page.diagnosisCard(run)), /模型自评把握 83%/);
  assert.doesNotMatch(page.diagnosisCard({ ...run, mode: "BASELINE" }), /把握/);
  assert.doesNotMatch(page.diagnosisCard({ ...run, error: "大模型超时，已改用规则" }), /把握/);
});

test("实验室还没有调查时，工作台说明怎么开始，不停在加载提示", async () => {
  const refreshState = fs.readFileSync(path.join(folder, "app.js"), "utf8").match(/async function refreshState\(\) \{[\s\S]*?\n\}\n/)[0];
  const elements = {};
  const $ = (id) => (elements[id] ??= { innerHTML: "正在加载", hidden: id === "eval" });
  const metrics = { p95Ms: 0, errorRate: 0, poolActive: 0, poolCapacity: 5, samples: 0 };
  await vm.runInNewContext("let connectionHealthy = true, overview, selected;" + refreshState + "refreshState()", {
    $, books: [{}], isLive: (run) => run.windowId.startsWith("live:"),
    drawHistory() {}, renderModeInfo() {}, updateActionAvailability() {},
    api: async (url) => (url === "/overview" ? { service: { metrics } } : [{ id: "r1", windowId: "live:order-service" }]),
  });
  assert.match(elements.investigation.innerHTML, /还没有调查。选择上面的一个故障场景开始/);
});

test("同一个页面里的元素编号不重复，否则脚本会找错元素", () => {
  for (const name of fs.readdirSync(folder).filter((name) => name.endsWith(".html"))) {
    const ids = [...fs.readFileSync(path.join(folder, name), "utf8").matchAll(/\sid="([^"]+)"/g)].map((match) => match[1]);
    assert.deepEqual(ids.filter((id, index) => ids.indexOf(id) !== index), [], name);
  }
});
