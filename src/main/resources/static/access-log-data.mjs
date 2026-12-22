const MAX_BYTES = 8 * 1024 * 1024;
const MAX_LINES = 50000;
const methods = new Set(["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE", "CONNECT"]);
const months = "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split(" ");
const routeWords = new Set((
  "api v1 v2 v3 checkout orders order users user health healthz ready metrics " +
  "inventory products items login logout cart payments search assets static status"
).split(" "));

function timestamp(value) {
  if (typeof value !== "string") return null;
  const parts = /^(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d):(\d\d)(?:\.\d{1,9})?(Z|[+-]\d\d:\d\d)$/.exec(value);
  if (!parts) return null;
  const [, year, month, day, hour, minute, second] = parts;
  if (+year < 1000 || +month < 1 || +month > 12 || +day < 1 || +hour > 23 || +minute > 59 || +second > 59) return null;
  if (+day > new Date(Date.UTC(+year, +month, 0)).getUTCDate()) return null;
  const ms = Date.parse(value);
  return Number.isFinite(ms) ? ms : null;
}

function parseCombined(line) {
  const fields =
    /^\S+ \S+ \S+ \[([^\]]+)\] "(\w+) ([^\s"]+) HTTP\/[\d.]+" (\d{3}) (?:\d+|-) "(?:[^"\\]|\\.)*" "(?:[^"\\]|\\.)*"$/.exec(line);
  if (!fields) return null;
  const [, date, method, path, status] = fields;
  const d = /^(\d\d)\/(\w{3})\/(\d{4}):(\d\d:\d\d:\d\d) ([+-]\d\d)(\d\d)$/.exec(date);
  if (!d) return null;
  const month = months.indexOf(d[2]) + 1;
  return { timestamp: d[3] + "-" + String(month).padStart(2, "0") + "-" + d[1] + "T" + d[4] + d[5] + ":" + d[6], method, path, status };
}

function routePath(target, aliases) {
  if (typeof target !== "string" || target.length > 4096 || /[\s\\]/.test(target)) return null;
  let pathname;
  try {
    if (/^https?:\/\//i.test(target)) pathname = new URL(target).pathname;
    else if (target.startsWith("/")) pathname = target.split(/[?#]/, 1)[0];
    else if (target === "*") return "*";
    else return null;
  } catch { return null; }
  const segments = pathname.split("/").filter(Boolean);
  const mask = (segment) => {
    if (routeWords.has(segment)) return segment;
    if (/^\d+$/.test(segment) || /^[a-f\d]{8}-[a-f\d-]{27,}$/i.test(segment)) return ":id";
    if (!aliases.has(segment)) aliases.set(segment, "~" + (aliases.size + 1));
    return aliases.get(segment);
  };
  return "/" + segments.map(mask).join("/");
}

export function parseAccessLog(text) {
  const records = [], aliases = new Map();
  let skipped = 0, blanks = 0, lines = 0, offset = 0;
  while (offset < text.length) {
    if (++lines > MAX_LINES) throw new Error("超过 50,000 行，请截取较小的日志文件。");
    let end = text.indexOf("\n", offset);
    if (end < 0) end = text.length;
    const line = text.slice(offset, end).trim();
    offset = end + 1;
    if (!line) { blanks++; continue; }
    let data;
    if (line.length <= 16384) {
      if (line.startsWith("{")) {
        try { data = JSON.parse(line); } catch { /* Count malformed records below. */ }
      } else data = parseCombined(line);
    }
    const status = data?.status;
    const time = timestamp(data?.timestamp);
    if (!methods.has(data?.method) || !["number", "string"].includes(typeof status) ||
        !/^[1-5]\d\d$/.test(String(status)) || time === null) {
      skipped++;
      continue;
    }
    const path = routePath(data.path, aliases);
    if (path === null) { skipped++; continue; }
    records.push({ time, method: data.method, path, status: Number(status) });
  }
  return { records, skipped, blanks, lines };
}

export async function readAccessLog(file) {
  if (file.size > MAX_BYTES) throw new Error("文件超过 8 MiB，请按时间段拆分后再打开。");
  return parseAccessLog(await file.text());
}

export function groupEndpoints(records, { method = "", path = "", status = "", order = "errors" } = {}) {
  const groups = new Map();
  const needle = path.trim().toLowerCase();
  for (const row of records) {
    if ((method && row.method !== method) || !row.path.toLowerCase().includes(needle)) continue;
    const key = row.method + " " + row.path;
    if (!groups.has(key)) groups.set(key, { key, total: 0, errors: 0, matched: 0, statuses: new Map(), samples: [] });
    const group = groups.get(key);
    group.total++;
    if (row.status >= 400) group.errors++;
    group.statuses.set(row.status, (group.statuses.get(row.status) || 0) + 1);
    if (status && String(row.status) !== status) continue;
    group.matched++;
    if (group.samples.length < 20) group.samples.push(row);
  }
  const sorted = Array.from(groups.values()).filter((group) => group.matched > 0);
  for (const group of sorted) group.rate = group.errors / group.total;
  return sorted.sort((a, b) => b[order] - a[order] || b.total - a.total || a.key.localeCompare(b.key));
}

export function timeWindows(records, minutes) {
  if (![1, 5, 60].includes(minutes)) throw new RangeError("请选择 1、5 或 60 分钟窗口。");
  const windows = new Map(), width = minutes * 60000;
  for (const record of records) {
    const start = Math.floor(record.time / width) * width;
    if (!windows.has(start)) windows.set(start, { start, total: 0, clientErrors: 0, serverErrors: 0 });
    const window = windows.get(start);
    window.total++;
    if (record.status >= 500) window.serverErrors++;
    else if (record.status >= 400) window.clientErrors++;
  }
  return [...windows.values()].sort((a, b) => a.start - b.start);
}

export function aggregateSummary(data, minutes, sample) {
  const endpoints = groupEndpoints(data.records).map((g) => ({
    endpoint: g.key, total: g.total, errors: g.errors, statusCounts: Object.fromEntries(g.statuses),
  }));
  return {
    format: "opspilot-access-log-summary", schemaVersion: 1, source: sample ? "BUILT_IN_EXAMPLE" : "LOCAL_FILE",
    lines: data.lines, parsed: data.records.length, skipped: data.skipped, blank: data.blanks,
    windowMinutes: minutes, windows: timeWindows(data.records, minutes), endpoints,
  };
}
