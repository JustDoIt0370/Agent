"use strict";
function isLive(run) {
  return run.windowId.startsWith("live:");
}
function liveProgress(run) {
  const service = run.windowId.slice(5);
  const next =
    run.status === "COMPLETED"
      ? "只读诊断已完成。请核对证据，再按手册由值班人员处理；OpsPilot 不会修改该服务。"
      : run.status === "FAILED" ? "调查已停止，请核对错误信息。" : "正在读取指标与日志。";
  return `<div class="panel workflow"><h3>真实服务 · ${esc(service)}</h3><p>${esc(next)}</p></div>`;
}
function runProgress(run, receipt, isCurrent, expired) {
  if (isLive(run)) return liveProgress(run);
  const complete = run.status === "COMPLETED",
    failed = run.status === "FAILED";
  const repairable = complete && !!run.diagnosis && run.diagnosis.actionKey !== "NONE";
  const handoff = run.diagnosis?.causeCode === "UNKNOWN";
  const recovered = receipt?.status === "RECOVERED";
  const recoveryFailed = ["NOT_RECOVERED", "FAILED", "INTERRUPTED"].includes(receipt?.status);
  const stages = [
    ["观察窗口", "done", isCurrent ? "已绑定当前窗口" : "历史窗口"],
    ["证据调查", complete ? "done" : failed ? "error" : "current", runLabels[run.status] || run.status],
    [
      "人工审核",
      receipt ? "done" : repairable ? (!isCurrent || expired ? "error" : "current") : complete ? "skipped" : "waiting",
      receipt
        ? "已确认动作"
        : repairable
          ? !isCurrent
            ? "窗口已失效"
            : expired
              ? "已过有效期"
              : "待审核"
          : failed ? "调查已停止" : handoff ? "请人工排查" : complete ? "无可执行修复" : "等待结论",
    ],
    [
      "恢复验证",
      recovered
        ? "done"
        : recoveryFailed
          ? "error"
          : receipt
            ? "current"
            : complete && !repairable
              ? "skipped"
              : "waiting",
      receipt
        ? repairLabels[receipt.status] || receipt.status
        : failed || handoff ? "未执行修复" : complete && !repairable ? "本次无需执行动作" : "等待修复",
    ],
  ];
  let next;
  if (!complete && !failed) next = "正在调查。可以查看已采集的证据，等待结构化结论。";
  else if (failed) next = "调查已停止。核对错误与已有证据，再按顶部选择的方式发起新的诊断。";
  else if (recovered) next = "恢复验证通过。可下载包含证据与回执的报告。";
  else if (recoveryFailed) next = "核对恢复回执和当前指标，再对当前窗口重新诊断。";
  else if (receipt) next = "修复或恢复验证正在进行，等待新的请求样本。";
  else if (handoff) next = "请人工复核已引用的指标和调用链，或下载证据包交给值班同事排查。";
  else if (!repairable) next = "本次没有可执行的白名单修复动作。可核对结论并下载报告。";
  else if (!isCurrent) next = "这是历史窗口。先对当前窗口重新诊断，再审核新的修复建议。";
  else if (expired) next = "审批有效期已过。重新诊断获取新证据后，再审核修复。";
  else next = "先核对证据，再点击“审核修复建议”，确认动作与风险。";
  return (
    '<div class="panel workflow"><h3>当前所选调查的流程</h3><ol class="workflow-stages">' +
    stages
      .map(
        ([title, state, label], i) =>
          '<li class="workflow-' +
          state +
          '"><span>' +
          (i + 1) +
          "</span><div><b>" +
          esc(title) +
          "</b><small>" +
          esc(label) +
          "</small></div></li>",
      )
      .join("") +
    "</ol><p>" +
    esc(next) +
    "</p><small>流程跟随所选调查；恢复结果以验证回执为准。</small></div>"
  );
}
const toolNames = {
  get_metrics: "请求与连接池指标",
  query_logs: "请求日志",
  get_trace: "请求调用链",
  get_recent_changes: "配置变更",
  search_runbooks: "排查手册",
  get_thread_dump: "JVM 线程快照",
  get_service_signals: "服务信号",
  get_signal_trend: "信号趋势",
  query_service_logs: "应用日志",
};
function observationSummary(e) {
  const d = e.data;
  if (e.tool === "get_service_signals") return liveSignals(d);
  if (e.tool === "query_service_logs" && Array.isArray(d.topErrors))
    return (
      '<div class="evidence-summary"><span>' + esc(d.note) + "</span>" +
      d.topErrors.map((x) => "<span>" + esc(x.count) + " 次 · " + esc(x.message.slice(0, 120)) + "</span>").join("") +
      "</div>"
    );
  if (e.tool === "get_metrics")
    return `<div class="evidence-summary">
      <span>${esc(d.samples)} 个请求</span><span>P95 ${esc(d.p95Ms)}ms</span>
      <span>错误 ${esc(d.errors)} 次</span><span>SQL ${esc(d.meanSqlMs)}ms</span>
      <span>连接等待 ${esc(d.meanPoolWaitMs)}ms</span></div>`;
  if (e.tool === "query_logs" && Array.isArray(d))
    return (
      '<div class="evidence-summary"><span>' +
      d.length +
      " 条请求日志</span><span>" +
      d.filter((x) => x.level === "ERROR").length +
      " 条 ERROR</span></div>"
    );
  if (e.tool === "get_trace" && Array.isArray(d.spans)) {
    const max = Math.max(...d.spans.map((x) => x.durationMs), 1);
    return (
      '<div class="evidence-trace">' +
      d.spans
        .map(
          (x) =>
            '<div class="span-row"><span>' +
            esc(x.name) +
            '</span><div class="span-bar"><i style="width:' +
            Math.max(1, (x.durationMs / max) * 100).toFixed(1) +
            '%"></i></div><strong>' +
            esc(x.durationMs) +
            "ms</strong></div>",
        )
        .join("") +
      "</div>"
    );
  }
  if (e.tool === "get_recent_changes" && Array.isArray(d))
    return (
      '<div class="evidence-summary">' +
      (d.length
        ? d.map((x) => "<span>" + esc(x.field) + ": " + esc(x.before) + " → " + esc(x.after) + "</span>").join("")
        : "<span>当前窗口无配置变更记录</span>") +
      "</div>"
    );
  return "";
}
function diagnosisText(summary) {
  if (summary.length <= 420) return "<p>" + esc(summary) + "</p>";
  const first = summary.split(/\n\s*\n/)[0];
  const lead = first.length <= 420 ? first : summary.slice(0, 360) + "…";
  return "<p>" + esc(lead) + "</p><details><summary>阅读全文与排查依据</summary><p>" + esc(summary) + "</p></details>";
}
function recoveryComparison(run, receipt) {
  const metricEvidence = run.evidence.find((e) => e.tool === "get_metrics" && e.data?.samples > 0);
  const before = metricEvidence?.data,
    after = receipt?.verification;
  if (!before || !after) return "";
  if (
    !["p95Ms", "errorRate", "meanSqlMs", "meanPoolWaitMs"].every(
      (k) => Number.isFinite(before[k]) && Number.isFinite(after[k]),
    )
  )
    return "";
  const fields = [
    ["请求 P95", "p95Ms", "ms"],
    ["请求错误率", "errorRate", "%"],
    ["平均 SQL 耗时", "meanSqlMs", "ms"],
    ["平均连接等待", "meanPoolWaitMs", "ms"],
  ];
  const value = (m, k) => (k === "errorRate" ? (m[k] * 100).toFixed(1) : String(m[k]));
  return (
    '<section class="panel comparison-panel"><h3>修复前后 · 观测对比</h3><p class="muted">修复前取 ' +
    esc(metricEvidence.id) +
    "（" +
    esc(before.samples) +
    " 个请求）；修复后取恢复验证窗口（" +
    esc(after.samples) +
    ' 个新请求）。不同采样时段，仅用于核对本次恢复。</p><div class="comparison-grid">' +
    fields
      .map(
        ([title, k, unit]) =>
          '<div class="comparison-item"><span>' +
          title +
          '</span><div class="comparison-values"><del>' +
          esc(value(before, k)) +
          "</del><i>→</i><strong>" +
          esc(value(after, k)) +
          "</strong></div><small>" +
          unit +
          " · 左侧修复前 / 右侧修复后</small></div>",
      )
      .join("") +
    "</div></section>"
  );
}
function renderRun(run, receipt, context) {
  const isCurrent = run.windowId === overview.service.windowId;
  const expired = Date.now() - new Date(run.createdAt).getTime() >= 20 * 60 * 1000;
  const key = JSON.stringify([run, receipt, context, isCurrent, expired]);
  if (key === signature) return;
  signature = key;
  const sameRun = $("investigation").dataset.runId === run.id;
  const onlyCited = sameRun && $("onlyCited")?.checked;
  const focusId = sameRun && $("investigation").contains(document.activeElement) ? document.activeElement.id : null;
  const expanded = new Set(
    sameRun
      ? [...$("investigation").querySelectorAll("details[data-evidence-id][open]")].map((e) => e.dataset.evidenceId)
      : [],
  );
  const d = run.diagnosis,
    eligible = isCurrent && !expired;
  const cited = new Set(d?.evidenceIds || []);
  const citedCount = run.evidence.filter((e) => cited.has(e.id)).length;
  const model =
    run.mode === "BASELINE" ? "规则基线（无模型调用）" : context?.recorded ? context.model : "历史模型配置未留档";
  $("runProgress").innerHTML = runProgress(run, receipt, isCurrent, expired);
  const handoff = d?.causeCode === "UNKNOWN";
  const title = d ? (handoff ? "转人工排查" : names[d.causeCode] || d.causeCode)
    : run.status === "FAILED" ? "调查未能完成" : "正在收集诊断证据";
  const status = runStatus(run, receipt);
  $("investigation").innerHTML = `
    ${recoveryComparison(run, receipt)}
    <div class="panel">
      <div class="result-meta">
        <span class="badge">${esc(run.mode === "MODEL" ? "模型 Agent" : "规则基线")}</span>
        <span class="badge">${esc(runLabels[run.status] || run.status)}</span>
      </div>
      <div class="result-lead"><h3>${esc(title)}</h3>
        <p>${esc(status)}</p></div>
      <p class="run-meta">${esc(model)}${context?.endpointHost ? " · " + esc(context.endpointHost) : ""}<br>
        ${esc(new Date(run.createdAt).toLocaleString())} · ${(run.durationMs / 1000).toFixed(1)}s ·
        ${
          run.inputTokens == null || run.outputTokens == null
            ? "用量未提供"
            : (run.inputTokens + run.outputTokens).toLocaleString() + " tokens"
        }</p>
      ${run.error ? '<p class="warning">' + esc(run.error) + "</p>" : ""}
      ${d ? diagnosisCard(run, receipt, eligible, isCurrent, expired) : ""}
      ${signalReview(run)}
      ${runDetails(run, context, isCurrent)}
      <details><summary>查看工具执行过程 · ${run.steps.length} 步</summary>
        ${run.steps.map(stepCard).join("")}</details>
      <div class="run-actions">
        ${isLive(run) ? "" : `<a href="/compare-runs.html?a=${encodeURIComponent(run.id)}">对比或复查本次调查</a>`}
        ${context?.sourceRunId ? `<a href="/#console?run=${encodeURIComponent(context.sourceRunId)}">查看来源调查</a>
          <a href="/compare-runs.html?a=${encodeURIComponent(context.sourceRunId)}&amp;b=${encodeURIComponent(run.id)}">与来源对比</a>` : ""}
        <a href="/handoff.html?run=${encodeURIComponent(run.id)}">值班交接记录</a>
        <a href="/api/investigations/${encodeURIComponent(run.id)}/report">下载报告</a>
        <a href="/api/investigations/${encodeURIComponent(run.id)}/bundle">下载 JSON 证据包</a>
      </div>
    </div>
    <div class="panel"><h3>证据档案 <span class="badge">${run.evidence.length} 项</span></h3>
      ${citedCount ? `<label class="evidence-filter"><input id="onlyCited" type="checkbox">
        只看结论引用（${citedCount} 项）</label>` : ""}
      ${run.evidence.map((e) => evidenceCard(run.id, e, cited.has(e.id))).join("")}
    </div>`;
  $("investigation").dataset.runId = run.id;
  const filter = $("onlyCited");
  if (filter) {
    filter.checked = Boolean(onlyCited);
    const apply = () => {
      for (const card of $("investigation").querySelectorAll('[data-cited="false"]')) card.hidden = filter.checked;
    };
    filter.onchange = apply;
    apply();
  }
  $("investigation").querySelectorAll("button[data-open-evidence]").forEach((button) => {
    button.onclick = () => {
      const details = $(button.dataset.openEvidence);
      if (!details || !$("investigation").contains(details)) return;
      details.open = true;
      details.querySelector("summary").focus();
      details.scrollIntoView({ block: "nearest" });
    };
  });
  $("investigation")
    .querySelectorAll("details[data-evidence-id]")
    .forEach((e) => {
      e.open = expanded.has(e.dataset.evidenceId);
    });
  if ($("repair")) $("repair").onclick = review;
  updateActionAvailability();
  if (focusId) $(focusId)?.focus({ preventScroll: true });
}

