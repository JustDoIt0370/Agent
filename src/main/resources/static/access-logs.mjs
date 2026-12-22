import { aggregateSummary, groupEndpoints, parseAccessLog, readAccessLog, timeWindows } from "./access-log-data.mjs";

const $ = (id) => document.getElementById(id);
const example = [
  '192.0.2.1 - - [17/Nov/2026:09:00:00 +0000] "GET /api/orders/42 HTTP/1.1" 200 120 "-" "example"',
  '{"timestamp":"2026-11-17T09:01:00Z","method":"GET","path":"/api/orders/43","status":503}',
  '{"timestamp":"2026-11-17T09:06:00Z","method":"POST","path":"/checkout","status":502}',
  '{"timestamp":"2026-11-17T09:06:20Z","method":"GET","path":"/health","status":200}',
].join("\n");

function node(tag, value) {
  const element = document.createElement(tag);
  if (value !== undefined) element.textContent = String(value);
  return element;
}

function table(headers, rows) {
  const wrap = node("div");
  wrap.className = "table-scroll";
  const tab = node("table"), head = tab.createTHead().insertRow();
  for (const label of headers) head.append(node("th", label));
  const body = tab.createTBody();
  for (const values of rows) {
    const row = body.insertRow();
    for (const value of values) {
      const td = row.insertCell();
      if (value instanceof Node) td.append(value);
      else td.textContent = String(value);
    }
  }
  wrap.append(tab);
  return wrap;
}

function samples(rows) {
  return table(["时间（UTC）", "方法", "脱敏路径", "状态码"],
    rows.map((r) => [new Date(r.time).toISOString(), r.method, r.path, r.status]));
}

function choice(label, options) {
  const control = node("select"), wrapper = node("label", label);
  for (const [value, name] of options) {
    const option = node("option", name);
    option.value = value;
    control.append(option);
  }
  wrapper.append(control);
  return [wrapper, control];
}

function endpoints(records) {
  const box = node("section"), controls = node("div");
  box.className = "panel";
  const methods = Array.from(new Set(records.map((r) => r.method))).sort();
  const codes = Array.from(new Set(records.map((r) => r.status))).sort();
  const [methodLabel, method] = choice("请求方法", [["", "全部"], ...methods.map((m) => [m, m])]);
  const [codeLabel, code] = choice("状态码", [["", "全部"], ...codes.map((c) => [c, c])]);
  const [sortLabel, sort] = choice("排序", [["errors", "错误数"], ["rate", "错误率"], ["total", "请求数"]]);
  const pathLabel = node("label", "查找脱敏路径"), path = node("input");
  path.type = "search";
  pathLabel.append(path);
  controls.append(methodLabel, pathLabel, codeLabel, sortLabel);
  const result = node("div"), detail = node("div");
  box.append(node("h2", "端点排查"), controls,
    node("p", "错误数统计 4xx 和 5xx。选状态码后仅保留有该状态的端点，错误率的分母仍为端点的全部请求。"), result, detail);
  function drill(group) {
    detail.replaceChildren(node("h3", group.key), node("p", "匹配 " + group.matched + " 条，按文件顺序显示前 20 条。"),
      samples(group.samples));
  }
  function refresh() {
    const groups = groupEndpoints(records, { method: method.value, path: path.value, status: code.value, order: sort.value });
    detail.replaceChildren();
    result.replaceChildren(node("p", groups.length ? "匹配 " + groups.length + " 个端点，显示前 100 个。" : "没有匹配的端点。"));
    if (!groups.length) return;
    const rows = groups.slice(0, 100).map((g) => {
      const button = node("button", g.key);
      button.type = "button";
      button.onclick = () => { drill(g); detail.scrollIntoView({ block: "nearest" }); };
      const statuses = [...g.statuses].sort(([a], [b]) => a - b).map(([k, v]) => k + " × " + v).join(" / ");
      return [button, g.total, statuses, g.errors, (100 * g.rate).toFixed(1) + "%"];
    });
    result.append(table(["端点（点击看样本）", "总请求", "状态码分布", "错误数", "错误率"], rows));
  }
  method.onchange = code.onchange = sort.onchange = path.oninput = refresh;
  refresh();
  return box;
}

function timeline(data, sample) {
  const box = node("section"), result = node("div"), pager = node("div");
  box.className = "panel";
  const [label, width] = choice("窗口长度", [[1, "1 分钟"], [5, "5 分钟"], [60, "1 小时"]]);
  width.value = "5";
  const prev = node("button", "上一页"), next = node("button", "下一页"), position = node("span");
  const download = node("button", "下载聚合摘要 JSON");
  pager.className = "access-pager";
  pager.append(prev, position, next);
  box.append(node("h2", "请求时间分布"), label, download,
    node("p", "按 UTC 时间统计整个文件。仅列出有请求记录的窗口，端点筛选仅影响上方表格。"), result, pager);
  let windows = [], page = 0;
  function draw() {
    const pages = Math.ceil(windows.length / 25);
    prev.disabled = page === 0;
    next.disabled = page + 1 >= pages;
    pager.hidden = pages <= 1;
    position.textContent = (page + 1) + " / " + pages;
    const rows = windows.slice(page * 25, page * 25 + 25).map((w) =>
      [new Date(w.start).toISOString(), w.total, w.clientErrors, w.serverErrors]);
    result.replaceChildren(table(["窗口起点（UTC）", "总请求", "4xx", "5xx"], rows));
  }
  width.onchange = () => {
    windows = timeWindows(data.records, Number(width.value));
    page = 0;
    draw();
  };
  prev.onclick = () => { page--; draw(); };
  next.onclick = () => { page++; draw(); };
  download.onclick = () => {
    const report = aggregateSummary(data, Number(width.value), sample);
    const url = URL.createObjectURL(new Blob([JSON.stringify(report, null, 2)], { type: "application/json" }));
    const a = node("a");
    a.href = url;
    a.download = "opspilot-access-log-summary.json";
    document.body.append(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };
  width.onchange();
  return box;
}

function render(data, sample) {
  const source = sample ? "内置格式示例（人工构造）" : "本地日志";
  $("accessState").textContent = source + " · 已解析 " + data.records.length
    + " 条，跳过 " + data.skipped + " 条，空行 " + data.blanks + " 条。";
  if (!data.records.length) return;
  const panel = node("section");
  panel.className = "panel";
  panel.append(node("h2", "已解析请求"), node("p", "显示文件顺序中的前 20 条。"), samples(data.records.slice(0, 20)));
  $("accessResults").replaceChildren(endpoints(data.records), timeline(data, sample), panel);
}

let revision = 0;
async function open(read, sample) {
  const id = ++revision;
  $("accessResults").replaceChildren();
  $("accessState").textContent = "读取中…";
  try {
    const data = await read();
    if (revision === id) render(data, sample);
  } catch (error) {
    if (revision === id) $("accessState").textContent = error.message;
  }
}
$("accessFile").onchange = () => {
  const file = $("accessFile").files[0];
  $("accessFile").value = "";
  if (file) open(() => readAccessLog(file), false);
};
$("accessExample").onclick = () => open(() => parseAccessLog(example), true);
