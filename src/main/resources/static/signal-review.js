"use strict";

const signalStates = { OK: "正常", BREACH: "越过阈值", NO_DATA: "没有数据", INFO: "仅供参考" };

function signalValue(value, unit) {
  if (value == null) return "—";
  if (unit === "0/1") return value > 0 ? "可达" : "不可达";
  if (unit === "ratio") return (value * 100).toFixed(1) + "%";
  return Number(value.toFixed(1)) + " " + unit;
}

function liveSignals(data) {
  if (!Array.isArray(data?.signals)) return "";
  const rows = data.signals.map((s) => `<tr><th scope="row">${esc(s.title)}</th>
    <td class="${s.state === "BREACH" ? "signal-hit" : ""}">${esc(signalStates[s.state] || s.state)}</td>
    <td>${esc(signalValue(s.value, s.unit))}</td><td>${esc(signalValue(s.threshold, s.unit))}</td></tr>`);
  return `<div class="signal-table live-signals" tabindex="0" role="region" aria-label="服务信号与阈值">
    <table><thead><tr><th>信号</th><th>状态</th><th>最近 2 分钟</th><th>阈值</th></tr></thead>
    <tbody>${rows.join("")}</tbody></table></div>`;
}

function signalReview(run) {
  const metric = run.evidence.find((item) => item.tool === "get_metrics");
  if (!metric) return "";
  const metrics = metric.data;
  const slo = metrics?.serviceSlo;
  if (!slo || !Number.isFinite(metrics.samples) || metrics.samples <= 0) {
    return '<p class="muted">此调查缺少有效样本或当时的 SLO，无法核对阈值。</p>';
  }
  const traces = run.evidence.filter((item) => item.tool === "get_trace" && typeof item.data?.outcome === "string");
  const rows = [
    ["SQL 查询", metrics.meanSqlMs, slo.SLOW_SQL?.meanSqlMsGte, null],
    ["获取连接", metrics.meanPoolWaitMs, slo.POOL_EXHAUSTION?.meanPoolWaitMsGte, slo.POOL_EXHAUSTION],
    ["下游 HTTP", metrics.meanDownstreamMs, slo.DOWNSTREAM_TIMEOUT?.meanDownstreamMsGte, slo.DOWNSTREAM_TIMEOUT],
  ].map(([label, value, limit, condition]) => {
    const required = condition?.traceOutcome;
    let outcome = "仅核对均值";
    if (condition !== null) {
      if (!required) outcome = "链路条件未留档";
      else {
        const observed = traces.map((item) => item.id + " " + item.data.outcome).join("、");
        outcome = "需 " + required + " · " + (observed || "尚无链路");
      }
    }
    const known = Number.isFinite(value) && Number.isFinite(limit);
    const hit = known && value >= limit;
    const reading = Number.isFinite(value) ? value + " ms" : "未记录";
    const threshold = Number.isFinite(limit) ? "≥ " + limit + " ms" : "未记录";
    return `<tr><th scope="row">${label}</th><td>${reading}</td><td>${threshold}</td>
      <td class="${hit ? "signal-hit" : ""}">${known ? (hit ? "达到阈值" : "低于阈值") : "无法比较"}</td><td>${esc(outcome)}</td></tr>`;
  });
  return `<div class="signal-review"><h4>耗时与故障阈值</h4>
    <p class="muted">${esc(metric.id)} · ${esc(slo.version)} · ${metrics.samples} 个请求。
    连接池耗尽和下游超时还需对应的调用链结果。</p>
    <div class="signal-table" tabindex="0" role="region" aria-label="本次调查的耗时阈值核对">
    <table><thead><tr><th>请求阶段</th><th>窗口均值</th><th>故障阈值</th><th>耗时核对</th><th>链路条件与证据</th></tr></thead>
    <tbody>${rows.join("")}</tbody></table></div></div>`;
}
