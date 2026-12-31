"use strict";
const verdicts = { CORRECT: "判断正确", WRONG: "判断错误", HANDED_OFF: "已转人工" };
const bookSources = { KEYWORD: "关键词匹配", SEMANTIC: "意思相近", BOTH: "关键词和意思都匹配" };
let liveServices = [];
let liveBooks = [];
let semanticSearch = false;

/** 状态同时用图标和文字表示，不只靠颜色区分。 */
function serviceState(snapshot) {
  const signal = (id) => snapshot.signals.find((s) => s.id === id);
  if (snapshot.breaches.includes("up")) return { tone: "bad", text: "✕ 实例不可达" };
  if (snapshot.breaches.length) return { tone: "bad", text: "! " + snapshot.breaches.length + " 项异常" };
  if (signal("request_rate")?.value === 0) return { tone: "idle", text: "– 没有请求" };
  if (snapshot.missing.some((id) => ["up", "error_ratio", "mean_latency_ms"].includes(id))) {
    return { tone: "idle", text: "? 缺少关键数据" };
  }
  if (snapshot.rising.length) return { tone: "watch", text: "↑ 有明显变化" };
  return { tone: "good", text: "✓ 正常" };
}

function duration(from, to) {
  const minutes = Math.max(0, Math.round((new Date(to) - new Date(from)) / 60000));
  if (minutes < 60) return minutes < 1 ? "不到 1 分钟" : minutes + " 分钟";
  return Math.floor(minutes / 60) + " 小时 " + (minutes % 60) + " 分钟";
}

/** 告警刚触发时先等一段时间再读取数据；多条告警共用一次调查时，都从最早的一条算起。 */
function waiting(alerts, run, settleSeconds) {
  const from = Math.min(new Date(run.createdAt), ...alerts.filter((a) => a.runId === run.id).map((a) => new Date(a.startsAt)));
  const seconds = Math.ceil((from - Date.now()) / 1000) + settleSeconds;
  return run.status === "PENDING" && seconds > 0 ? "等数据更新，约 " + seconds + " 秒后诊断" : "";
}

function healthView(snapshot) {
  const state = serviceState(snapshot);
  const tiles = ["request_rate", "error_ratio", "mean_latency_ms", "instances"].map((id) => {
    const s = snapshot.signals.find((item) => item.id === id);
    const earlier = Number.isFinite(s.earlier) ? "1 小时前 " + signalValue(s.earlier, s.unit) : "1 小时前无数据";
    return `<div class="tile"><small>${esc(s.title)}</small>
      <strong class="${s.state === "BREACH" ? "signal-hit" : ""}">${esc(signalValue(s.value, s.unit))}</strong><small>${esc(earlier)}</small></div>`;
  });
  return `<p><span class="state state-${state.tone}">${esc(state.text)}</span>
    <small>${esc(new Date(snapshot.collectedAt).toLocaleTimeString())} 读取</small></p>
    <div class="tiles">${tiles.join("")}</div>
    ${hotspotTable(snapshot)}`;
}

function serviceCard(service, ready) {
  const model = overview?.modelAvailable;
  return `<article class="panel service" data-service="${esc(service.name)}">
    <h3>${esc(service.name)}</h3>
    <p class="muted">${service.owner ? "负责人 " + esc(service.owner) + " · " : ""}${service.logs ? "已接入日志" : "未接入日志"}</p>
    <div data-health aria-live="polite">${ready ? "正在读取信号…" : ""}</div>
    <div class="actions">
      <button class="primary" data-live-run="${esc(service.name)}" data-live-mode="BASELINE" ${ready ? "" : "disabled"}>规则诊断</button>
      <button data-live-run="${esc(service.name)}" data-live-mode="MODEL" ${ready && model ? "" : "disabled"}>模型诊断${model ? "" : "（未配置模型）"}</button>
    </div>
    <details data-signals><summary>全部信号和趋势</summary><div></div></details>
  </article>`;
}

