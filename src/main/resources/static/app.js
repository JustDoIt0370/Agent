"use strict";
const $ = (id) => document.getElementById(id);
const esc = (value) =>
  String(value ?? "").replace(
    /[&<>"']/g,
    (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c],
  );
let overview,
  selected,
  current,
  approval,
  approvalTarget,
  books = [],
  signature = "",
  working = false,
  refreshPromise,
  connectionHealthy = false;
const runContexts = new Map();
const names = {
  HEALTHY: "健康",
  SLOW_SQL: "SQL 延迟",
  POOL_EXHAUSTION: "连接池耗尽",
  DOWNSTREAM_TIMEOUT: "下游超时",
  UNKNOWN: "转人工排查",
  INSTANCE_DOWN: "实例不可达",
  DATABASE_UNREACHABLE: "数据库连不上",
  SLOW_DATABASE: "数据库慢",
  DOWNSTREAM_FAILURE: "下游异常",
  JVM_MEMORY_PRESSURE: "JVM 内存压力",
  CPU_SATURATION: "CPU 打满",
  APPLICATION_ERROR: "应用报错",
};
const pageNames = {
  console: "诊断工作台",
  live: "服务值班",
  archive: "调查历史",
  telemetry: "外部观测",
  books: "排查手册",
  eval: "场景评测",
  reports: "评测报告",
  bundles: "证据包复盘",
  jvm: "JVM 观测",
  model: "模型接入",
};
const runLabels = { PENDING: "等待调查", RUNNING: "调查中", COMPLETED: "调查完成", FAILED: "调查失败" };
const repairLabels = {
  APPLYING: "执行修复中",
  VERIFYING: "验证恢复中",
  RECOVERED: "恢复验证通过",
  NOT_RECOVERED: "未达到恢复标准",
  INTERRUPTED: "修复流程中断",
  FAILED: "修复或验证失败",
};
async function api(path, body) {
  const readOnly = body === undefined,
    controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), readOnly ? 8000 : 50000);
  try {
    let response;
    try {
      response = await fetch(
        "/api" + path,
        readOnly
          ? { signal: controller.signal }
          : {
              method: "POST",
              headers: { "Content-Type": "application/json" },
              body: JSON.stringify(body),
              signal: controller.signal,
            },
      );
    } catch (e) {
      throw new Error(
        readOnly
          ? "无法连接本地服务，请检查服务是否运行后重试。"
          : "请求结果尚未确认，请先核对任务状态或历史记录，再决定是否重试。",
      );
    }
    let data;
    try {
      data = await response.json();
    } catch (e) {
      throw new Error(
        readOnly ? "服务响应无法读取，请稍后重试。" : "服务响应无法读取，操作可能已提交；请先核对任务状态。",
      );
    }
    if (!response.ok) {
      const error = new Error(data.error || "请求失败");
      error.status = response.status;
      throw error;
    }
    return data;
  } finally {
    clearTimeout(timeout);
  }
}
function showConnectionError(error) {
  connectionHealthy = false;
  $("connection").textContent = "本地服务连接异常";
  $("connectionRecovery").hidden = false;
  $("connectionReason").textContent = error.message;
  updateActionAvailability();
}
function view(name, updateUrl = true) {
  const [page, query = ""] = name.split("?");
  name = page;
  if (name === "console") {
    const id = new URLSearchParams(query).get("run");
    if (id && /^[A-Za-z0-9-]{1,64}$/.test(id) && id !== selected) {
      selected = id;
      signature = "";
    }
  }
  if (!Object.hasOwn(pageNames, name)) name = "console";
  // 从导航回到工作台时回到实验室的最近一次调查，不停留在真实服务的结果上。
  if (name === "console" && !query && current && current.id === selected && isLive(current)) selected = undefined;
  if (name === "console" && (current ? current.id !== selected : !selected)) {
    current = undefined;
    approval = undefined;
    signature = "";
    delete $("investigation").dataset.runId;
    $("investigation").innerHTML = '<div class="panel empty">正在加载所选调查……</div>';
    $("runProgress").textContent = "";
  }
  for (const id of Object.keys(pageNames)) $(id).hidden = id !== name;
  // 从值班页打开的调查一定属于真实服务；其余情况等调查加载后由 showRunKind 更正。
  const live = name === "live" || (name === "console" && !!selected && $("console").classList.contains("live-run"));
  showRunKind(live, name);
  const hash = "#" + name + (name === "console" && selected ? "?run=" + encodeURIComponent(selected) : "");
  if (updateUrl && location.hash !== hash) history.pushState(null, "", hash);
  if (name === "books") RunbookBrowser.render(books, query);
  if (name === "console") refresh().catch(showConnectionError);
  const loaders = { live: window.loadLive, archive: window.loadArchive, telemetry: loadTelemetry, model: loadModel, jvm: loadJvm };
  if (loaders[name]) loaders[name]().catch((e) => ($("notice").textContent = e.message));
}
/** 真实服务的诊断结果与实验室共用一个页面，但不显示故障注入、实验室指标和引擎选择。 */
function showRunKind(live, page = Object.keys(pageNames).find((id) => !$(id).hidden)) {
  $("console").classList.toggle("live-run", live);
  const result = live && page === "console";
  document.querySelector(".hero").hidden = result || !["console", "eval"].includes(page);
  document.querySelectorAll("nav [data-view]").forEach((button) => {
    const active = button.dataset.view === (result ? "live" : page);
    button.classList.toggle("active", active);
    if (active) button.setAttribute("aria-current", "page");
    else button.removeAttribute("aria-current");
  });
  const title = result ? "诊断结果" : pageNames[page];
  $("pageContext").textContent =
    (page === "telemetry" ? "Prometheus 外部观测" : live ? "真实服务" : "本地故障实验室") + " / " + title;
  document.title = title + " · OpsPilot";
}
window.addEventListener("popstate", () => view(location.hash.slice(1), false));
window.addEventListener("hashchange", () => view(location.hash.slice(1), false));
window.addEventListener("DOMContentLoaded", () => view(location.hash.slice(1), false));
async function action(fn) {
  if (working) return;
  working = true;
  $("notice").textContent = "";
  updateActionAvailability();
  try {
    await fn();
  } catch (e) {
    $("notice").textContent = e.message;
  } finally {
    working = false;
    await refresh().catch(showConnectionError);
    updateActionAvailability();
  }
}
function updateActionAvailability() {
  document
    .querySelectorAll("[data-scenario],#healthy,#diagnose,#evaluate,#confirm")
    .forEach((b) => (b.disabled = !connectionHealthy || !!overview?.busy || working));
  if ($("repair"))
    $("repair").disabled = !connectionHealthy || $("repair").dataset.eligible !== "true" || !!overview?.busy || working;
}
function mode() {
  return $("mode").value;
}
function renderModeInfo() {
  if (!overview) return;
  const option = $("mode").querySelector('option[value="MODEL"]');
  option.disabled = !overview.modelAvailable;
  option.textContent = overview.modelAvailable ? "模型 Agent · " + overview.model : "模型 Agent · 未配置密钥";
  if (!overview.modelAvailable && mode() === "MODEL") $("mode").value = "BASELINE";
  $("modelHint").textContent =
    mode() === "MODEL"
      ? "当前模型：" + overview.model + "。点击“开始诊断”或故障卡片后调用模型；切换选项不会发起调用。"
      : "当前使用规则基线，无模型调用。" +
        (overview.modelAvailable
          ? "切换到模型 Agent 可使用 " + overview.model + "。"
          : "配置模型密钥并重启后可使用模型 Agent。");
}
try {
  if (sessionStorage.getItem("opspilot.mode") === "MODEL") $("mode").value = "MODEL";
} catch (e) {}
$("mode").onchange = () => {
  try {
    sessionStorage.setItem("opspilot.mode", mode());
  } catch (e) {}
  renderModeInfo();
};
async function diagnose() {
  const r = await api("/investigations", { mode: mode(), question: $("question").value });
  selected = r.id;
  signature = "";
  view("console");
  await refresh();
  $("runProgress").scrollIntoView({ behavior: "smooth", block: "start" });
}
document.addEventListener("click", (event) => {
  const button = event.target.closest("button[data-view]");
  if (button) view(button.dataset.view);
});
document.querySelectorAll("[data-scenario]").forEach((b) =>
  b.addEventListener("click", () =>
    action(async () => {
      await api("/lab/scenario", { scenario: b.dataset.scenario });
      await diagnose();
    }),
  ),
);
$("healthy").onclick = () => action(() => api("/lab/scenario", { scenario: "HEALTHY" }));
$("diagnose").onclick = () => action(diagnose);
$("history").onchange = () => {
  selected = $("history").value;
  signature = "";
  view("console");
  refresh().catch(showConnectionError);
};
$("cancel").onclick = () => {
  approvalTarget = undefined;
  $("approval").close();
};
$("approval").addEventListener("cancel", () => {
  approvalTarget = undefined;
});
$("confirm").onclick = () =>
  action(async () => {
    const target = approvalTarget;
    if (!target) throw new Error("请重新打开修复建议，核对本次审批目标。");
    $("approval").close();
    approvalTarget = undefined;
    await api("/investigations/" + encodeURIComponent(target.runId) + "/approve", { windowId: target.windowId });
    signature = "";
  });
