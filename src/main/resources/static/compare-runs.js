"use strict";

const reviewFields = [
  ["窗口样本", "samples", "请求"], ["错误样本", "errors", "请求"], ["错误率", "errorRate", "%"],
  ["请求 P95", "p95Ms", "ms"], ["平均 SQL 耗时", "meanSqlMs", "ms"],
  ["平均连接等待", "meanPoolWaitMs", "ms"], ["平均下游耗时", "meanDownstreamMs", "ms"],
];

function recordedMetrics(run) {
  return run?.evidence?.find((item) =>
    item.tool === "get_metrics" && item.data?.samples > 0 && (!item.data.windowId || item.data.windowId === run.windowId));
}

function compareMeasurements(a, b) {
  const metricValue = (e, key) => {
    const v = e?.data?.[key];
    return Number.isFinite(v) ? (key === "errorRate" ? v * 100 : v) : null;
  };
  const format = (v, unit) => v === null ? "未记录" : Number(v.toFixed(3)) + " " + unit;
  return reviewFields.map(([label, key, unit]) => {
    const left = metricValue(a, key), right = metricValue(b, key);
    const delta = left === null || right === null ? null : right - left;
    return [label, format(left, unit), format(right, unit), format(delta, key === "errorRate" ? "个百分点" : unit)];
  });
}

function mountPair() {
  const el = (id) => document.getElementById(id);
  const first = el("first"), second = el("second"), area = el("comparison"), state = el("message");

  let request = 0;
  const idPattern = /^[a-zA-Z0-9_-]{1,64}$/;
  const node = (tag, text) => {
    const item = document.createElement(tag);
    item.textContent = text ?? "未记录";
    return item;
  };
  async function get(path) {
    const response = await fetch("/api/investigations" + path);
    if (response.status === 404) throw new Error("调查不存在，请从目录重新选择。");
    if (!response.ok) throw new Error("调查读取失败，可刷新重试。");
    return response.json();
  }
  function table(headers, rows) {
    const table = document.createElement("table");
    const heading = table.createTHead().insertRow();
    for (const h of headers) heading.append(node("th", h));
    const body = table.createTBody();
    for (const values of rows) {
      const tr = body.insertRow();
      for (const v of values) tr.append(node("td", v));
    }
    const wrapper = document.createElement("div");
    wrapper.className = "table-scroll";
    wrapper.append(table);
    return wrapper;
  }
  function describe(r, obs) {
    return [r.id, r.windowId, new Date(r.createdAt).toLocaleString(), r.question, r.mode, r.status,
      r.diagnosis?.causeCode, r.diagnosis?.actionKey, obs?.id, r.error || "—"];
  }
  async function show() {
    const version = ++request;
    area.replaceChildren();
    const ids = [first.value, second.value];
    const url = new URL(location.href);
    for (const [index, key] of ["a", "b"].entries()) {
      if (ids[index]) url.searchParams.set(key, ids[index]);
      else url.searchParams.delete(key);
    }
    history.replaceState(null, "", url);
    if (!ids.every(Boolean) || ids[0] === ids[1]) {
      state.textContent = ids[0] && ids[0] === ids[1] ? "请选择两项不同的调查。" : "选择两项调查后显示对比。";
      return;
    }
    state.textContent = "正在读取证据…";
    try {
      const [a, b] = await Promise.all(ids.map((id) => get("/" + encodeURIComponent(id))));
      if (request !== version) return;
      const [ma, mb] = [a, b].map(recordedMetrics);
      const left = describe(a, ma), right = describe(b, mb);
      const labels = ["调查编号", "窗口编号", "开始时间", "调查目标", "引擎", "调查状态", "诊断分类", "建议动作", "指标证据", "调查错误"];
      for (const [index, id] of ids.entries()) {
        const link = node("a", "查看调查 " + (index ? "B" : "A") + " 的完整证据");
        link.href = "/#console?run=" + encodeURIComponent(id);
        area.append(link);
      }
      area.append(table(["调查信息", "A", "B"], labels.map((label, i) => [label, left[i], right[i]])),
        node("h3", "采样窗口对比"), table(["指标", "A", "B", "变化 B − A"], compareMeasurements(ma, mb)));
      state.textContent = a.windowId === b.windowId ? "两次调查来自同一故障窗口，采样可能重叠。" :
        "两次调查来自不同窗口。判断修复效果时，请一并核对负载和样本数。";
    } catch (error) {
      if (request === version) state.textContent = error.message;
    }
  }
  async function initialize() {
    const params = new URLSearchParams(location.search);
    try {
      const runs = await get("?view=summary");
      for (const [select, key] of [[first, "a"], [second, "b"]]) {
        const wanted = params.get(key);
        select.replaceChildren(new Option("选择调查", ""));
        for (const r of runs) {
          const label = [new Date(r.createdAt).toLocaleString(), r.diagnosis?.causeCode || r.status, r.id.slice(0, 8)].join(" · ");
          select.add(new Option(label, r.id));
        }
        if (wanted && idPattern.test(wanted)) {
          if (!runs.some((r) => r.id === wanted)) select.add(new Option(wanted, wanted));
          select.value = wanted;
        }
      }
      updateFollowup(first.value);
      await show();
    } catch (error) {
      state.textContent = error.message;
    }
  }
  first.onchange = () => {
    updateFollowup(first.value);
    show();
  };
  second.onchange = show;
  el("refreshPair").onclick = initialize;
  initialize();
}
if (typeof module !== "undefined" && module.exports) module.exports = { recordedMetrics, compareMeasurements };
if (typeof document !== "undefined") mountPair();