/** 只在服务清单变化时重建卡片，定时刷新只更新状态，不会收起已展开的内容。 */
function drawServices(status, ready) {
  const key = JSON.stringify([status.services, ready, overview?.modelAvailable]);
  if ($("liveServices").dataset.key === key) return;
  $("liveServices").dataset.key = key;
  $("liveServices").innerHTML = status.services.length
    ? status.services.map((s) => serviceCard(s, ready)).join("")
    : '<div class="panel empty">还没有接入服务。复制 live-services.example.yml 为 live-services.yml，填写后重启。</div>';
}

async function drawHealth(service) {
  const card = $("liveServices").querySelector(`[data-service="${CSS.escape(service.name)}"]`);
  try {
    const snapshot = await api("/live/services/" + encodeURIComponent(service.name) + "/signals");
    card.querySelector("[data-health]").innerHTML = healthView(snapshot);
    const details = card.querySelector("[data-signals]");
    if (details.open) drawSignals(details, service, snapshot);
  } catch (error) {
    card.querySelector("[data-health]").innerHTML = `<p><span class="state state-idle">? 读取失败</span></p><p>${esc(error.message)}</p>`;
  }
}

function drawSignals(details, service, snapshot) {
  const body = details.querySelector("div");
  if (!body.firstChild) body.innerHTML = '<div data-table></div><div data-trend class="muted">点击信号名称查看趋势。</div>';
  body.querySelector("[data-table]").innerHTML = signalTable(snapshot.signals, new Set(snapshot.rising), true);
  body.onclick = async (event) => {
    const button = event.target.closest("button[data-trend-of]");
    if (!button) return;
    const id = button.dataset.trendOf, minutes = Number(button.dataset.minutes || 30);
    const target = body.querySelector("[data-trend]");
    try {
      const path = "/live/services/" + encodeURIComponent(service.name) + "/trend?minutes=" + minutes + "&signal=" + encodeURIComponent(id);
      const trend = await api(path);
      const ranges = document.createElement("div");
      ranges.className = "ranges";
      ranges.innerHTML = [15, 30, 60].map((m) =>
        `<button type="button" data-trend-of="${esc(id)}" data-minutes="${m}" aria-pressed="${m === minutes}">${m} 分钟</button>`).join("");
      target.replaceChildren(ranges, trendChart(trend, snapshot.signals.find((s) => s.id === id)?.threshold, target.clientWidth));
      if (button.dataset.minutes) ranges.querySelector("[aria-pressed=true]").focus();
    } catch (error) {
      target.textContent = error.message;
    }
  };
}

/** Alertmanager 会定期重复通知；一天没有消息，多半是恢复通知在本服务停机时错过了。 */
function incidentState(item) {
  if (item.status !== "FIRING") return { tone: "good", text: "✓ 已恢复", until: item.resolvedAt || item.lastSeenAt };
  if (Date.now() - new Date(item.lastSeenAt) > 24 * 3600 * 1000) return { tone: "idle", text: "? 超过一天没有更新", until: item.lastSeenAt };
  return { tone: "bad", text: "! 告警中", until: Date.now() };
}

function incidentRow(item, alerts, runs, settleSeconds) {
  const run = runs.find((r) => r.id === item.runId);
  const result = run?.diagnosis ? causeName(run) : run ? waiting(alerts, run, settleSeconds) || runLabels[run.status] || run.status : "查看调查";
  const state = incidentState(item);
  return `<tr><td>${esc(new Date(item.startsAt).toLocaleString())}</td><td>${esc(item.service)}</td>
    <td><b>${esc(item.alertName)}</b>${item.severity ? " · " + esc(item.severity) : ""}<br><small>${esc(item.summary)}</small></td>
    <td><span class="state state-${state.tone}">${esc(state.text)}</span><br><small>${esc(duration(item.startsAt, state.until))}</small></td>
    <td>${item.runId ? `<a href="#console?run=${encodeURIComponent(item.runId)}">${esc(result)}</a>` : "尚未诊断"}</td></tr>`;
}

const inspectionLevels = {
  BAD: ["! 正在异常", "bad"],
  WATCH: ["↑ 需要关注", "watch"],
  NO_DATA: ["? 没有数据", "idle"],
};

