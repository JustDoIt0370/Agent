"use strict";
(() => {
  const byId = (id) => document.getElementById(id);
  const runId = new URLSearchParams(location.search).get("run");
  const state = byId("noteState"), input = byId("note");
  if (!runId || !/^[\w-]{1,64}$/.test(runId)) {
    state.textContent = "缺少有效调查编号。请从诊断结果进入值班交接记录。";
    byId("reload").disabled = true;
    return;
  }
  const path = "/api/investigations/" + encodeURIComponent(runId) + "/handoff";
  byId("back").href = "/#console?run=" + encodeURIComponent(runId);
  byId("runInfo").textContent = "调查 " + runId;
  let version, baseText, latest, busy = false;
  function controls() {
    input.disabled = busy || version === undefined;
    byId("save").disabled = input.disabled || !input.value.trim() || input.value === baseText || !!latest;
    byId("reload").disabled = busy;
    byId("rebase").disabled = busy;
  }
  function use(note, replaceDraft) {
    version = note.version;
    baseText = note.text;
    if (replaceDraft) input.value = note.text;
    latest = null;
    byId("compareNote").hidden = true;
    state.textContent = version ? "已保存版本 " + version + " · " + new Date(note.updatedAt).toLocaleString() : "尚无已保存记录。";
  }
  async function read() {
    const response = await fetch(path);
    if (response.status === 404) throw new Error("调查不存在，请返回工作台选择调查。");
    if (!response.ok) throw new Error("无法读取交接记录。");
    const note = await response.json();
    if (version !== undefined && input.value !== baseText && version !== note.version) {
      latest = note;
      byId("latest").textContent = note.text;
      byId("compareNote").hidden = false;
      state.textContent = "其他页面已保存新版本。请核对下方最新记录，再合并草稿。";
    } else {
      use(note, version === undefined || input.value === baseText);
    }
  }
  async function perform(operation) {
    if (busy) return;
    busy = true;
    controls();
    try {
      await operation();
    } catch (error) {
      state.textContent = "操作未确认，请核对已保存版本。" + (error.message || "");
    } finally {
      busy = false;
      controls();
    }
  }
  byId("rebase").onclick = () => {
    if (latest) use(latest, false);
    controls();
  };
  input.oninput = controls;
  byId("reload").onclick = () => perform(read);
  byId("noteForm").onsubmit = (event) => {
    event.preventDefault();
    if (byId("save").disabled) return;
    perform(async () => {
      const response = await fetch(path, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ version, text: input.value }),
      });
      if (response.status === 409) return read();
      if (!response.ok) throw new Error("保存请求未成功。");
      use(await response.json(), true);
    });
  };
  perform(read);
})();
