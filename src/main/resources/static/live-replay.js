"use strict";
/** 值班页的“回放评测”：把录制的故障重新诊断一遍，逐题与正确原因对照。 */
const replayVerdicts = {
  CORRECT: ["✓ 正确", "good"],
  WRONG: ["✕ 错误", "bad"],
  HANDED_OFF: ["→ 转人工", "watch"],
  FAILED: ["– 没有完成", "idle"],
};
/** 并排对照的次数；再多手机上就看不清了。 */
const REPLAY_COLUMNS = 3;
const mean = (values) => (values.length ? values.reduce((sum, v) => sum + v, 0) / values.length : null);
const replayEngine = (report) => (report.mode === "MODEL" ? report.model || "模型" : "规则");
/** 同一个模型改了提示词前后的两次评测，靠版本和时间区分。 */
const replayWhen = (report) => (report.mode === "MODEL" ? report.promptVersion.replace("live prompt", "提示词") + " · " : "") +
  new Date(report.startedAt).toLocaleString();

function replayRow(report, running) {
  const count = (verdict) => report.results.filter((r) => r.verdict === verdict).length;
  const time = mean(report.results.map((r) => r.durationMs));
  const tokens = report.mode === "MODEL" ? mean(report.results.map((r) => r.tokens).filter((t) => t != null)) : null;
  const done = report.results.length;
  const progress = running ? `<br><small>正在进行，完成 ${done} / ${report.total}</small>`
    : done < report.total ? `<br><small>中途停止，完成 ${done} / ${report.total}</small>` : "";
  return `<tr><th scope="row">${esc(replayEngine(report))}<br><small>${esc(replayWhen(report))}</small>${progress}</th>
    <td>${count("CORRECT")} / ${done}</td><td>${count("WRONG")}</td><td>${count("HANDED_OFF")}</td><td>${count("FAILED")}</td>
    <td>${time == null ? "—" : time < 1000 ? Math.round(time) + " 毫秒" : (time / 1000).toFixed(1) + " 秒"}</td>
    <td>${tokens == null ? "—" : Math.round(tokens).toLocaleString()}</td></tr>`;
}

function replaySummary(state, reports) {
  const own = state.confirmed ? `，加上你们确认过原因的 ${state.confirmed} 次故障` : "";
  const intro = `<p>共 ${state.builtin + state.confirmed} 道题：${state.builtin} 道录自示例服务${own}。每确认一次实际原因，就自动多一道题。</p>
    <p class="muted">换模型、改规则或手册之后重跑，就能看出变好还是变差。只读取录制的数据，不访问线上服务，也不计入上面的诊断效果；用模型重跑会产生 API 费用。</p>`;
  if (!reports.length) return intro;
  return `${intro}<div class="table-scroll"><table class="wide"><thead><tr><th>诊断方式</th><th>正确</th><th>错误</th>
    <th>转人工</th><th>没有完成</th><th>平均耗时</th><th>平均 tokens</th></tr></thead>
    <tbody>${reports.map((r) => replayRow(r, r === state.current)).join("")}</tbody></table></div>
    <p class="muted">示例服务的题只能检查有没有退步，不代表线上的正确率；自己确认过的故障越多，结果越有参考价值。</p>`;
}

function replayCell(report, id) {
  const result = report.results.find((r) => r.caseId === id);
  if (!result) return "<td>—</td>";
  const [text, tone] = replayVerdicts[result.verdict];
  const note = result.verdict === "WRONG" ? "判成" + (names[result.predicted] || result.predicted)
    : result.missing.length ? "没有指出“" + result.missing.join("”“") + "”" : "";
  return `<td><button type="button" class="state state-${tone}" data-report="${esc(report.id)}" data-case="${esc(id)}">${text}</button>
    ${note ? `<br><small>${esc(note)}</small>` : ""}</td>`;
}

/** 一行一道题，一列一次评测，新的在左边。 */
function replayMatrix(reports) {
  const shown = reports.slice(0, REPLAY_COLUMNS);
  const cases = new Map();
  for (const r of shown.flatMap((report) => report.results)) if (!cases.has(r.caseId)) cases.set(r.caseId, r);
  const heads = shown.map((r) => `<th>${esc(replayEngine(r))}<br><small>${esc(replayWhen(r))}</small></th>`);
  const rows = [...cases.values()].map((c) => `<tr><th scope="row">${esc(c.title)}${c.builtin ? "" : "<br><small>自己确认的故障</small>"}</th>
    <td>${esc(names[c.expected] || c.expected)}</td>${shown.map((r) => replayCell(r, c.caseId)).join("")}</tr>`);
  return `<div class="table-scroll"><table class="wide"><thead><tr><th>题目</th><th>正确原因</th>${heads.join("")}</tr></thead>
    <tbody>${rows.join("")}</tbody></table></div><p class="muted">点击结果可以查看当时的结论。</p>`;
}

let replayDrawn = "";

/** 内容没有变化时不重画，定时刷新不会收起已展开的对照表和结论。 */
function drawReplay(state, modelAvailable) {
  $("replayRules").disabled = Boolean(state.current) || !(state.builtin + state.confirmed);
  $("replayModel").disabled = $("replayRules").disabled || !modelAvailable;
  $("replayModel").textContent = modelAvailable ? "用模型重跑" : "用模型重跑（未配置模型）";
  $("replayStop").hidden = !state.current;
  const drawn = JSON.stringify(state);
  if (drawn === replayDrawn) return;
  replayDrawn = drawn;
  const reports = [...(state.current ? [state.current] : []), ...state.reports];
  $("replaySummary").innerHTML = replaySummary(state, reports);
  $("replayDetails").hidden = !reports.some((r) => r.results.length);
  $("replayMatrix").innerHTML = replayMatrix(reports);
}

/** 结论原文不随列表返回，点开时再读；正在进行的评测要等它结束。 */
async function showConclusion(button) {
  const box = $("replayConclusion");
  try {
    const report = await api("/live/replay/" + encodeURIComponent(button.dataset.report));
    const result = report.results.find((r) => r.caseId === button.dataset.case);
    box.innerHTML = `<h4>${esc(result.title)} · ${esc(replayEngine(report))}</h4>
      <p><b>${esc(result.predicted ? names[result.predicted] || result.predicted : "没有给出结论")}</b></p>
      ${result.summary.split("\n").filter(Boolean).map((line) => `<p>${esc(line)}</p>`).join("")}`;
  } catch (error) {
    box.textContent = "评测结束后才能查看结论。";
  }
  box.scrollIntoView({ block: "nearest" });
}

const replay = (path, body) => action(async () => {
  await api("/live/replay" + path, body);
  // 规则一两秒就能做完，稍等一下直接看到结果。
  await new Promise((done) => setTimeout(done, 1000));
  await loadLive();
});
$("replayRules").onclick = () => replay("", { mode: "BASELINE" });
$("replayModel").onclick = () => replay("", { mode: "MODEL" });
$("replayStop").onclick = () => replay("/stop", {});
$("replayMatrix").onclick = (event) => {
  const button = event.target.closest("button[data-case]");
  if (button) showConclusion(button);
};