/** 正常的服务合并成一行，只列出需要关注的。 */
function inspectionView(state, notified) {
  const plan = state.time
    ? `每天 ${esc(state.time)} 自动巡检${notified ? "并发到群里" : "；配置群通知后会发到群里"}。`
    : "没有开启定时巡检，在 live-services.yml 中设置 inspection-time 后每天自动执行。";
  const report = state.report;
  if (!report) return `<p>${plan}${state.running ? "正在巡检…" : "还没有巡检记录，可以先点“立即巡检”。"}</p>`;
  const rows = report.services.filter((s) => s.level !== "GOOD").map((s) => {
    const [text, tone] = inspectionLevels[s.level];
    return `<tr><th scope="row">${esc(s.service)}${s.owner ? `<br><small>${esc(s.owner)}</small>` : ""}</th>
      <td><span class="state state-${tone}">${text}</span></td>
      <td>${s.findings.map((f) => `<p>${esc(f.text)}</p>`).join("")}</td></tr>`;
  });
  const good = report.services.filter((s) => s.level === "GOOD").map((s) => s.service);
  const time = esc(new Date(report.createdAt).toLocaleString());
  return `<p class="muted">${state.running ? "正在巡检，下面是上一次的结果。" : ""}${time} 完成，对比最近 24 小时和前一天的数据。${plan}</p>
    ${rows.length ? `<div class="table-scroll"><table class="wide findings-table"><thead><tr><th>服务</th><th>状态</th><th>发现</th></tr></thead>
      <tbody>${rows.join("")}</tbody></table></div>` : ""}
    ${good.length ? `<p>${rows.length ? "其余正常：" : "全部正常："}${good.map(esc).join("、")}</p>` : ""}
    ${report.unconfirmed ? `<p>过去 24 小时有 ${report.unconfirmed} 次诊断还没有确认实际原因。</p>` : ""}`;
}

function bookList(books) {
  return books.map((b) => `<details><summary>${esc(b.title)}
    <small>${esc(b.id)}${b.source ? " · " + bookSources[b.source] : ""}</small></summary>${runbookText(b.body ?? b.content)}</details>`).join("");
}

/** 只用关键词时换一种说法就可能找不到，要让人知道是没有配置，而不是没有手册。 */
function bookResults(hits, semantic) {
  const note = semantic ? "" : "没有配置向量模型，只按关键词查找，换一种说法可能找不到。";
  return `<p class="muted">${hits.length ? "最相关的 " + hits.length + " 本：" : "没有找到相关的手册。"}${note}</p>${bookList(hits)}`;
}

/** 正确率要等人确认之后才有，这些数字当场就有。 */
function usageView(rows) {
  if (!rows.length) return "";
  const share = (count, total) => (total ? count + "（" + Math.round((count / total) * 100) + "%）" : "—");
  const seconds = (ms) => (ms / 1000).toFixed(1) + " 秒";
  const cells = rows.map((r) => `<tr><th scope="row">${r.mode === "MODEL" ? "模型" : "规则"}</th><td>${r.runs}</td>
    <td>${share(r.finished, r.runs)}</td><td>${r.mode === "MODEL" ? r.takenOver : "—"}</td><td>${r.failed}</td>
    <td>${seconds(r.medianMs)} / ${seconds(r.p95Ms)}</td><td>${r.meanTokens ? r.meanTokens.toLocaleString() : "—"}</td>
    <td>${share(r.toolErrors, r.toolCalls)}</td><td>${r.rejected}</td></tr>`);
  return `<h4>运行情况</h4><div class="table-scroll"><table class="wide"><thead><tr><th>诊断方式</th><th>诊断次数</th><th>自己完成</th><th>由规则接手</th><th>没有结论</th>
    <th>耗时中位数 / P95</th><th>平均 tokens</th><th>工具出错</th><th>结论被退回</th></tr></thead><tbody>${cells.join("")}</tbody></table></div>
    <p class="muted">统计最近 100 次调查。由规则接手变多，先看模型是不是变慢或报错；工具出错变多，先看工具的参数说明；结论被退回变多，先看提示词。</p>`;
}

