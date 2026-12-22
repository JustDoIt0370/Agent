"use strict";
const updateFollowup = (() => {
  const byId = (id) => document.getElementById(id);
  const state = byId("repeatState"), details = byId("repeatSource"), links = byId("repeatLinks");
  const start = byId("startRepeat"), refresh = byId("refreshTarget");
  let sequence = 0, sourceId = "", target = "", key = "", sending = false, accepted = false;
  async function read(path) {
    const response = await fetch(path);
    if (!response.ok) throw new Error(response.status === 404 ? "来源调查不存在。" : "无法读取当前状态。");
    return response.json();
  }
  async function inspect(id) {
    const version = ++sequence;
    if (sourceId !== id) {
      key = target = "";
      accepted = false;
      links.replaceChildren();
    }
    sourceId = id;
    details.textContent = "";
    start.disabled = true;
    if (!id) {
      state.textContent = "请选择参考调查。";
      return;
    }
    state.textContent = "正在核对来源调查和当前窗口…";
    try {
      const [run, overview] = await Promise.all([
        read("/api/investigations/" + encodeURIComponent(id)), read("/api/overview"),
      ]);
      if (sequence !== version) return;
      if (target !== overview.service.windowId) {
        target = overview.service.windowId;
        key = "";
        accepted = false;
        links.replaceChildren();
      }
      details.textContent = "来源问题 · " + run.question + " ｜ 当前窗口 · " + target;
      if (!["COMPLETED", "FAILED"].includes(run.status)) state.textContent = "等待来源调查结束后再复查。";
      else if (accepted) state.textContent = "已提交复查，可以打开新调查或查看两次采样。";
      else if (overview.busy) state.textContent = "正在执行 " + overview.busy + "，完成后可重新核对窗口。";
      else {
        state.textContent = "当前窗口可采样。";
        start.disabled = sending;
      }
    } catch (error) {
      if (version === sequence) state.textContent = error.message;
    }
  }
  refresh.onclick = () => inspect(sourceId);
  start.onclick = async () => {
    if (sending || start.disabled || !target) return;
    sending = true;
    start.disabled = refresh.disabled = byId("first").disabled = true;
    const source = sourceId;
    if (!key) key = crypto.randomUUID();
    state.textContent = "正在提交复查…";
    try {
      const response = await fetch("/api/investigations/" + encodeURIComponent(source) + "/followups", {
        method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ requestId: key, windowId: target }),
      });
      const data = await response.json();
      if (!response.ok) throw new Error(data.error || "提交失败");
      accepted = true;
      links.replaceChildren();
      for (const [label, href] of [
        ["打开复查调查", "/#console?run=" + encodeURIComponent(data.id)],
        ["对比来源与复查", "/compare-runs.html?" + new URLSearchParams({ a: source, b: data.id })],
      ]) {
        const link = document.createElement("a");
        link.textContent = label;
        link.href = href;
        links.append(link, "　");
      }
      state.textContent = "已提交新的规则调查，结果将写入调查历史。";
    } catch (error) {
      state.textContent = error.message + "。请先核对当前窗口及调查历史。";
    } finally {
      sending = false;
      refresh.disabled = byId("first").disabled = false;
    }
  };
  return inspect;
})();
