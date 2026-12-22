"use strict";

(() => {
  const examples = [
    ["打开原版样例", "report-2026-11-07T04-04-51.926760Z-ffd17ae9.json"],
    ["打开隐藏变更样例", "report-2026-11-07T12-06-31.549467Z-92f01158.json"],
  ];
  const maxBytes = 16 * 1024 * 1024;

  function indexReport(report) {
    function requireField(valid) {
      if (!valid) throw new Error("格式不完整，请选择 OpsPilot CLI 生成的 report-*.json。");
    }
    requireField(report?.schemaVersion === 1 && Number.isInteger(report.repetitions) && report.repetitions >= 1);
    requireField(Array.isArray(report.cases) && report.cases.length > 0);
    requireField(Array.isArray(report.attempts) && report.attempts.length > 0);
    requireField(report.hideFaultChanges === undefined || typeof report.hideFaultChanges === "boolean");
    const groups = new Map();
    for (const item of report.cases) {
      requireField(typeof item?.id === "string" && !groups.has(item.id));
      requireField(typeof item.expectedCause === "string" && typeof item.expectedAction === "string");
      groups.set(item.id, { item, attempts: [], repetitions: new Set(), passed: 0 });
    }
    let passed = 0;
    for (const attempt of report.attempts) {
      const group = groups.get(attempt?.caseId);
      requireField(group && typeof attempt.passed === "boolean");
      requireField(Number.isInteger(attempt.repetition) && attempt.repetition >= 1 && attempt.repetition <= report.repetitions);
      requireField(!group.repetitions.has(attempt.repetition));
      const run = attempt.investigation;
      requireField(typeof run?.status === "string" && Array.isArray(run.evidence));
      requireField(run.evidence.every((entry) => typeof entry?.id === "string" && typeof entry.tool === "string"));
      requireField(run.diagnosis == null || Array.isArray(run.diagnosis.evidenceIds));
      group.repetitions.add(attempt.repetition);
      group.attempts.push(attempt);
      if (attempt.passed) {
        group.passed++;
        passed++;
      }
    }
    const cases = Array.from(groups.values());
    for (const group of cases) {
      requireField(group.attempts.length === report.repetitions);
      group.attempts.sort((first, second) => first.repetition - second.repetition);
    }
    requireField(passed === report.summary?.passed && report.attempts.length === report.summary.attempts);
    return { cases, passed, total: report.attempts.length };
  }

  // Both File objects and same-origin example responses are read through this size check.
  async function readReport(blob) {
    if (blob.size > maxBytes) throw new Error("报告超过 16 MiB，请在本机查看原始文件。");
    try {
      return JSON.parse(await blob.text());
    } catch (error) {
      if (error instanceof SyntaxError) throw new Error("无法解析 JSON，请检查报告是否下载完整。");
      throw error;
    }
  }

  function node(tag, content, className) {
    const element = document.createElement(tag);
    if (content != null) element.textContent = typeof content === "object" ? "未记录" : String(content);
    if (className) element.className = className;
    return element;
  }

  function labelled(text, control) {
    const label = node("label", text);
    label.append(control);
    return label;
  }

  function evidenceDetails(entry, cited) {
    const details = node("details");
    const source = cited ? "结论已引用" : "已采集";
    details.append(node("summary", `${entry.id} · ${entry.tool} · ${source}`));
    details.addEventListener("toggle", () => {
      if (details.open && details.childElementCount === 1) {
        try {
          details.append(node("pre", JSON.stringify(entry.data, null, 2) ?? "未记录"));
        } catch {
          details.append(node("p", "该证据嵌套过深，请在原报告中查看。"));
        }
      }
    });
    return details;
  }

  function renderAttempt(area, item, attempt, policy, analysis) {
    const run = attempt.investigation;
    const diagnosis = run.diagnosis;
    area.replaceChildren(node("h4", item.title || item.id));
    const result = node("dl", null, "rr-facts");
    for (const [key, value] of [
      ["预期分类", item.expectedCause], ["实际分类", diagnosis?.causeCode],
      ["预期动作", item.expectedAction], ["建议动作", diagnosis?.actionKey], ["调查状态", run.status],
    ]) {
      result.append(node("dt", key), node("dd", value ?? "无已接受的结论"));
    }
    area.append(result, analysis.scoreDetails(item, attempt, policy), analysis.attemptUsage(attempt));
    if (run.error) area.append(node("p", run.error, "warning"));
    if (diagnosis?.summary) area.append(node("p", diagnosis.summary, "rr-summary"));
    area.append(node("h4", `工具证据（${run.evidence.length}）`));
    const cited = new Set(diagnosis?.evidenceIds ?? []);
    for (const entry of run.evidence) area.append(evidenceDetails(entry, cited.has(entry.id)));
    if (!run.evidence.length) area.append(node("p", "本次调查未采集到工具证据。", "muted"));
  }

  function renderReport(area, report, index, filename, analysis) {
    const hidden = report.hideFaultChanges;
    const changeMode = hidden === undefined ? "原版（历史报告无开关字段）" : hidden ? "已隐藏故障字段" : "显示故障字段";
    const allPassed = index.cases.filter((group) => group.passed === group.attempts.length).length;
    const facts = node("dl", null, "rr-facts");
    for (const [key, value] of [
      ["引擎与模型", [report.gateway, report.model].filter((v) => typeof v === "string" && v).join(" · ")],
      ["变更记录", changeMode], ["通过调查", `${index.passed} / ${index.total}`],
      ["全部重复均通过的场景", `${allPassed} / ${index.cases.length}（每场景 ${report.repetitions} 次）`],
      ["评分口径", report.scoringPolicy ?? "历史报告未记录"],
    ]) {
      facts.append(node("dt", key), node("dd", value));
    }
    const failures = node("input");
    failures.type = "checkbox";
    const filter = node("label", null, "rr-filter");
    filter.append(failures, document.createTextNode("仅看未通过的调查"));
    const caseSelect = node("select");
    const attemptSelect = node("select");
    const controls = node("div", null, "rr-controls");
    controls.append(labelled("场景及通过次数", caseSelect), labelled("调查", attemptSelect));
    const detail = node("div", null, "rr-detail");
    const noFailures = node("p", "全部调查通过。取消筛选可查看工具证据。", "muted");
    const comparison = node("details");
    comparison.append(node("summary", "与另一份报告对比"));
    const result = node("div");
    reportPicker(comparison, true, (other) => analysis.renderComparison(result, {report, index, filename}, other), () => {
      result.replaceChildren();
    });
    comparison.append(result);
    area.replaceChildren(node("h4", filename), facts, comparison, analysis.reportUsage(report.attempts),
      filter, controls, noFailures, detail);

    let visibleCases = [];
    let visibleAttempts = [];
    function selectAttempt() {
      const group = visibleCases[caseSelect.selectedIndex];
      renderAttempt(detail, group.item, visibleAttempts[attemptSelect.selectedIndex], report.scoringPolicy, analysis);
    }
    function selectCase() {
      const group = visibleCases[caseSelect.selectedIndex];
      visibleAttempts = group.attempts.filter((a) => !failures.checked || !a.passed);
      attemptSelect.replaceChildren(...visibleAttempts.map((a) =>
        node("option", `第 ${a.repetition} 次 · ${a.passed ? "通过" : "未通过"}`)));
      selectAttempt();
    }
    function selectFilter() {
      const chosenId = visibleCases[caseSelect.selectedIndex]?.item.id;
      visibleCases = index.cases.filter((group) => !failures.checked || group.passed < group.attempts.length);
      caseSelect.replaceChildren(...visibleCases.map((group) =>
        node("option", `${group.item.id} · ${group.passed}/${group.attempts.length} 通过`)));
      noFailures.hidden = !!visibleCases.length;
      controls.hidden = detail.hidden = !visibleCases.length;
      if (visibleCases.length) {
        caseSelect.selectedIndex = Math.max(0, visibleCases.findIndex((group) => group.item.id === chosenId));
        selectCase();
      }
    }
    failures.onchange = selectFilter;
    caseSelect.onchange = selectCase;
    attemptSelect.onchange = selectAttempt;
    selectFilter();
  }

  function reportPicker(root, compare, show, clear) {
    const fileInput = node("input");
    fileInput.type = "file";
    fileInput.accept = ".json,application/json";
    const actions = node("div", null, "rr-actions");
    const state = node("p", null, "muted");
    state.setAttribute("role", "status");
    let version = 0;
    async function open(filename, getBlob) {
      const current = ++version;
      clear();
      state.textContent = "正在读取报告…";
      try {
        const report = await readReport(await getBlob());
        if (version !== current) return;
        const index = indexReport(report);
        const analysis = await import("./report-analysis.mjs");
        if (version !== current) return;
        show({ report, index, filename }, analysis);
        state.textContent = "报告已就绪。";
      } catch (error) {
        if (version !== current) return;
        clear();
        state.textContent = error.message || "读取失败，请重新选择文件。";
      }
    }
    fileInput.onchange = () => {
      const file = fileInput.files[0];
      if (!file) return;
      fileInput.value = "";
      open(file.name, () => file);
    };
    for (const [label, filename] of examples) {
      const button = node("button", compare ? label.replace("打开", "对比") : label);
      button.type = "button";
      button.onclick = () => open(filename, async () => {
        const response = await fetch("/examples/" + filename, { mode: "same-origin", redirect: "error" });
        if (!response.ok) throw new Error("无法打开内置样例。可从仓库 docs/eval 选择本地报告。");
        return response.blob();
      });
      actions.append(button);
    }
    const fileLabel = compare ? "选择对比 JSON 报告" : "选择本地 JSON 报告";
    root.append(actions, labelled(fileLabel + "（最多 16 MiB）", fileInput), state);
  }

  function mount(root) {
    const area = node("div", null, "rr-result");
    root.append(
      node("h3", "离线评测报告"),
      node("p", "打开已归档的 holdout 调查，或选择本地 CLI 报告，查看评分和工具证据。本地文件仅在浏览器中读取。", "muted"),
    );
    reportPicker(root, false, ({report, index, filename}, analysis) => {
      renderReport(area, report, index, filename, analysis);
    }, () => area.replaceChildren());
    root.append(area);
  }

  if (typeof module !== "undefined" && module.exports) module.exports = { indexReport, readReport };
  if (typeof document !== "undefined") {
    const root = document.getElementById("reportReader");
    if (root) mount(root);
  }
})();