function qualityView(rows) {
  if (!rows.length) return "<p>还没有确认记录。打开一次诊断，填写实际原因后，这里会按诊断方式统计判断正确率。</p>";
  const cells = rows.map((r) => `<tr><th scope="row">${r.mode === "MODEL" ? "模型" : "规则"}</th><td>${r.reviewed}</td>
    <td>${r.correct}</td><td>${r.wrong}</td><td>${r.handedOff}</td>
    <td>${r.accuracy == null ? "—" : (r.accuracy * 100).toFixed(0) + "%"}</td>
    <td>${(r.meanDurationMs / 1000).toFixed(1)} 秒</td><td>${r.meanTokens == null ? "—" : r.meanTokens.toLocaleString()}</td></tr>`);
  const few = rows.some((r) => r.reviewed < 20) ? "确认记录少于 20 条时，正确率波动很大，仅供参考。" : "";
  return `<div class="table-scroll"><table class="wide"><thead><tr><th>诊断方式</th><th>已确认</th><th>判断正确</th><th>判断错误</th><th>转人工</th>
    <th>正确率</th><th>平均耗时</th><th>平均 tokens</th></tr></thead><tbody>${cells.join("")}</tbody></table></div>
    <p class="muted">以值班人员填写的实际原因为准，统计最近 100 条；转人工不计入正确率。${few}</p>`;
}

function statusLine(status) {
  const notice = status.notification;
  return [
    status.prometheusConfigured ? "" : "尚未配置 PROMETHEUS_BASE_URL，无法读取信号。",
    status.webhookEnabled
      ? "收到告警后自动进行" + (status.alertMode === "MODEL" ? "模型" : "规则") + "诊断。"
      : "告警入口未启用，设置 ALERT_WEBHOOK_TOKEN 后可接收 Alertmanager 通知。",
    notice.enabled
      ? "结论推送到" + notice.channel + (notice.last ? (notice.last.ok ? "，上次发送成功。" : "，上次发送失败：" + notice.last.message) : "。")
      : "未配置群通知。",
  ].join("");
}

async function loadLive() {
  // 是否配置了模型决定按钮状态；先取到它，避免卡片随后重建、收起已展开的内容。
  if (!overview) await refresh();
  const [status, incidents, runs, quality, inspection, replays, usage] = await Promise.all([
    api("/live/status"), api("/live/incidents"), api("/investigations?view=summary"), api("/live/quality"), api("/live/inspection"),
    api("/live/replay"), api("/live/usage"), loadLiveBooks(),
  ]);
  const ready = status.prometheusConfigured && status.services.length > 0;
  liveServices = status.services;
  semanticSearch = status.semanticSearch;
  $("liveStatus").textContent = statusLine(status);
  $("testNotification").hidden = !status.notification.enabled;
  $("liveMcp").hidden = !status.mcpEnabled;
  $("mcpCommand").textContent = "claude mcp add --transport http opspilot " + location.origin + "/mcp";
  drawServices(status, ready);
  $("liveIncidents").innerHTML = incidents.length
    ? `<div class="panel table-scroll"><table class="wide"><thead><tr><th>开始时间</th><th>服务</th><th>告警</th><th>状态</th><th>诊断结论</th></tr></thead>
        <tbody>${incidents.map((i) => incidentRow(i, incidents, runs, status.settleSeconds)).join("")}</tbody></table></div>`
    : '<div class="panel empty">暂无告警。</div>';
  $("liveInspection").innerHTML = inspectionView(inspection, status.notification.enabled);
  $("startInspection").disabled = !ready || inspection.running;
  $("liveQuality").innerHTML = usageView(usage) + "<h4>判断正确率</h4>" + qualityView(quality);
  drawReplay(replays, overview?.modelAvailable);
  if (ready) await Promise.all(status.services.map(drawHealth));
}
window.loadLive = loadLive;