$("evaluate").onclick = () =>
  action(async () => {
    await api("/evaluations", { mode: mode() });
    view("eval");
  });
function review() {
  if (!current?.diagnosis) return;
  const book = books.find((b) => b.id === current.diagnosis.runbookId);
  if (!book) {
    $("notice").textContent = "排查手册尚未加载，请重试连接后再次审核。";
    return;
  }
  approvalTarget = Object.freeze({ runId: current.id, windowId: current.windowId });
  $("review").innerHTML =
    "<p>调查 " +
    esc(current.id.slice(0, 8)) +
    " · 窗口 " +
    esc(current.windowId.slice(0, 8)) +
    "</p><b>" +
    esc(book.actionLabel) +
    "</b><p>" +
    esc(book.risk) +
    '</p><p class="muted">回滚：' +
    esc(book.rollback) +
    "</p>";
  $("approval").showModal();
}
async function refreshState() {
  if (!books.length || !connectionHealthy) await loadBooks();
  overview = await api("/overview");
  const m = overview.service.metrics;
  $("connection").textContent = overview.busy || "● 本地服务在线";
  renderModeInfo();
  $("metrics").innerHTML = [
    ["请求 P95", m.p95Ms, "ms"],
    ["请求错误率", (m.errorRate * 100).toFixed(1), "%"],
    ["活跃连接", m.poolActive, "/ " + m.poolCapacity],
    ["窗口样本", m.samples, "requests"],
  ]
    .map(
      (v) =>
        '<div class="metric"><small>' + v[0] + "</small><strong>" + v[1] + "<span>" + v[2] + "</span></strong></div>",
    )
    .join("");
  connectionHealthy = true;
  $("connectionRecovery").hidden = true;
  updateActionAvailability();
  if (!$("console").hidden) {
    const runs = await api("/investigations?view=summary");
    if (!selected) selected = runs.find((r) => !isLive(r))?.id;
    drawHistory(runs);
    if (!selected) $("investigation").innerHTML =
      '<div class="panel empty">还没有调查。选择上面的一个故障场景开始，指标来自本机真实的 JDBC 和 HTTP 请求。</div>';
    if (selected) {
      const id = selected;
      try {
        const [run, receipt, context] = await Promise.all([
          api("/investigations/" + encodeURIComponent(id)),
          api("/investigations/" + encodeURIComponent(id) + "/approval"),
          loadRunContext(id),
        ]);
        if (id === selected) {
          current = run;
          approval = receipt.approval;
          if (isLive(run)) await loadLiveBooks();
          if (id !== selected) return;
          showRunKind(isLive(run));
          drawHistory(runs);
          renderRun(current, approval, context);
          if (isLive(run)) Promise.all([mountQuestions(run), mountReview(run)]).catch((error) => ($("notice").textContent = error.message));
        }
      } catch (error) {
        if (error.status !== 404) throw error;
        if (id === selected) {
          selected = undefined;
          current = undefined;
          signature = "";
          delete $("investigation").dataset.runId;
          $("investigation").textContent = "此调查不存在，请从历史记录中选择。";
          $("runProgress").textContent = "";
          if (!$("console").hidden) history.replaceState(null, "", "#console");
        }
      }
    }
  }
  if (!$("eval").hidden) {
    const reports = await api("/evaluations");
    $("regressionReports").innerHTML = reports
      .map(
        (r) =>
          '<div class="panel book"><h3>' +
          esc(r.mode) +
          " · " +
          esc(r.status) +
          " · " +
          r.passed +
          "/" +
          r.total +
          "</h3><table><thead><tr><th>场景</th><th>诊断</th><th>结果</th></tr></thead><tbody>" +
          r.cases
            .map(
              (c) =>
                "<tr><td>" +
                esc(names[c.scenario]) +
                "</td><td>" +
                esc(names[c.actual] || c.actual) +
                "</td><td>" +
                (c.passed ? "通过" : "未通过") +
                "</td></tr>",
            )
            .join("") +
          "</tbody></table>" +
          esc(r.error || "") +
          "</div>",
      )
      .join("");
  }
}
/** 历史下拉框只列同一类调查：实验室的，或真实服务的。 */
function drawHistory(runs) {
  const live = $("console").classList.contains("live-run");
  const shown = runs.filter((r) => isLive(r) === live);
  const html = shown.length
    ? shown
        .map((r) => {
          const time = new Date(r.createdAt);
          const label = [live ? serviceName(r) : "", live ? time.toLocaleString() : time.toLocaleTimeString(),
            r.diagnosis ? causeName(r) : runLabels[r.status] || r.status];
          return `<option value="${esc(r.id)}">${esc(label.filter(Boolean).join(" · "))}</option>`;
        })
        .join("")
    : "<option>尚无记录</option>";
  if ($("history").innerHTML !== html) $("history").innerHTML = html;
  if (selected) $("history").value = selected;
}
function refresh() {
  if (!refreshPromise)
    refreshPromise = refreshState().finally(() => {
      refreshPromise = undefined;
    });
  return refreshPromise;
}
async function loadRunContext(id) {
  if (!runContexts.has(id)) {
    const context = await api("/investigations/" + encodeURIComponent(id) + "/context");
    runContexts.set(id, context);
    if (runContexts.size > 100) runContexts.delete(runContexts.keys().next().value);
  }
  return runContexts.get(id);
}
async function loadBooks() {
  books = await api("/runbooks");
  if (!$("books").hidden) RunbookBrowser.render(books, location.hash.split("?")[1] || "");
}
window.addEventListener("DOMContentLoaded", () => refresh().catch(showConnectionError));
setInterval(() => {
  if (!document.hidden) refresh().catch(showConnectionError);
}, 1500);
document.addEventListener("visibilitychange", () => {
  if (!document.hidden) refresh().catch(showConnectionError);
});
$("retryConnection").onclick = async () => {
  const button = $("retryConnection");
  button.disabled = true;
  try {
    await refresh();
  } catch (error) {
    showConnectionError(error);
  } finally {
    button.disabled = false;
  }
};
updateActionAvailability();

