package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.time.*;
import java.util.*;

/**
 * 用录制的数据回答查询。时间整体平移到现在，这样“3 分钟前开始报错”在回放时仍然是 3 分钟前。
 */
final class RecordedData implements LiveData {

  private final LiveCase item;
  private final ObjectMapper json;
  private final Duration shift;

  RecordedData(LiveCase item, ObjectMapper json) {
    this.item = item;
    this.json = json;
    this.shift = Duration.between(item.recordedAt(), Instant.now());
  }

  @Override
  public void requireAvailable() {}

  @Override
  public SignalReader.Snapshot snapshot() {
    return read(item.signals(), SignalReader.Snapshot.class);
  }

  @Override
  public SignalReader.Trend trend(String signal, int minutes) {
    var definition = snapshot().signals().stream().filter(s -> s.id().equals(signal)).findFirst()
      .orElseThrow(() -> new IllegalArgumentException("录制的数据里没有信号 " + signal));
    if (!Set.of(15, 30, 60).contains(minutes)) throw new IllegalArgumentException("minutes 只能为 15、30 或 60");
    var values = item.trends().get(signal);
    // 没有录制和当时没有数据是两回事，不能返回空趋势。
    if (values == null) throw new IllegalArgumentException("没有录制信号 " + signal + " 的趋势，请根据已有证据判断");
    int step = 2;
    var now = item.recordedAt().plus(shift);
    var points = new ArrayList<SignalReader.TrendPoint>();
    for (int back = Math.min(minutes / step, values.size() - 1); back >= 0; back--) {
      points.add(new SignalReader.TrendPoint(now.minus(Duration.ofMinutes((long) back * step)), values.get(values.size() - 1 - back)));
    }
    return new SignalReader.Trend(item.service(), signal, definition.title(), definition.unit(), minutes, points);
  }

  /** 只录了汇总和样例，关键词在它们中间查找。 */
  @Override
  public LogReader.Result logs(String keyword, int limit) {
    var all = read(item.logs(), LogReader.Result.class);
    String needle = keyword.strip().toLowerCase(Locale.ROOT);
    if (needle.isEmpty()) return all;
    var errors = all.topErrors().stream().filter(e -> e.message().toLowerCase(Locale.ROOT).contains(needle)).toList();
    var samples = all.samples().stream().filter(l -> (l.level() + " " + l.message()).toLowerCase(Locale.ROOT).contains(needle)).limit(limit).toList();
    String note = all.note();
    if (errors.isEmpty() && samples.isEmpty()) note = all.scannedLines() == 0 ? LogReader.SILENT : LogReader.UNMATCHED;
    return new LogReader.Result(all.configured(), note, all.timeFiltered(), all.coveredFrom(), samples.size(), all.levels(), errors, samples);
  }

  /** 历史故障里可能就有这道题的答案，回放时不提供。 */
  @Override
  public List<IncidentReviews.PastIncident> pastIncidents(String query) {
    return List.of();
  }

  private <T> T read(JsonNode node, Class<T> type) {
    try {
      return json.treeToValue(shifted(node), type);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("考题 " + item.id() + " 的数据无法读取", e);
    }
  }

  private JsonNode shifted(JsonNode node) {
    if (node.isObject()) {
      var result = json.createObjectNode();
      node.fields().forEachRemaining(e -> result.set(e.getKey(), shifted(e.getValue())));
      return result;
    }
    if (node.isArray()) {
      var result = json.createArrayNode();
      node.forEach(n -> result.add(shifted(n)));
      return result;
    }
    if (!node.isTextual() || !node.asText().matches("\\d{4}-\\d\\d-\\d\\dT[\\d:.]+(Z|[+-]\\d\\d:\\d\\d)")) return node;
    return TextNode.valueOf(Instant.parse(node.asText()).plus(shift).toString());
  }
}
