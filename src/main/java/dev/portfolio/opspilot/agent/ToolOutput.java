package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Bounds model-facing JSON; the evidence store always retains the complete observation. */
final class ToolOutput {

  static final int LIMIT = 4000;

  record View(String text, int originalChars, int returnedChars, boolean truncated) {}

  private final ObjectMapper json;
  private final int limit;

  ToolOutput(ObjectMapper json) {
    this(json, LIMIT);
  }

  ToolOutput(ObjectMapper json, int limit) {
    this.json = json;
    this.limit = limit;
  }

  View render(String id, JsonNode data) {
    ObjectNode envelope = json.createObjectNode().put("evidenceId", id);
    envelope.set("data", data);
    String full = envelope.toString();
    if (full.length() <= limit) return new View(full, full.length(), full.length(), false);
    envelope.put("truncated", true);
    envelope.put(
      "notice",
      "仅显示摘要与部分数据；完整原始证据已保存，不得把未展示内容视为不存在。重复查询不会刷新快照。"
    );
    envelope.set("summary", summary(data));
    int width = 8;
    do {
      envelope.set("data", preview(data, width, 180, 0));
      if (envelope.toString().length() <= limit) break;
      width /= 2;
    } while (width > 0);
    if (envelope.toString().length() > limit) envelope.set("data", json.createObjectNode());
    String result = envelope.toString();
    return new View(result, full.length(), result.length(), true);
  }

  private JsonNode preview(JsonNode node, int width, int textLimit, int depth) {
    if (node.isTextual()) return TextNode.valueOf(shorten(node.asText(), textLimit));
    if (depth >= 5 && node.isContainerNode()) return TextNode.valueOf("…");
    if (node.isArray()) {
      ArrayNode result = json.createArrayNode();
      for (int i = 0; i < Math.min(width, node.size()); i++) result.add(
        preview(node.get(i), width, textLimit, depth + 1)
      );
      return result;
    }
    if (node.isObject()) {
      ObjectNode result = json.createObjectNode();
      node.fields().forEachRemaining(e -> result.set(e.getKey(), preview(e.getValue(), width, textLimit, depth + 1)));
      return result;
    }
    return node;
  }

  private JsonNode summary(JsonNode data) {
    var counts = new TreeMap<String, Integer>();
    var errors = new TreeMap<String, Integer>();
    var times = new ArrayList<String>();
    scan(data, "$", counts, errors, times);
    ObjectNode result = json.createObjectNode();
    result.put("itemCount", data.isArray() ? data.size() : 1);
    result.set("arrayCounts", json.valueToTree(counts));
    times.sort(java.util.Comparator.comparing(java.time.Instant::parse));
    result.put("timeFrom", times.isEmpty() ? null : times.getFirst());
    result.put("timeTo", times.isEmpty() ? null : times.getLast());
    var top = errors
      .entrySet()
      .stream()
      .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
      .limit(3)
      .map(e -> Map.of("error", shorten(e.getKey(), 160), "count", e.getValue()))
      .toList();
    result.set("topErrors", json.valueToTree(top));
    result.put("scope", "统计仅覆盖此次工具返回；空 Top 错误不代表整个服务无错误");
    return result;
  }

  private void scan(
    JsonNode node,
    String path,
    Map<String, Integer> counts,
    Map<String, Integer> errors,
    List<String> times
  ) {
    if (node.isArray()) {
      counts.merge(path, node.size(), Integer::sum);
      node.forEach(n -> scan(n, path + "[]", counts, errors, times));
    } else if (node.isObject()) {
      for (String key : List.of("timestamp", "startedAt", "collectedAt")) {
        if (node.path(key).isTextual()) times.add(node.path(key).asText());
      }
      String outcome = node.path("outcome").asText();
      if (!outcome.isBlank() && !outcome.equals("OK")) errors.merge(outcome, 1, Integer::sum);
      if (node.path("level").asText().equals("ERROR")) {
        errors.merge(node.path("message").asText(), 1, Integer::sum);
      }
      node.fields().forEachRemaining(e -> scan(e.getValue(), path + "." + e.getKey(), counts, errors, times));
    }
  }

  static String shorten(String text, int limit) {
    return text == null ? "" : text.substring(0, Math.min(text.length(), limit));
  }
}
