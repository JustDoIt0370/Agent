"use strict";
/** 不小于 value 的整齐上限，使 0、中点、上限三条刻度都是易读的数。 */
function niceTop(value) {
  if (!(value > 0)) return 1;
  const power = 10 ** Math.floor(Math.log10(value / 2));
  return 2 * power * [1, 2, 2.5, 5, 10].find((step) => 2 * power * step >= value * 0.999);
}

/** 单条信号的折线图：带阈值参考线，鼠标或方向键移动时显示对应时刻的数值；没有数据的时段断开，不补零也不连线。 */
function trendChart(trend, threshold, width) {
  // 画布宽度与容器一致，窄屏上文字不会跟着缩小。
  const W = Math.max(300, Math.round(width || 640)), H = 180, LEFT = 64, RIGHT = 12, TOP = 14, BOTTOM = 24;
  const box = document.createElement("figure");
  box.className = "trend-chart";
  const caption = document.createElement("figcaption");
  const readout = document.createElement("strong");
  const known = trend.points.filter((p) => Number.isFinite(p.value));
  caption.append(trend.title + " · 最近 " + trend.minutes + " 分钟 ", readout);
  box.append(caption);
  if (!known.length) {
    readout.textContent = "没有数据";
    return box;
  }
  const times = trend.points.map((p) => Date.parse(p.timestamp));
  const from = Math.min(...times), to = Math.max(...times);
  const limit = Number.isFinite(threshold) ? threshold : null;
  const top = niceTop(Math.max(...known.map((p) => p.value), limit ?? 0));
  const x = (time) => LEFT + ((time - from) / (to - from || 1)) * (W - LEFT - RIGHT);
  const y = (value) => H - BOTTOM - (value / top) * (H - TOP - BOTTOM);
  const clock = (time) => new Date(time).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });

  const svg = make("svg", { viewBox: `0 0 ${W} ${H}`, role: "img", tabindex: "0" });
  svg.setAttribute("aria-label", trend.title + "趋势，方向键查看各时刻数值");
  for (const share of [0, 0.5, 1]) {
    svg.append(make("line", { class: "grid", x1: LEFT, x2: W - RIGHT, y1: y(top * share), y2: y(top * share) }));
    svg.append(make("text", { x: LEFT - 6, y: y(top * share) + 4, "text-anchor": "end" }, signalValue(top * share, trend.unit)));
  }
  svg.append(make("text", { x: LEFT, y: H - 6 }, clock(from)));
  svg.append(make("text", { x: W - RIGHT, y: H - 6, "text-anchor": "end" }, clock(to)));
  if (limit !== null) {
    svg.append(make("line", { class: "limit", x1: LEFT, x2: W - RIGHT, y1: y(limit), y2: y(limit) }));
    svg.append(make("text", { x: LEFT + 6, y: y(limit) - 5 }, "阈值 " + signalValue(limit, trend.unit)));
  }
  let path = "", connected = false;
  trend.points.forEach((p, i) => {
    if (Number.isFinite(p.value)) path += (connected ? "L" : "M") + x(times[i]).toFixed(1) + "," + y(p.value).toFixed(1);
    connected = Number.isFinite(p.value);
  });
  svg.append(make("path", { d: path }));
  const guide = make("line", { class: "guide", y1: TOP, y2: H - BOTTOM });
  const dot = make("circle", { r: 4.5 });
  svg.append(guide, dot);

  let current = known.length - 1;
  function show(index) {
    current = Math.max(0, Math.min(known.length - 1, index));
    const point = known[current], at = x(Date.parse(point.timestamp));
    guide.setAttribute("x1", at);
    guide.setAttribute("x2", at);
    dot.setAttribute("cx", at);
    dot.setAttribute("cy", y(point.value));
    readout.textContent = clock(Date.parse(point.timestamp)) + "　" + signalValue(point.value, trend.unit);
  }
  svg.addEventListener("pointermove", (event) => {
    const area = svg.getBoundingClientRect();
    const at = ((event.clientX - area.left) / area.width) * W;
    let nearest = 0;
    known.forEach((p, i) => {
      if (Math.abs(x(Date.parse(p.timestamp)) - at) < Math.abs(x(Date.parse(known[nearest].timestamp)) - at)) nearest = i;
    });
    show(nearest);
  });
  svg.addEventListener("pointerleave", () => show(known.length - 1));
  svg.addEventListener("keydown", (event) => {
    const step = { ArrowLeft: -1, ArrowRight: 1 }[event.key];
    if (!step) return;
    event.preventDefault();
    show(current + step);
  });
  show(current);
  box.append(svg);
  return box;

  function make(name, attributes, text) {
    const node = document.createElementNS("http://www.w3.org/2000/svg", name);
    for (const [key, value] of Object.entries(attributes)) node.setAttribute(key, value);
    if (text != null) node.textContent = text;
    return node;
  }
}
