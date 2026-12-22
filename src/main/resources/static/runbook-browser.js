"use strict";
const RunbookBrowser = (() => {
  const validRun = (id) => typeof id === "string" && /^[A-Za-z0-9-]{1,64}$/.test(id);

  function url(id, runId) {
    const params = new URLSearchParams();
    if (id) params.set("id", id);
    if (validRun(runId)) params.set("run", runId);
    return "#books" + (params.size ? "?" + params.toString() : "");
  }

  function matches(book, query) {
    const terms = query.toLowerCase().trim().split(/\s+/);
    const values = [book.id, book.title, book.symptom, book.causeCode, book.actionKey, book.actionLabel, ...book.tags, ...book.checks];
    const text = values.join(" ").toLowerCase();
    return terms.every((term) => text.includes(term));
  }

  function node(tag, text) {
    const result = document.createElement(tag);
    if (text != null) result.textContent = text;
    return result;
  }

  function link(label, href) {
    const element = node("a", label);
    element.href = href;
    return element;
  }

  function progressKey(book, runId, item) {
    return "ops-pilot.runbook-check." + JSON.stringify([book.id, book.version, validRun(runId) ? runId : null, item]);
  }

  let syncProgress = null;
  if (typeof window !== "undefined") {
    window.addEventListener("storage", (event) => syncProgress?.(event.key));
  }

  function checklist(book, runId) {
    const section = node("section");
    const scope = runId ? "调查 " + runId : "独立练习";
    section.append(node("h4", "排查清单"), node("p", scope + " · 手册 v" + book.version + " · 进度保存在当前浏览器"));
    const list = node("ul");
    const status = node("p");
    status.setAttribute("role", "status");
    const reset = node("button", "重置本清单");
    reset.type = "button";
    const controls = new Map();
    let persistent = true;
    function update() {
      const checked = Array.from(controls.values()).filter((box) => box.checked).length;
      status.textContent = "已核对 " + checked + " / " + controls.size + " 项" +
        (persistent ? "" : "。浏览器限制了保存，当前勾选仅供本页使用。");
      reset.disabled = checked === 0;
    }
    function persist(key, checked) {
      try {
        if (checked) localStorage.setItem(key, "1");
        else localStorage.removeItem(key);
      } catch {
        persistent = false;
      }
    }
    for (const item of book.checks) {
      const key = progressKey(book, runId, item);
      const li = node("li");
      const label = node("label");
      const box = node("input");
      box.type = "checkbox";
      controls.set(key, box);
      box.onchange = () => {
        persist(key, box.checked);
        update();
      };
      label.append(box, document.createTextNode(" " + item));
      li.append(label);
      list.append(li);
    }
    function restore(changedKey) {
      try {
        for (const [key, box] of controls) {
          if (changedKey === null || key === changedKey) box.checked = localStorage.getItem(key) === "1";
        }
      } catch {
        persistent = false;
      }
      update();
    }
    reset.onclick = () => {
      for (const [key, box] of controls) {
        persist(key, false);
        box.checked = false;
      }
      update();
    };
    restore(null);
    syncProgress = restore;
    section.append(list, status, reset);
    return section;
  }

  function bookCard(book, runId, detail) {
    const card = node("article");
    card.className = "panel book";
    const heading = node("h3");
    heading.append(detail ? book.title : link(book.title, url(book.id, runId)));
    card.append(heading, node("small", book.id + " / v" + book.version + " · " + book.causeCode), node("p", book.symptom));
    if (!detail) return card;
    card.append(checklist(book, runId), node("h4", "建议动作"), node("p", book.actionLabel),
      node("h4", "风险"), node("p", book.risk), node("h4", "回滚方式"), node("p", book.rollback));
    return card;
  }

  function render(books, query) {
    const params = new URLSearchParams(query);
    const id = params.get("id");
    const runId = validRun(params.get("run")) ? params.get("run") : "";
    const search = document.getElementById("bookSearch");
    const searchArea = document.getElementById("bookSearchArea");
    const status = document.getElementById("bookStatus");
    const results = document.getElementById("bookResults");
    const nav = document.getElementById("bookLinks");
    nav.replaceChildren();
    if (id) nav.append(link("查看全部手册", url(null, runId)));
    if (runId) nav.append(link("返回本次调查", "#console?run=" + encodeURIComponent(runId)));
    searchArea.hidden = !!id;
    function draw() {
      syncProgress = null;
      const items = books.filter((book) => id ? book.id === id : matches(book, search.value));
      results.replaceChildren(...items.map((book) => bookCard(book, runId, !!id)));
      if (!books.length) status.textContent = "正在读取排查手册…";
      else if (id) status.textContent = items.length ? "" : "手册 " + id + " 未收录在当前目录。";
      else status.textContent = items.length
        ? "匹配 " + items.length + " / " + books.length + " 份手册"
        : "未找到手册，可更换关键词。";
    }
    search.oninput = draw;
    draw();
  }

  return { url, matches, progressKey, render };
})();
if (typeof module !== "undefined" && module.exports) module.exports = RunbookBrowser;