async function loadJvm() {
  const j = await api("/jvm");
  $("jvmData").innerHTML =
    '<div class="metrics">' +
    [
      ["堆使用", (j.heapUsedBytes / 1048576).toFixed(1) + " MB"],
      ["存活线程", j.liveThreads],
      ["检测到死锁", j.deadlockedThreadIds.length],
      ["运行时间", Math.floor(j.uptimeMs / 1000) + " s"],
    ]
      .map((v) => '<div class="metric"><small>' + v[0] + "</small><strong>" + v[1] + "</strong></div>")
      .join("") +
    '</div><div class="panel"><p>' +
    esc(j.scope) +
    '</p><p class="muted">采样时间 ' +
    esc(j.collectedAt) +
    " · 线程状态 " +
    esc(JSON.stringify(j.states)) +
    " · " +
    (j.truncated ? "仅显示优先选取的 20 个线程" : "已显示全部采样线程") +
    "</p>" +
    j.threads
      .map(
        (t) =>
          "<details><summary>" +
          esc(t.name) +
          " · " +
          esc(t.state) +
          "</summary><pre>" +
          esc("等待锁：" + (t.lockName || "无") + "\n锁持有者：" + (t.lockOwner || "无") + "\n" + t.stack.join("\n")) +
          "</pre></details>",
      )
      .join("") +
    "</div>";
}
$("sampleJvm").onclick = () => action(loadJvm);

