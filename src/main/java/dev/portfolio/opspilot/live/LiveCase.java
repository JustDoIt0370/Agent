package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;

/**
 * 一道考题：故障发生时录下的信号和日志，以及事后确认的原因。
 *
 * @param expected 正确的分类；几个故障同时发生、或原因不在内置分类里时为 UNKNOWN，此时转人工才是对的
 * @param mentions 结论里应该出现的内容，例如出错的接口；竖线分隔的写法任选其一，没有要求时为空
 * @param signals {@link SignalReader.Snapshot} 的 JSON
 * @param logs {@link LogReader.Result} 的 JSON
 * @param trends 各信号在录制前 60 分钟的数值，每 2 分钟一个，没有数据时为 null
 */
public record LiveCase(
  String id,
  String title,
  String service,
  String expected,
  List<String> mentions,
  Instant recordedAt,
  JsonNode signals,
  JsonNode logs,
  Map<String, List<Double>> trends
) {
  public LiveCase {
    mentions = mentions == null ? List.of() : List.copyOf(mentions);
    trends = trends == null ? Map.of() : trends;
    if (LiveCause.parse(expected).isEmpty()) throw new IllegalArgumentException("考题 " + id + " 的分类无效：" + expected);
  }

  /** 结论里没有出现的内容；有多种写法时返回第一种。 */
  List<String> missing(String summary) {
    return mentions
      .stream()
      .map(m -> m.split("\\|"))
      .filter(options -> Arrays.stream(options).noneMatch(summary::contains))
      .map(options -> options[0])
      .toList();
  }
}
