"use strict";
/** 诊断结果页的“核对与追问”：逐项核对由程序计算，追问由模型回答。 */
const checkStates = {
  FOUND: ["成立", "bad"],
  SUSPECT: ["可疑", "watch"],
  SECONDARY: ["次生现象", "idle"],
  EXCLUDED: ["已排除", "good"],
  NO_DATA: ["没有数据", "idle"],
};

function checkTable(checks) {
  if (!checks.length) return "";
  const rows = checks.map((c) => {
    const [text, tone] = checkStates[c.verdict];
    return `<tr><th scope="row">${esc(c.title)}</th><td><span class="state state-${tone}">${text}</span></td><td>${esc(c.reason)}</td></tr>`;
  });
  return `<details><summary>为什么是这个结论：逐项核对 ${checks.length} 种原因</summary>
    <table class="checks"><thead><tr><th>原因</th><th>判断</th><th>依据</th></tr></thead>
    <tbody>${rows.join("")}</tbody></table></details>`;
}

/** 点一下就能问的常见问题，随结论变化。 */
function suggestedQuestions(cause) {
  if (cause === "HEALTHY") return ["有没有正在变差的苗头？", "最近一小时有什么变化？"];
  const why = cause === "UNKNOWN" ? "还缺什么数据才能判断？" : "为什么是这个原因，而不是别的？";
  return [why, "现在恢复了吗？", "应该先做哪一步？", "写一段发给团队的故障说明"];
}

/** 行首的列表标记。“0.8%”的数字和“**结论**”的星号不是标记。 */
const listMark = /^(?:[-*]\s+|•\s*|\d+(?:[.)](?!\d)|、)\s*)(.+)$/;

/** 模型的回答按纯文本处理，只还原列表和加粗；known 中的证据编号可以点开。 */
function answerText(text, known, runId) {
  const inline = (line) => esc(line)
    .replace(/\*\*([^*]+)\*\*/g, "<b>$1</b>")
    .replace(/EV-\d{3,}/g, (id) => known.has(id)
      ? `<button type="button" class="text-button inline" data-open-evidence="${esc(`record-${runId}-${id}`)}">${id}</button>` : id);
  const parts = [];
  for (const line of text.split("\n").map((l) => l.trim()).filter(Boolean)) {
    const item = line.match(listMark);
    if (!item) parts.push(`<p>${inline(line.replace(/^#+\s*/, ""))}</p>`);
    else if (parts.at(-1)?.endsWith("</ul>")) parts.push(parts.pop().replace(/<\/ul>$/, `<li>${inline(item[1])}</li></ul>`));
    else parts.push(`<ul><li>${inline(item[1])}</li></ul>`);
  }
  return parts.join("");
}

function exchangeView(run, item, known) {
  const seconds = Math.round((Date.now() - new Date(item.askedAt)) / 1000);
  const body = item.answer ? answerText(item.answer, known, run.id)
    : item.error ? `<p class="warning">${esc(item.error)}</p>`
    : `<p class="muted">正在回答，已等 ${seconds} 秒…</p>`;
  const facts = item.answer
    ? `<small>${esc(new Date(item.askedAt).toLocaleString())} · ${(item.durationMs / 1000).toFixed(1)} 秒 ·
      ${item.tokens == null ? "用量未提供" : item.tokens.toLocaleString() + " tokens"}</small>` : "";
  const evidence = item.evidence.length
    ? `<details data-extra><summary>回答时读取了 ${item.evidence.length} 项数据</summary>
      ${item.evidence.map((e) => evidenceCard(run.id, e, false)).join("")}</details>` : "";
  return `<li><b>${esc(item.question)}</b><div class="answer">${body}${facts}${evidence}</div></li>`;
}

/** 读取失败时允许下次刷新重新创建。 */
async function loadOnce(box, run, path) {
  box.dataset.run = run.id;
  try {
    return await api(path);
  } catch (error) {
    delete box.dataset.run;
    throw error;
  }
}

/** 每次调查只创建一次，页面定时刷新不会清掉正在输入的问题。 */
async function mountQuestions(run) {
  const box = $("liveQuestions");
  if (!box || !run.diagnosis || box.dataset.run === run.id) return;
  const path = "/live/investigations/" + encodeURIComponent(run.id) + "/questions";
  const data = await loadOnce(box, run, path);
  const chips = suggestedQuestions(run.diagnosis.causeCode).map((q) => `<button type="button" data-ask>${esc(q)}</button>`).join("");
  box.innerHTML = `<div class="panel questions"><h3>核对与追问</h3>${checkTable(data.checks)}
    ${data.available
      ? `<ol aria-live="polite"></ol><div class="suggestions">${chips}</div>
        <form><label>继续追问<input name="question" maxlength="500" required autocomplete="off"
          placeholder="例如：为什么不是连接池的问题？"></label><button class="primary">提问</button></form>
        <p class="muted" role="status">由模型根据本次证据回答，需要时会再读取指标和日志；回答可能有误，请核对依据。</p>`
      : '<p class="muted">配置模型（AGENT_API_KEY）后，可以在这里就这次诊断继续提问。</p>'}</div>`;
  if (!data.available) return;
  const list = box.querySelector("ol"), form = box.querySelector("form"), state = box.querySelector("[role=status]");
  const show = (exchanges) => {
    const extra = exchanges.flatMap((e) => e.evidence);
    const known = new Set([...run.evidence, ...extra].map((e) => e.id));
    const opened = new Set([...list.querySelectorAll("details[open]")].map((d) => d.dataset.key));
    list.innerHTML = exchanges.map((e) => exchangeView(run, e, known)).join("");
    list.querySelectorAll("details").forEach((details, index) => {
      details.dataset.key = index;
      if (opened.has(String(index))) details.open = true;
    });
    for (const trend of list.querySelectorAll("[data-trend-evidence]")) {
      // 收起时没有宽度，展开后再画。
      trend.closest("details").addEventListener("toggle", () => drawTrend(trend, { evidence: [...run.evidence, ...extra] }));
    }
    const waiting = exchanges.some((e) => !e.answer && !e.error);
    for (const control of box.querySelectorAll("form button, [data-ask]")) control.disabled = waiting;
    if (waiting) setTimeout(poll, 2000);
  };
  const poll = async () => {
    if (!box.isConnected) return;
    try {
      show((await api(path)).exchanges);
    } catch (error) {
      state.textContent = error.message;
      setTimeout(poll, 5000);
    }
  };
  const ask = async (question) => {
    try {
      show(await api(path, { question }));
      form.reset();
    } catch (error) {
      state.textContent = error.message;
    }
  };
  form.onsubmit = (event) => {
    event.preventDefault();
    ask(form.question.value);
  };
  box.onclick = (event) => {
    const button = event.target.closest("button");
    if (button?.hasAttribute("data-ask")) ask(button.textContent);
    else if (button?.dataset.openEvidence) openEvidence(button.dataset.openEvidence);
  };
  show(data.exchanges);
}
