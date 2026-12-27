package dev.portfolio.opspilot.live;

import static dev.portfolio.opspilot.live.LiveInspector.Level.*;
import static org.assertj.core.api.Assertions.*;

import java.time.*;
import java.util.*;
import java.util.function.IntToDoubleFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LiveInspectorTest {

  private static List<Double> day(IntToDoubleFunction value) {
    return IntStream.range(0, 48).mapToDouble(value).boxed().toList();
  }

  private static SignalReader.Daily signal(String id, String unit, Double threshold, IntToDoubleFunction yesterday, IntToDoubleFunction today) {
    return new SignalReader.Daily(id, id, unit, threshold, day(yesterday), day(today));
  }

  private static List<String> examine(boolean alerted, SignalReader.Daily... signals) {
    return examine(Set.of(), alerted, signals);
  }

  private static List<String> examine(Set<String> breaches, boolean alerted, SignalReader.Daily... signals) {
    var all = new ArrayList<>(List.of(signals));
    if (all.stream().noneMatch(s -> s.id().equals("up"))) all.add(signal("up", "0/1", 1.0, i -> 1, i -> 1));
    if (all.stream().noneMatch(s -> s.id().equals("error_ratio"))) all.add(signal("error_ratio", "ratio", 0.01, i -> 0, i -> 0));
    return LiveInspector.examine(all, breaches, alerted).stream().map(f -> f.level() + " " + f.text()).toList();
  }

  @Test
  void steadyMemoryGrowthIsProjectedButNoiseIsNot() {
    // 一天从 50% 涨到 73.5%，每半小时 0.5%，还差 11.5%。
    assertThat(examine(false, signal("heap_after_gc", "ratio", 0.85, i -> 0.5, i -> 0.5 + i * 0.005))).singleElement().asString()
      .startsWith("WATCH heap_after_gc持续上涨，现在 73.5%").contains("约 12 小时后达到阈值 85.0%");
    assertThat(examine(false, signal("heap_after_gc", "ratio", 0.85, i -> 0.5, i -> i % 2 == 0 ? 0.45 : 0.6))).isEmpty();
    // 涨得很慢，三天内到不了阈值。
    assertThat(examine(false, signal("heap_after_gc", "ratio", 0.85, i -> 0.5, i -> 0.5 + i * 0.0005))).isEmpty();
  }

  @Test
  void thresholdsCrossedWithoutAnyAlertAreReported() {
    var errors = signal("error_ratio", "ratio", 0.01, i -> 0, i -> i >= 10 && i < 13 ? 0.04 : 0);
    assertThat(examine(false, errors)).containsExactly("WATCH error_ratio越过阈值 1.0%，累计不超过 1.5 小时，最高 4.0%，期间没有收到告警");
    assertThat(examine(true, errors)).singleElement().asString().endsWith("最高 4.0%");
  }

  /** 走势的每个点是 30 分钟的平均，是否还在发生由此刻的信号决定。 */
  @Test
  void whatIsStillHappeningComesFirst() {
    var errors = signal("error_ratio", "ratio", 0.01, i -> 0, i -> i >= 10 && i < 13 ? 0.04 : 0);
    var slow = signal("mean_latency_ms", "ms", 500.0, i -> 50, i -> i > 45 ? 900 : 50);
    assertThat(examine(Set.of("mean_latency_ms"), true, errors, slow)).first().asString()
      .startsWith("BAD 正在发生：mean_latency_ms越过阈值 500 ms，累计不超过 1 小时");
    // 最后半小时的平均值越界，但现在已经恢复。
    assertThat(examine(true, slow)).singleElement().asString().startsWith("WATCH mean_latency_ms越过阈值");
    // 刚开始的异常还没有反映到平均值里。
    assertThat(examine(Set.of("error_ratio"), false, signal("error_ratio", "ratio", 0.01, i -> 0, i -> 0))).containsExactly(
      "BAD 正在发生：error_ratio刚刚越过阈值 1.0%"
    );
  }

  @Test
  void comparesWithYesterdayAndWarnsBeforeTheThreshold() {
    assertThat(examine(false, signal("mean_latency_ms", "ms", 500.0, i -> 150, i -> 300))).containsExactly(
      "WATCH mean_latency_ms多数时间在 300 ms，前一天是 150 ms（阈值 500 ms）"
    );
    assertThat(examine(false, signal("mean_latency_ms", "ms", 500.0, i -> 150, i -> i == 7 ? 430 : 150))).containsExactly(
      "WATCH mean_latency_ms最高到 430 ms，接近阈值 500 ms"
    );
    // 数值很小时翻倍也不算异常；前一天数据不足时不比较；偶尔排队不算结论。
    assertThat(examine(false, signal("mean_latency_ms", "ms", 500.0, i -> 1, i -> 5))).isEmpty();
    assertThat(examine(false, new SignalReader.Daily("mean_latency_ms", "x", "ms", 500.0, List.of(1.0), day(i -> 300)))).isEmpty();
    assertThat(examine(false, signal("pool_pending", "个", 1.0, i -> 0, i -> 3))).isEmpty();
  }

  @Test
  void repeatedRestartsAndOutagesAreCounted() {
    assertThat(examine(false, signal("recent_starts", "个", null, i -> 0, i -> i % 10 == 0 ? 1 : 0))).singleElement().asString()
      .contains("启动了 5 次实例，前一天 0 次");
    assertThat(examine(false, signal("recent_starts", "个", null, i -> i % 12 == 0 ? 1 : 0, i -> i % 10 == 0 ? 1 : 0))).isEmpty();
    // 半小时里停了 10 分钟，另外半小时全停。
    var down = signal("up", "0/1", 1.0, i -> 1, i -> i == 5 ? 0.6667 : i == 6 ? 0 : 1);
    assertThat(examine(true, down)).containsExactly("WATCH 至少一个实例不可达，累计约 40 分钟");
    assertThat(examine(Set.of("up"), true, signal("up", "0/1", 1.0, i -> 1, i -> 1))).containsExactly("BAD 正在发生：至少一个实例不可达，累计约 1 分钟");
    // 偶尔一次抓取失败不算停机。
    assertThat(examine(true, signal("up", "0/1", 1.0, i -> 1, i -> i == 5 ? 0.99 : 1))).isEmpty();
  }

  @Test
  void missingDataIsNotReportedAsNormal() {
    var nothing = new SignalReader.Daily("up", "up", "0/1", 1.0, List.of(), List.of());
    assertThat(LiveInspector.examine(List.of(nothing), Set.of(), false)).singleElement().extracting(LiveInspector.Finding::level).isEqualTo(NO_DATA);
    // 能抓取到实例，但指标名称不对或整天没有请求，不能说成正常。
    var up = signal("up", "0/1", 1.0, i -> 1, i -> 1);
    var blind = new SignalReader.Daily("error_ratio", "x", "ratio", 0.01, List.of(), List.of());
    assertThat(LiveInspector.examine(List.of(up, blind), Set.of(), false)).singleElement()
      .satisfies(f -> assertThat(f.level() + f.text()).startsWith("NO_DATA").contains("http_server_requests"));
    assertThat(LiveInspector.examine(List.of(up, blind, signal("request_rate", "req/s", null, i -> 0, i -> 0)), Set.of(), false)).singleElement()
      .satisfies(f -> assertThat(f.level() + f.text()).startsWith("NO_DATA").contains("没有收到请求"));
    var down = signal("up", "0/1", 1.0, i -> 1, i -> 0);
    assertThat(LiveInspector.examine(List.of(down, blind), Set.of("up"), true)).singleElement()
      .satisfies(f -> assertThat(f.text()).isEqualTo("正在发生：至少一个实例不可达，累计约 24 小时"));
    // 中间缺一段数据不影响判断。
    var gaps = new ArrayList<>(day(i -> 100));
    Collections.fill(gaps.subList(5, 20), null);
    assertThat(examine(false, new SignalReader.Daily("mean_latency_ms", "x", "ms", 500.0, day(i -> 100), gaps))).isEmpty();
  }

  @Test
  void runsAtTheSameLocalTimeEveryDay() {
    var nine = LocalTime.of(9, 0);
    var zone = ZoneId.of("Asia/Shanghai");
    assertThat(LiveInspector.untilNext(nine, ZonedDateTime.of(2026, 12, 23, 8, 0, 0, 0, zone))).isEqualTo(Duration.ofHours(1));
    assertThat(LiveInspector.untilNext(nine, ZonedDateTime.of(2026, 12, 23, 9, 0, 0, 0, zone))).isEqualTo(Duration.ofDays(1));
    // 夏令时开始的那天只有 23 小时。
    assertThat(LiveInspector.untilNext(nine, ZonedDateTime.of(2026, 3, 7, 9, 0, 0, 0, ZoneId.of("America/New_York")))).isEqualTo(Duration.ofHours(23));
  }

  @Test
  void inspectionTimeAcceptsWhatYamlMakesOfIt() {
    assertThat(settings("09:00")).isEqualTo("09:00");
    // YAML 把没有加引号的 10:30 读成 630。
    assertThat(settings("630")).isEqualTo("10:30");
    assertThat(settings("9:05")).isEqualTo("09:05");
    assertThat(settings(null)).isEmpty();
    assertThatThrownBy(() -> settings("25:00")).hasMessageContaining("inspection-time");
  }

  private static String settings(String time) {
    return new LiveSettings(List.of(), "", "", "", null, null, time, "", null).inspectionTime();
  }
}