async function loadModel() {
  const m = await api("/model/status");
  const passed = m.lastCheck?.status === "PASSED";
  $("modelData").innerHTML =
    '<div class="model-cards"><article><small>实际运行模型</small><strong>' +
    esc(m.model) +
    "</strong><span>" +
    (m.configured ? "密钥已从服务端加载" : "当前实例未加载密钥") +
    '</span></article><article><small>服务端点</small><strong class="endpoint-host">' +
    esc(m.endpointHost) +
    "</strong><span>" +
    esc(m.protocol) +
    "</span></article><article><small>工具调用检测</small><strong>" +
    (passed ? "连接已验证" : m.configured ? "等待检测" : "需要配置") +
    "</strong><span>" +
    (m.lastCheck?.checkedAt ? esc(new Date(m.lastCheck.checkedAt).toLocaleString()) : "点击下方按钮执行真实检测") +
    "</span></article></div>";
  $("modelResult").textContent = m.lastCheck ? m.lastCheck.status + " · " + m.lastCheck.message : "";
}
$("checkModel").onclick = () =>
  action(async () => {
    $("checkModel").disabled = true;
    $("modelResult").textContent = "正在检测，最多等待 45 秒……";
    try {
      const r = await api("/model/check", {});
      await loadModel();
      $("modelResult").textContent =
        r.status + " · " + r.message + " · " + r.durationMs + "ms · " + r.tokens + " tokens";
    } finally {
      $("checkModel").disabled = false;
    }
  });
