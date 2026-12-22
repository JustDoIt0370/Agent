"use strict";
const incidentStates = { FIRING: "告警中", RESOLVED: "已恢复" };

function serviceCard(service, ready) {
  return `<div class="panel book"><h3>${esc(service.name)}</h3>
    <p class="muted">job=${esc(service.job)}${service.owner ? " · 负责人 " + esc(service.owner) : ""} ·
      ${service.logs ? "已接入日志" : "未接入日志"}</p>
    <div class="actions">
      <button class="primary" data-live-run="${esc(service.name)}" data-live-mode="BASELINE" ${ready ? "" : "disabled"}>规则诊断</button>
      <button data-live-run="${esc(service.name)}" data-live-mode="MODEL" ${ready && overview?.modelAvailable ? "" : "disabled"}>
        模型诊断${overview?.modelAvailable ? "" : "（未配置模型）"}</button>
    </div></div>`;
}

function incidentRow(item) {
  const run = item.runId
    ? `<a href="#console?run=${encodeURIComponent(item.runId)}">查看调查</a>`
    : "尚未调查";
  return `<tr><td>${esc(new Date(item.startsAt).toLocaleString())}</td><td>${esc(item.service)}</td>
    <td><b>${esc(item.alertName)}</b>${item.severity ? " · " + esc(item.severity) : ""}<br><small>${esc(item.summary)}</small></td>
    <td>${esc(incidentStates[item.status] || item.status)}</td><td>${esc(item.notifications)}</td><td>${run}</td></tr>`;
}

async function loadLive() {
  const [status, incidents] = await Promise.all([api("/live/status"), api("/live/incidents")]);
  const ready = status.prometheusConfigured && status.services.length > 0;
  $("liveStatus").innerHTML = [
    status.prometheusConfigured ? "Prometheus 已配置" : "尚未配置 PROMETHEUS_BASE_URL",
    status.webhookEnabled
      ? `告警入口已启用，自动诊断方式：${status.alertMode === "MODEL" ? "模型" : "规则"}，同一批告警与抖动告警在 ${status.cooldownMinutes} 分钟内共用一次调查`
      : "告警入口未启用，设置 ALERT_WEBHOOK_TOKEN 后可接收 Alertmanager 通知",
  ].map((text) => `<p>${esc(text)}</p>`).join("");
  $("liveServices").innerHTML = status.services.length
    ? status.services.map((s) => serviceCard(s, ready)).join("")
    : '<div class="panel empty">还没有接入服务。复制 live-services.example.yml 为 live-services.yml，填写后重启。</div>';
  $("liveIncidents").innerHTML = incidents.length
    ? `<div class="panel"><table><thead><tr><th>开始时间</th><th>服务</th><th>告警</th><th>状态</th><th>通知次数</th><th>调查</th></tr></thead>
        <tbody>${incidents.map(incidentRow).join("")}</tbody></table></div>`
    : '<div class="panel empty">暂无告警。</div>';
}
window.loadLive = loadLive;

$("reloadLive").onclick = () => loadLive().catch((e) => ($("notice").textContent = e.message));
$("liveServices").addEventListener("click", (event) => {
  const button = event.target.closest("button[data-live-run]");
  if (!button) return;
  action(async () => {
    const run = await api("/live/investigations", {
      service: button.dataset.liveRun,
      mode: button.dataset.liveMode,
      question: "检查该服务当前是否异常，并给出排查方向。",
    });
    view("console?run=" + run.id);
  });
});
setInterval(() => {
  if (!document.hidden && !$("live").hidden) loadLive().catch(() => {});
}, 5000);