function runStatus(run, receipt) {
  if (receipt) return repairLabels[receipt.status] || receipt.status;
  if (run.status === "FAILED") return "请核对错误信息和已收集的证据。";
  if (!run.diagnosis) return "工具执行结果会随调查进度更新。";
  if (run.diagnosis.causeCode === "UNKNOWN") return "请人工复核异常及其原因。当前结论未提出修复动作。";
  if (isLive(run) && run.diagnosis.causeCode !== "HEALTHY") return "已找到排查方向，请值班人员核对后处理。";
  if (run.diagnosis.actionKey === "NONE") return "本次窗口满足健康条件，无需修复。";
  return "已找到排查方向，等待人工审核";
}

function citationButton(run, id) {
  const e = run.evidence.find((item) => item.id === id);
  if (!e) return `<small>${esc(id)}（档案缺失）</small>`;
  const target = esc(`record-${run.id}-${id}`);
  const tool = esc(toolNames[e.tool] || e.tool);
  return `<button type="button" id="cite-${target}" data-open-evidence="${target}" aria-controls="${target}">
    ${esc(id)} · ${tool}</button>`;
}

function diagnosisCard(run, receipt, eligible, isCurrent, expired) {
  const diagnosis = run.diagnosis;
  const book = books.find((entry) => entry.id === diagnosis.runbookId);
  const manual = book ? `<a href="${esc(RunbookBrowser.url(book.id, run.id))}">查看手册 ${esc(book.id)}</a>`
    : diagnosis.runbookId && diagnosis.runbookId !== "NONE"
      ? `<small>${isLive(run) ? "参考手册" : "历史手册"} ${esc(diagnosis.runbookId)}${isLive(run) ? "，正文见手册证据" : " 未收录"}</small>` : "";
  const label = !isCurrent ? "历史窗口已失效" : expired ? "审批已过期，请重新诊断" : "审核修复建议";
  const button =
    diagnosis.actionKey !== "NONE" && !receipt
      ? `<br><button id="repair" class="primary" data-eligible="${eligible}" ${eligible ? "" : "disabled"}>${label}</button>`
      : "";
  return `<div class="diagnosis">
    <span class="badge">证据支持度自评 ${Math.round(diagnosis.confidence * 100)}%</span>
    ${diagnosisText(diagnosis.summary)}
    <div class="evidence-citations" role="group" aria-label="结论引用的证据">
      ${[...new Set(diagnosis.evidenceIds || [])].map((id) => citationButton(run, id)).join("")}</div>
    ${manual}
    ${button}${receipt ? receiptCard(receipt) : ""}
  </div>`;
}
function receiptCard(receipt) {
  const metrics = receipt.verification;
  return `<div class="receipt"><b>${esc(repairLabels[receipt.status] || receipt.status)}</b>
    <p>${esc(receipt.message)}</p>
    ${metrics ? `<small>新样本 ${metrics.samples} · 错误 ${metrics.errors} · P95 ${metrics.p95Ms}ms</small>` : ""}
  </div>`;
}
function runDetails(run, context, isCurrent) {
  return `<details><summary>调查信息与运行配置</summary>
    <p class="muted">调查 ${esc(run.id)} · 窗口 ${esc(run.windowId)} · ${isLive(run) ? "真实服务" : isCurrent ? "当前窗口" : "历史窗口"}</p>
    <p class="muted">调查目标：${esc(run.question)}</p>
    <p><a href="#console?run=${encodeURIComponent(run.id)}">本次调查固定链接</a></p>
    ${context?.recorded ? "<pre>" + esc(JSON.stringify(context, null, 2)) + "</pre>" : "<p>历史配置未留档。</p>"}
  </details>`;
}
function stepCard(step) {
  const audit = step.audit;
  const usage = !audit
    ? "历史用量未记录"
    : step.kind !== "MODEL"
      ? "用量计入本轮模型响应"
      : `输入 ${audit.inputTokens ?? "未提供"} / 输出 ${audit.outputTokens ?? "未提供"} tokens`;
  return `<div class="step"><b>${esc(step.kind === "DIAGNOSIS" ? "诊断结论已提交" : step.title)}</b>
    <small>${audit ? `第 ${audit.round} 轮 · ` : ""}${esc(new Date(step.timestamp).toLocaleTimeString())} ·
      ${esc(step.tool)} ${esc(step.evidenceId)} · ${step.durationMs}ms · ${esc(usage)}</small>
    <p>${esc(step.detail || "")}</p>
    ${
      audit
        ? `<small>截断：${audit.truncated ? "是" : "否"} · 缓存：${audit.cacheHit ? "命中" : "未命中"} ·
      错误：${esc(audit.errorCode || "无")} · 累计工具错误 ${audit.toolErrorCount}
      ${audit.originalChars != null ? ` · 回传字符 ${audit.originalChars} → ${audit.returnedChars}` : ""}</small>`
        : ""
    }
    ${audit?.intent && step.kind !== "MODEL" ? `<p>模型行动说明：${esc(audit.intent)}</p>` : ""}
    ${step.kind === "MODEL" && !audit?.intent ? "<p>模型未提供行动说明。</p>" : ""}
    ${audit?.arguments != null ? `<details><summary>工具参数</summary><pre>${esc(audit.arguments)}</pre></details>` : ""}
  </div>`;
}
function evidenceCard(runId, evidence, cited) {
  const target = esc(`record-${runId}-${evidence.id}`);
  return `<article class="evidence-card" data-cited="${cited}"><h4>${esc(toolNames[evidence.tool] || evidence.tool)}
    ${cited ? '<span class="cited-mark">结论已引用</span>' : ""}
    <span class="badge">${esc(evidence.id)}</span></h4>${observationSummary(evidence)}
    <details id="${target}" data-evidence-id="${esc(evidence.id)}">
      <summary id="toggle-${target}">查看 ${esc(evidence.id)} 原始数据</summary>
      <pre>${esc(JSON.stringify(evidence.data, null, 2))}</pre></details></article>`;
}
