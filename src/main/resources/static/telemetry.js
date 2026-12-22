"use strict";
const stamp = (value) => new Date(value).toLocaleString();
let telemetryConfig,
  snapshotHistory = [],
  telemetryGeneration = 0,
  telemetryCapturing = false;
const telemetryStates = { COMPLETE: "采集完成", PARTIAL: "部分查询失败", FAILED: "采集失败", NO_DATA: "未返回数据" };
async function loadTelemetry() {
  const generation = ++telemetryGeneration;
  const [config, history] = await Promise.all([api("/prometheus/status"), api("/prometheus/snapshots")]);
  if (generation !== telemetryGeneration) return;
  snapshotHistory = history;
  telemetryConfig = config;
  $("telemetryStatus").innerHTML =
    "<h3>" +
    (config.configured ? "已配置 · " + esc(config.endpointHost) : "尚未配置 Prometheus") +
    "</h3><p>" +
    (config.configured
      ? "手动采集会发出一次即时查询和一次范围查询。"
      : "在项目 .env.local 中设置 PROMETHEUS_BASE_URL 后重启。认证可设置 PROMETHEUS_BEARER_TOKEN；自定义指标映射可设置 PROMETHEUS_QUERIES_FILE。") +
    '</p><p class="muted">最多 ' +
    config.limits.series +
    " 条序列，每条 " +
    config.limits.pointsPerSeries +
    " 个点；单请求最多等待 " +
    config.limits.timeoutSeconds +
    " 秒。仅支持 float vector/matrix。</p>";
  const selectedQuery = $("telemetryQuery").value;
  $("telemetryQuery").innerHTML = config.queries
    .map((q) => '<option value="' + esc(q.id) + '">' + esc(q.title) + "</option>")
    .join("");
  if (config.queries.some((q) => q.id === selectedQuery)) $("telemetryQuery").value = selectedQuery;
  $("captureTelemetry").disabled = !config.configured || telemetryCapturing;
  renderTelemetryExpression();
  const selectedId = $("telemetryHistory").value;
  $("telemetryHistory").innerHTML = history.length
    ? history
        .map(
          (s) =>
            '<option value="' +
            esc(s.id) +
            '">' +
            esc(
              stamp(s.createdAt) + " · " + s.job + " · " + s.title + " · " + (telemetryStates[s.status] || s.status),
            ) +
            "</option>",
        )
        .join("")
    : '<option value="">暂无外部快照</option>';
  if (history.some((s) => s.id === selectedId)) $("telemetryHistory").value = selectedId;
  await showSelectedSnapshot();
}
async function showSelectedSnapshot() {
  const id = $("telemetryHistory").value;
  const generation = ++telemetryGeneration;
  $("telemetrySnapshot").textContent = id ? "正在读取已存快照…" : "尚无外部观测快照。配置数据源后可以手动采集。";
  if (!id) return;
  try {
    const snapshot = await api("/prometheus/snapshots/" + encodeURIComponent(id));
    if (generation === telemetryGeneration && id === $("telemetryHistory").value) renderTelemetrySnapshot(snapshot);
  } catch (error) {
    if (generation === telemetryGeneration) $("telemetrySnapshot").textContent = error.message;
  }
}
function renderTelemetryExpression() {
  const query = telemetryConfig?.queries.find((q) => q.id === $("telemetryQuery").value);
  $("telemetryExpression").textContent = query ? "查询模板：" + query.expression + " · 单位：" + query.unit : "";
}
function seriesLabel(series) {
  const labels = Object.keys(series.labels).sort().map((name) => name + "=" + JSON.stringify(series.labels[name]));
  return "{" + labels.join(", ") + "}";
}
function rangePicker(range) {
  if (!range.series.length) return "";
  const options = range.series.map((s, i) => `<option value="${i}">${esc(seriesLabel(s))}</option>`);
  return `<label>范围序列（${options.length} 条）
    <select id="rangeSeries">${options.join("")}</select></label>
    <div id="rangeTrend" class="trend"></div>`;
}
function pointValue(point) {
  if (!point) return "无采样";
  return Number.isFinite(point.value) ? point.raw : "缺失值（" + point.raw + "）";
}
function prometheusChart(series, snapshot) {
  const points = series.points.slice().sort((a, b) => a.timestamp - b.timestamp);
  const values = points.map((p) => p.value).filter(Number.isFinite);
  const rows = points.map((p) => `<tr><td>${esc(stamp(p.timestamp * 1000))}</td><td>${esc(pointValue(p))}</td></tr>`);
  const samples = `<details><summary>查看范围采样（${points.length} 个）</summary><div class="table-scroll">
    <table><thead><tr><th>采样时间</th><th>数值（${esc(snapshot.unit)}）</th></tr></thead>
    <tbody>${rows.join("")}</tbody></table></div></details>`;
  if (!values.length) return '<p class="muted">当前序列没有有限数值。</p>' + samples;
  const minimum = Math.min(...values), maximum = Math.max(...values);
  const scale = Math.max(Math.abs(minimum), Math.abs(maximum)) || 1;
  const x = (t) => (((t - snapshot.start) / (snapshot.end - snapshot.start)) * 596 + 2).toFixed(1);
  const y = (v) => minimum === maximum ? 60 : (110 - (v / scale - minimum / scale) / (maximum / scale - minimum / scale) * 100).toFixed(1);
  const lines = [], dots = [];
  let previous;
  for (const p of points) {
    if (!Number.isFinite(p.value)) {
      previous = undefined;
      continue;
    }
    const connect = previous && p.timestamp - previous.timestamp <= snapshot.step * 1.8;
    lines.push((connect ? "L" : "M") + x(p.timestamp) + "," + y(p.value));
    const title = stamp(p.timestamp * 1000) + " · " + p.raw + " " + snapshot.unit;
    dots.push(`<circle cx="${x(p.timestamp)}" cy="${y(p.value)}" r="2"><title>${esc(title)}</title></circle>`);
    previous = p;
  }
  return `<p>最小值 ${minimum} · 最大值 ${maximum} ${esc(snapshot.unit)} · 有限采样 ${values.length}/${points.length}</p>
    <svg viewBox="0 0 600 120" role="img" aria-label="所选范围序列的指标趋势">
      <path d="${lines.join(" ")}"/>${dots.join("")}</svg>
    <p class="muted">${esc(stamp(snapshot.start * 1000))} 至 ${esc(stamp(snapshot.end * 1000))} · 缺失处断开</p>${samples}`;
}
function telemetryResult(result) {
  return (
    "<p>" +
    esc(result.status) +
    " · " +
    esc(result.message) +
    (result.truncated ? " · 结果已截断" : "") +
    "</p>" +
    result.warnings.map((w) => '<p class="warning">' + esc(w) + "</p>").join("")
  );
}
function snapshotWindow(snapshot) {
  return stamp(snapshot.start * 1000) + " — " + stamp(snapshot.end * 1000) + " · step " + snapshot.step + "s";
}
function rangeEnds(snapshot) {
  const result = new Map();
  const finalTick = snapshot.start + Math.floor((snapshot.end - snapshot.start) / snapshot.step) * snapshot.step;
  for (const series of snapshot.range.series) {
    const key = JSON.stringify(Object.keys(series.labels).sort().map((name) => [name, series.labels[name]]));
    const entry = { label: seriesLabel(series), text: "无采样", value: null };
    const point = series.points.reduce((last, p) => !last || p.timestamp > last.timestamp ? p : last, null);
    if (result.has(key)) entry.text = "标签重复，无法区分";
    else if (point) {
      entry.text = pointValue(point) + " · " + stamp(point.timestamp * 1000);
      if (Math.abs(point.timestamp - finalTick) > 0.001) entry.text += "（窗口末次采样缺失）";
      else if (Number.isFinite(point.value)) entry.value = point.value;
    }
    result.set(key, entry);
  }
  return result;
}
function compareSnapshots(reference, current) {
  const fields = ["source", "sourceHost", "job", "queryId", "expression", "unit"];
  if (fields.some((key) => reference[key] !== current[key])) {
    return '<p class="warning">快照来源、job、查询标识、表达式或单位不同，无法对比。</p>';
  }
  const left = rangeEnds(reference), right = rangeEnds(current);
  const keys = new Set([...left.keys(), ...right.keys()]);
  const header = [reference, current].map((s, i) => {
    const warnings = s.range.warnings.join(" · ");
    const cutoff = s.range.truncated ? " · 已截断" : "";
    return `<p>${i ? "所选" : "对照"}快照 · ${esc(stamp(s.createdAt))}<br>范围 ${esc(snapshotWindow(s))}
      · ${esc(s.range.status)} · ${esc(s.range.message)}${cutoff} ${esc(warnings)}</p>`;
  }).join("");
  if (!keys.size) return header + '<p>两份快照均无范围序列。</p>';
  const rows = Array.from(keys, (key) => {
    const a = left.get(key), b = right.get(key);
    let delta = "无法计算";
    if (Number.isFinite(a?.value) && Number.isFinite(b?.value)) {
      const difference = b.value - a.value;
      if (Number.isFinite(difference)) delta = (difference > 0 ? "+" : "") + Number(difference.toPrecision(8));
    }
    return `<tr><td>${esc((a || b).label)}</td><td>${esc(a?.text ?? "未返回此序列")}</td>
      <td>${esc(b?.text ?? "未返回此序列")}</td><td>${esc(delta)}</td></tr>`;
  }).join("");
  return header + `<div class="table-scroll"><table><caption>范围末次采样（${esc(current.unit)}）</caption>
    <thead><tr><th>序列标签</th><th>对照值与采样时间</th><th>所选值与采样时间</th><th>所选 − 对照</th></tr></thead>
    <tbody>${rows}</tbody></table></div>`;
}
function mountSnapshotCompare(current) {
  const box = $("snapshotCompare");
  const candidates = snapshotHistory.filter((s) => s.id !== current.id && s.job === current.job && s.sourceHost === current.sourceHost);
  box.className = "panel book";
  box.innerHTML = "<h4>对比已存快照</h4>";
  if (!candidates.length) {
    box.innerHTML += "<p>需要另一份来自同一主机、同一 job 的快照。</p>";
    return;
  }
  const options = candidates.map((s) => {
    const description = stamp(s.createdAt) + " · " + s.title + " · " + s.id.slice(0, 8);
    return `<option value="${esc(s.id)}">${esc(description)}</option>`;
  });
  box.innerHTML += `<label>对照快照 <select id="referenceSnapshot">
    <option value="">选择历史快照</option>${options.join("")}</select></label><div id="comparisonResult" aria-live="polite"></div>`;
  const picker = $("referenceSnapshot"), result = $("comparisonResult");
  let version = 0;
  picker.onchange = async () => {
    const id = picker.value, request = ++version;
    result.textContent = id ? "正在读取已存快照…" : "";
    if (!id) return;
    try {
      const reference = await api("/prometheus/snapshots/" + encodeURIComponent(id));
      if (request === version && box.isConnected) result.innerHTML = compareSnapshots(reference, current);
    } catch (error) {
      if (request === version && box.isConnected) result.textContent = error.message;
    }
  };
}
function renderTelemetrySnapshot(snapshot) {
  const instant = snapshot.instant,
    range = snapshot.range;
  $("telemetrySnapshot").innerHTML =
    '<article class="panel book"><h3>' +
    esc(snapshot.title) +
    " · " +
    esc(telemetryStates[snapshot.status] || snapshot.status) +
    "</h3><p>来源：PROMETHEUS / " +
    esc(snapshot.sourceHost) +
    " · job=" +
    esc(snapshot.job) +
    '</p><p class="muted">采集时间 ' +
    esc(stamp(snapshot.createdAt)) +
    " · 查询范围 " +
    esc(stamp(snapshot.start * 1000)) +
    " — " +
    esc(stamp(snapshot.end * 1000)) +
    " · step " +
    snapshot.step +
    "s</p><pre>" +
    esc(snapshot.expression) +
    '</pre><a href="/api/prometheus/snapshots/' +
    encodeURIComponent(snapshot.id) +
    '/export">下载外部观测快照 JSON</a><h4>即时查询 · 单位 ' +
    esc(snapshot.unit) +
    "</h4>" +
    telemetryResult(instant) +
    '<div class="table-scroll"><table><thead><tr><th>标签</th><th>时间</th><th>数值</th></tr></thead><tbody>' +
    instant.series
      .map((s) => {
        const point = s.points[0];
        return (
          "<tr><td>" +
          esc(JSON.stringify(s.labels)) +
          "</td><td>" +
          esc(point ? stamp(point.timestamp * 1000) : "无采样") +
          "</td><td>" +
          esc(pointValue(point)) +
          "</td></tr>"
        );
      })
      .join("") +
    "</tbody></table></div><h4>范围查询</h4>" +
    telemetryResult(range) +
    rangePicker(range) +
    "<details><summary>核对原始观测（含时间戳、原始数值和标签）</summary><pre>" +
    esc(JSON.stringify(snapshot, null, 2)) +
    '</pre></details></article><div id="snapshotCompare"></div>';
  mountSnapshotCompare(snapshot);
  const picker = $("rangeSeries");
  if (picker) {
    picker.onchange = () => {
      $("rangeTrend").innerHTML = prometheusChart(range.series[Number(picker.value)], snapshot);
    };
    picker.onchange();
  }
}
$("reloadTelemetry").onclick = () => action(loadTelemetry);
$("telemetryQuery").onchange = renderTelemetryExpression;
$("telemetryHistory").onchange = showSelectedSnapshot;
$("captureTelemetry").onclick = () =>
  action(async () => {
    telemetryCapturing = true;
    $("captureTelemetry").disabled = true;
    $("telemetryMessage").textContent = "正在查询外部指标，最多两次请求……";
    try {
      const snapshot = await api("/prometheus/snapshots", {
        queryId: $("telemetryQuery").value,
        job: $("telemetryJob").value,
        minutes: Number($("telemetryMinutes").value),
      });
      await loadTelemetry();
      $("telemetryHistory").value = snapshot.id;
      renderTelemetrySnapshot(snapshot);
      $("telemetryMessage").textContent =
        "已保存：" + (telemetryStates[snapshot.status] || snapshot.status) + "。采集状态不代表业务健康状态。";
    } finally {
      telemetryCapturing = false;
      $("captureTelemetry").disabled = !telemetryConfig?.configured;
    }
  });
