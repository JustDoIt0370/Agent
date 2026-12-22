"use strict";
(() => {
  const byId = (id) => document.getElementById(id);
  const form = byId("recipeForm");
  const message = byId("recipeMessage");
  const healthy = { sqlDelayMs: 0, reservedConnections: 0, connectionTimeoutMs: 600, partnerDelayMs: 0, partnerStatus: 200 };
  let active = null;
  let busy = false;
  let catalogBusy = false;
  let recipes = [];

  async function api(path, body) {
    const response = await fetch("/api/lab/drills" + path, body === undefined ? {} : {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    const data = await response.json();
    if (!response.ok) {
      const error = new Error(data.error || "请求失败");
      error.status = response.status;
      throw error;
    }
    return data;
  }

  function controls() {
    const locked = busy || catalogBusy;
    const selectedRecipe = recipes.find((r) => r.id === byId("recipeChoice").value);
    byId("removeRecipe").disabled = locked || !selectedRecipe || selectedRecipe.builtIn;
    byId("loadRecipe").disabled = locked || !active || !recipes.length;
    byId("saveRecipe").disabled = locked || !active;
    byId("reloadRecipes").disabled = locked;
    byId("refreshWindow").disabled = locked;
    byId("observeRecipe").disabled = locked || !active;
    byId("recipeFields").disabled = locked || !active;
    byId("activateRecipe").disabled = locked || !active;
    byId("healthyRecipe").disabled = locked || !active;
  }

  function describe(p) {
    return "SQL 延迟 " + p.sqlDelayMs + " ms，预留连接 " + p.reservedConnections +
      " 个，获取超时 " + p.connectionTimeoutMs + " ms，库存等待 " + (p.partnerDelayMs || 12) +
      " ms，库存状态 " + p.partnerStatus + "。";
  }

  function fill(parameters) {
    for (const key of Object.keys(healthy)) form.elements.namedItem(key).value = parameters[key];
  }

  function parameters() {
    return Object.fromEntries(Object.keys(healthy).map((key) => [key, Number(form.elements.namedItem(key).value)]));
  }

  function showWindow(snapshot) {
    if (active?.windowId !== snapshot.windowId) clearObservations("点击读取本窗口样本。");
    active = snapshot;
    byId("activeWindow").textContent = snapshot.windowId + " · " + new Date(snapshot.startedAt).toLocaleString();
    byId("activeSettings").textContent = describe(snapshot.parameters);
  }

  function clearObservations(status) {
    byId("observations").replaceChildren();
    byId("observationState").textContent = status;
  }

  function element(tag, text) {
    const node = document.createElement(tag);
    node.textContent = text;
    return node;
  }

  function showObservations(data) {
    const {metrics, outcomes, traces} = data;
    clearObservations(metrics.windowId + " · " + new Date(metrics.collectedAt).toLocaleString() +
      " · 已完成 " + metrics.samples + " 笔请求");
    const panel = byId("observations");
    if (!metrics.samples) {
      panel.append(element("p", "窗口刚开启，尚无完成的请求。请稍后再次读取。"));
      return;
    }
    panel.append(
      element("p", "错误 " + metrics.errors + " 笔（" + (metrics.errorRate * 100).toFixed(1) +
        "%），请求 P95 " + metrics.p95Ms + " ms。"),
      element("p", "各环节平均耗时：连接获取 " + metrics.meanPoolWaitMs + " ms，SQL " +
        metrics.meanSqlMs + " ms，库存请求 " + metrics.meanDownstreamMs + " ms。未到达的环节显示 0。"),
      element("p", "请求结果：" + Object.entries(outcomes).map(([key, count]) => key + " × " + count).join("，")),
    );
    for (const trace of traces) {
      const details = document.createElement("details");
      details.append(element("summary", trace.id + " · " + trace.outcome + " · " + trace.durationMs + " ms"));
      const spans = document.createElement("ol");
      spans.append(...trace.spans.map((s) => element("li", s.name + " · " + s.durationMs + " ms · " + s.outcome)));
      details.append(spans);
      panel.append(details);
    }
  }

  async function operate(fn, uncertain = false) {
    if (busy) return;
    busy = true;
    controls();
    try {
      await fn();
    } catch (error) {
      message.textContent = (uncertain ? "请刷新窗口核对实际状态。" : "读取失败。") + error.message;
      active = null;
      clearObservations("请刷新窗口后重新读取样本。");
      byId("activeWindow").textContent = "当前窗口待核对。";
      byId("activeSettings").textContent = "";
    } finally {
      busy = false;
      controls();
    }
  }
  function refresh(initial = false) {
    return operate(async () => {
      const snapshot = await api("/current");
      showWindow(snapshot);
      if (initial) fill(snapshot.parameters);
      message.textContent = "已读取当前窗口。";
    });
  }
  byId("refreshWindow").onclick = () => refresh();
  byId("observeRecipe").onclick = () => operate(async () => {
    const expected = active.windowId;
    clearObservations("正在采样…");
    const result = await api("/windows/" + encodeURIComponent(expected) + "/observations");
    if (result.metrics.windowId !== expected) throw new Error("样本窗口已变化。");
    showObservations(result);
  });
  byId("healthyRecipe").onclick = () => {
    fill(healthy);
    message.textContent = "已填写健康参数。点击启用后生效。";
  };
  form.onsubmit = (event) => {
    event.preventDefault();
    if (!active || !form.reportValidity()) return;
    const request = { expectedWindow: active.windowId, parameters: parameters() };
    operate(async () => {
      message.textContent = "正在创建新的实验窗口…";
      showWindow(await api("/activate", request));
      message.textContent = "新窗口已启用，可回工作台开始诊断。";
    }, true);
  };
  async function catalogAction(task) {
    if (busy || catalogBusy) return;
    catalogBusy = true;
    controls();
    try {
      await task();
    } catch (error) {
      byId("catalogMessage").textContent = "请核对配方列表。" + error.message;
    } finally {
      catalogBusy = false;
      controls();
    }
  }
  async function loadCatalog(selectedId) {
    recipes = await api("/recipes");
    const choice = byId("recipeChoice");
    const selected = selectedId || choice.value;
    choice.replaceChildren(...recipes.map((r) => new Option((r.builtIn ? "示例 · " : "我的 · ") + r.name, r.id)));
    if (recipes.some((r) => r.id === selected)) choice.value = selected;
  }
  byId("reloadRecipes").onclick = () => catalogAction(async () => {
    await loadCatalog();
    byId("catalogMessage").textContent = "配方列表已更新。";
  });
  byId("recipeChoice").onchange = controls;
  byId("removeRecipe").onclick = () => {
    const recipe = recipes.find((r) => r.id === byId("recipeChoice").value);
    if (!recipe || recipe.builtIn || !confirm("从本机移除已保存的配方「" + recipe.name + "」？")) return;
    catalogAction(async () => {
      await api("/recipes/" + encodeURIComponent(recipe.id) + "/remove", {});
      await loadCatalog();
      byId("catalogMessage").textContent = "已删除个人配方「" + recipe.name + "」。";
    });
  };
  byId("loadRecipe").onclick = () => {
    const recipe = recipes.find((r) => r.id === byId("recipeChoice").value);
    if (!recipe) return;
    fill(recipe.parameters);
    byId("catalogMessage").textContent = "已填写「" + recipe.name + "」参数，点击启用后生效。";
  };
  byId("saveRecipe").onclick = () => {
    if (!form.reportValidity()) return;
    const name = byId("recipeName").value.trim();
    if (!name) {
      byId("catalogMessage").textContent = "请填写配方名称。";
      byId("recipeName").focus();
      return;
    }
    const data = { name, parameters: parameters() };
    catalogAction(async () => {
      const stored = await api("/recipes", data);
      await loadCatalog(stored.id);
      byId("catalogMessage").textContent = "配方「" + stored.name + "」已保存。";
    });
  };
  refresh(true).then(() => catalogAction(() => loadCatalog()));
})();
