"use strict";
(() => {
  const root = $("archive");
  let entries = [], request = 0;
  const keyword = $("archiveKeyword"), modeFilter = $("archiveMode"), statusFilter = $("archiveStatus");
  function draw() {
    const query = keyword.value.toLowerCase().trim();
    const matches = entries.filter((r) => {
      const cause = r.diagnosis?.causeCode;
      const terms = [r.id, r.question, cause, names[cause]].filter(Boolean).join(" ").toLowerCase();
      return (!modeFilter.value || r.mode === modeFilter.value)
        && (!statusFilter.value || r.status === statusFilter.value) && terms.includes(query);
    });
    $("archiveCount").textContent = "匹配 " + matches.length + " / 最近 " + entries.length + " 项调查";
    const list = $("archiveResults");
    list.replaceChildren();
    for (const r of matches) {
      const row = document.createElement("li");
      const link = document.createElement("a");
      link.href = "#console?run=" + encodeURIComponent(r.id);
      link.textContent = r.question || r.id;
      const info = document.createElement("p");
      const cause = r.diagnosis?.causeCode;
      info.className = "muted";
      info.textContent = [new Date(r.createdAt).toLocaleString(), r.mode === "BASELINE" ? "规则基线" : r.mode,
        runLabels[r.status] || r.status, names[cause] || cause, r.id].filter(Boolean).join(" · ");
      const pair = document.createElement("a");
      pair.href = "/compare-runs.html?a=" + encodeURIComponent(r.id);
      pair.textContent = "以此调查作对比";
      row.append(link, info, pair);
      list.append(row);
    }
    if (!matches.length) {
      $("archiveCount").textContent += entries.length ? "。可清除筛选后再试。" : "。运行一次诊断后可在此查找。";
    }
  }
  window.loadArchive = async function () {
    const version = ++request;
    $("archiveCount").textContent = "正在读取调查目录…";
    try {
      const data = await api("/investigations?view=summary");
      if (version !== request) return;
      entries = data;
      draw();
    } catch (error) {
      if (version !== request) return;
      entries = [];
      $("archiveResults").replaceChildren();
      $("archiveCount").textContent = error.message;
    }
  };
  root.addEventListener("input", draw);
  $("archiveClear").onclick = () => {
    keyword.value = modeFilter.value = statusFilter.value = "";
    draw();
  };
  $("archiveRefresh").onclick = window.loadArchive;
})();