/** 手册在启动时加载，运行中不会变化，读一次即可。 */
async function loadLiveBooks() {
  if (liveBooks.length) return;
  liveBooks = await api("/live/runbooks");
  $("liveBookCount").textContent = "全部 " + liveBooks.length + " 本手册";
  $("liveBooks").innerHTML = bookList(liveBooks);
}

async function startLive(service, mode) {
  const run = await api("/live/investigations", { service, mode, question: "检查该服务当前是否异常，并给出排查方向。" });
  view("console?run=" + run.id);
}

/** 每次调查只创建一次表单，页面定时刷新不会清掉正在填写的内容。 */
async function mountReview(run) {
  const box = $("liveReview");
  if (!box || !run.diagnosis || box.dataset.run === run.id) return;
  const saved = (await loadOnce(box, run, "/live/investigations/" + encodeURIComponent(run.id) + "/review")).review;
  const faults = [
    "INSTANCE_DOWN", "DATABASE_UNREACHABLE", "SLOW_DATABASE", "POOL_EXHAUSTION", "DOWNSTREAM_FAILURE",
    "JVM_MEMORY_PRESSURE", "CPU_SATURATION", "APPLICATION_ERROR",
  ];
  const options = [["", "请选择"], ...faults.map((code) => [code, names[code]]), ["HEALTHY", "没有故障（误报）"], ["OTHER", "其他原因"]];
  box.innerHTML = `<form class="panel review"><h3>处理完成后，确认实际原因</h3>
    <p class="muted">确认后计入判断正确率，并在以后同类故障的诊断中作为参考。</p>
    <label>实际原因<select name="cause" required>${options.map(([value, text]) => `<option value="${value}">${esc(text)}</option>`).join("")}</select></label>
    <label>原因和处理方式<textarea name="resolution" rows="3" maxlength="1000" required placeholder="例如：orders 表缺少索引，已加索引并回滚了昨天的版本"></textarea></label>
    <button class="primary">保存确认</button><p role="status"></p></form>`;
  const form = box.firstChild, state = form.querySelector("[role=status]");
  const show = (r) => (state.textContent = verdicts[r.verdict] + " · " + new Date(r.reviewedAt).toLocaleString() + " 保存");
  if (saved) {
    form.cause.value = saved.actual;
    form.resolution.value = saved.resolution;
    show(saved);
  }
  form.onsubmit = async (event) => {
    event.preventDefault();
    state.textContent = "正在保存…";
    try {
      show(await api("/live/investigations/" + encodeURIComponent(run.id) + "/review", {
        actualCause: form.cause.value, resolution: form.resolution.value,
      }));
    } catch (error) {
      state.textContent = error.message;
    }
  };
}

$("reloadLive").onclick = () => loadLive().catch((e) => ($("notice").textContent = e.message));
$("liveBookSearch").onsubmit = async (event) => {
  event.preventDefault();
  try {
    const hits = await api("/live/runbooks/search?q=" + encodeURIComponent($("liveBookQuery").value));
    $("liveBookResults").innerHTML = bookResults(hits, semanticSearch);
  } catch (error) {
    $("liveBookResults").textContent = error.message;
  }
};
$("startInspection").onclick = () =>
  action(async () => {
    await api("/live/inspection", {});
    await loadLive();
  });
$("testNotification").onclick = () =>
  action(async () => {
    const result = await api("/live/notifications/test", {});
    $("notice").textContent = result.ok ? "测试消息已发送，请到群里查看。" : "测试消息发送失败：" + result.message;
  });
document.addEventListener("click", (event) => {
  const button = event.target.closest("button[data-live-run]");
  if (button) action(() => startLive(button.dataset.liveRun, button.dataset.liveMode));
});
$("liveServices").addEventListener("toggle", (event) => {
  const card = event.target.closest("[data-service]");
  if (event.target.open && card) drawHealth(liveServices.find((s) => s.name === card.dataset.service));
}, true);
setInterval(() => {
  if (!document.hidden && !$("live").hidden) loadLive().catch(() => {});
}, 5000);
