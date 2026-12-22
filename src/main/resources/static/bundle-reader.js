"use strict";

(() => {
  const maxBytes = 16 * 1024 * 1024;
  const isRecord = (value) => value !== null && typeof value === "object" && !Array.isArray(value);
  const isText = (value) => typeof value === "string" && value.length > 0;

  function validate(bundle) {
    if (!isRecord(bundle?.investigation)) throw new Error("请选择工作台下载的单次调查 JSON 证据包。");
    if (![1, 2].includes(bundle.schemaVersion)) throw new Error("该证据包的格式版本不受支持。");
    const run = bundle.investigation;
    if (!isText(run.id) || !isText(run.status) || !Array.isArray(run.steps) || !Array.isArray(run.evidence)) {
      throw new Error("调查记录缺少编号、状态、步骤或证据列表。");
    }
    if (run.steps.length > 2000 || run.evidence.length > 1000) throw new Error("记录条目过多，请在本机打开原文件。");
    if (run.steps.some((step) => !isRecord(step) || !isText(step.kind))) throw new Error("步骤缺少类型。");
    const ids = new Set();
    for (const entry of run.evidence) {
      if (!isText(entry?.id) || !isText(entry.tool) || ids.has(entry.id)) throw new Error("证据编号缺失、重复或工具名缺失。");
      ids.add(entry.id);
    }
    const refs = run.diagnosis?.evidenceIds;
    if (run.diagnosis != null && (!isRecord(run.diagnosis) || !Array.isArray(refs) || !refs.every(isText))) {
      throw new Error("结论或引用证据编号格式错误。");
    }
    if (bundle.approval != null && (!isRecord(bundle.approval) ||
        (bundle.approval.runId != null && bundle.approval.runId !== run.id))) {
      throw new Error("审批回执格式有误，或与本次调查不匹配。");
    }
    return bundle;
  }

  async function readBundle(file) {
    if (file.size > maxBytes) throw new Error("文件超过 16 MiB，请在本机打开原文件。");
    let bundle;
    try {
      bundle = JSON.parse(await file.text());
    } catch {
      throw new Error("无法读取 JSON，请确认文件下载完整。");
    }
    return validate(bundle);
  }

  function element(tag, text) {
    const node = document.createElement(tag);
    if (text != null) node.textContent = typeof text === "object" ? "未记录" : String(text);
    return node;
  }

  function facts(rows) {
    const list = element("dl");
    for (const [label, value] of rows) {
      list.append(element("dt", label), element("dd", value ?? "未记录"));
    }
    return list;
  }

  function snapshot(label, data, empty) {
    const details = element("details");
    details.append(element("summary", label), element(data ? "pre" : "p", data ? JSON.stringify(data, null, 2) : empty));
    return details;
  }

  function indexEvidence(run) {
    const cited = new Set(run.diagnosis?.evidenceIds || []);
    return run.evidence.map((entry) => {
      const raw = JSON.stringify(entry.data) ?? "";
      const search = [entry.id, entry.tool, entry.collectedAt || "", raw].join(" ").toLowerCase();
      return { entry, cited: cited.has(entry.id), search };
    });
  }

  function filterEvidence(index, tool, citation, query) {
    const term = query.trim().toLowerCase();
    return index.filter((item) =>
      (!tool || tool === item.entry.tool) &&
      (citation === "all" || (citation === "cited") === item.cited) &&
      item.search.includes(term));
  }

  function dropdown(label, options) {
    const control = element("select");
    for (const [value, text] of options) {
      const option = element("option", text);
      option.value = value;
      control.append(option);
    }
    const wrapper = element("label", label);
    wrapper.append(control);
    return [wrapper, control];
  }

  function evidenceList(area, run) {
    const section = element("section");
    section.append(element("h3", "证据检索"));
    area.append(section);
    if (!run.evidence.length) {
      section.append(element("p", "此调查没有采集到证据。"));
      return;
    }
    const index = indexEvidence(run);
    const tools = Array.from(new Set(index.map((item) => item.entry.tool)));
    const [toolLabel, tool] = dropdown("工具", [["", "全部工具"], ...tools.map((name) => [name, name])]);
    const [citationLabel, citation] = dropdown("引用情况", [["all", "全部证据"], ["cited", "已引用"], ["other", "未引用"]]);
    const searchLabel = element("label", "搜索证据");
    const query = element("input");
    query.type = "search";
    query.placeholder = "编号、工具或观测内容";
    searchLabel.append(query);
    const filters = element("div");
    filters.className = "bundle-filters";
    filters.append(toolLabel, citationLabel, searchLabel);
    const count = element("p");
    count.setAttribute("role", "status");
    const list = element("div");
    section.append(filters, count, list);
    const visible = new Map();

    function refresh() {
      const matches = filterEvidence(index, tool.value, citation.value, query.value);
      count.textContent = "匹配 " + matches.length + " / " + index.length + " 项";
      list.replaceChildren();
      visible.clear();
      for (const { entry, cited } of matches) {
        const record = element("details");
        record.append(element("summary", [entry.id, entry.tool, cited ? "结论已引用" : "未引用"].join(" · ")));
        record.ontoggle = () => {
          if (!record.open || record.childElementCount > 1) return;
          record.append(element("p", "采集时间 " + (entry.collectedAt || "未记录")));
          record.append(element("pre", JSON.stringify(entry.data, null, 2) ?? "原始数据未记录"));
        };
        list.append(record);
        visible.set(entry.id, record);
      }
    }
    tool.onchange = citation.onchange = query.oninput = refresh;
    refresh();
    return (id) => {
      if (!visible.has(id)) {
        tool.value = "";
        citation.value = "all";
        query.value = "";
        refresh();
      }
      const record = visible.get(id);
      if (!record) return;
      record.open = true;
      record.firstElementChild.focus();
      record.scrollIntoView({ block: "nearest" });
    };
  }

  function timeline(area, run, reveal) {
    const section = element("section");
    section.append(element("h3", "步骤时间线"));
    area.append(section);
    if (!run.steps.length) {
      section.append(element("p", "此快照尚无执行步骤。"));
      return;
    }
    const ids = new Set(run.evidence.map((entry) => entry.id));
    for (const [index, step] of run.steps.entries()) {
      const block = element("details");
      const number = Number.isInteger(step.sequence) ? step.sequence : index + 1;
      const title = isText(step.title) ? step.title : step.kind;
      block.append(element("summary", "第 " + number + " 步 · " + title));
      block.ontoggle = () => {
        if (!block.open || block.childElementCount > 1) return;
        block.append(facts([
          ["步骤类型", step.kind], ["记录时间", step.timestamp], ["耗时（ms）", step.durationMs],
          ["工具", step.tool || "—"], ["记录说明", step.detail || "—"],
        ]));
        const audit = step.audit;
        if (isRecord(audit)) {
          const rows = [["轮次", audit.round]];
          if (isText(audit.errorCode)) rows.push(["工具错误", audit.errorCode]);
          if (step.kind === "MODEL") rows.push(["输入 token", audit.inputTokens], ["输出 token", audit.outputTokens]);
          if (audit.cacheHit) rows.push(["调用结果", "复用调查内缓存"]);
          if (audit.truncated) rows.push(["截断前/后字符", (audit.originalChars ?? "未知") + " / " + (audit.returnedChars ?? "未知")]);
          if (isText(audit.arguments)) rows.push(["工具参数", audit.arguments]);
          if (isText(audit.intent)) rows.push(["行动说明", audit.intent]);
          block.append(facts(rows));
        } else block.append(element("p", "该步没有审计明细。"));
        if (isText(step.evidenceId)) {
          if (ids.has(step.evidenceId)) {
            const link = element("button", "查看证据 " + step.evidenceId);
            link.type = "button";
            link.onclick = () => reveal(step.evidenceId);
            block.append(link);
          } else block.append(element("p", "此包未收录步骤关联的证据 " + step.evidenceId));
        }
      };
      section.append(block);
    }
  }

  function render(area, bundle) {
    const { investigation: run, context, approval, handoff } = bundle;
    area.replaceChildren(element("h3", "调查快照"), facts([
      ["调查编号", run.id], ["创建时间", run.createdAt], ["故障窗口", run.windowId], ["调查目标", run.question],
      ["诊断方式", run.mode], ["保存时状态", run.status], ["工具证据", run.evidence.length], ["执行步骤", run.steps.length],
    ]));
    if (run.diagnosis) {
      const d = run.diagnosis;
      area.append(element("h4", "已提交结论"), facts([
        ["分类", d.causeCode], ["建议动作", d.actionKey], ["所选手册", d.runbookId], ["结论", d.summary],
      ]));
    } else area.append(element("p", "该快照尚无已提交的诊断结论。"));
    if (run.error) area.append(element("p", run.error));
    if (isText(handoff?.text)) {
      area.append(element("h4", "值班交接记录"), facts([
        ["版本", handoff.version], ["更新时间", handoff.updatedAt], ["交接内容", handoff.text],
      ]));
    }
    area.append(snapshot("运行配置快照", context?.recorded === false ? null : context, "此包没有运行配置记录。"));
    area.append(snapshot("人工审批与恢复验证", approval, "此包没有审批回执。"));
    const reveal = evidenceList(area, run);
    timeline(area, run, reveal);
  }

  function mount() {
    const input = document.getElementById("bundleFile");
    const area = document.getElementById("bundleReview");
    const status = document.getElementById("bundleMessage");
    let request = 0;
    input.addEventListener("change", async () => {
      const file = input.files[0];
      if (!file) return;
      input.value = "";
      const version = ++request;
      area.replaceChildren();
      status.textContent = "正在读取…";
      try {
        const bundle = await readBundle(file);
        if (version !== request) return;
        render(area, bundle);
        status.textContent = "已打开 " + file.name;
      } catch (error) {
        if (version !== request) return;
        area.replaceChildren();
        status.textContent = error.message || "无法打开文件。";
      }
    });
  }

  if (typeof module !== "undefined" && module.exports) module.exports = { validate, readBundle, indexEvidence, filterEvidence };
  if (typeof document !== "undefined" && document.getElementById("bundleFile")) mount();
})();
