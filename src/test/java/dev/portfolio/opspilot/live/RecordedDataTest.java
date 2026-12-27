package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.IntStream;
import org.assertj.core.data.TemporalUnitOffset;
import org.junit.jupiter.api.Test;

class RecordedDataTest {

  private static final Instant RECORDED = Instant.parse("2026-01-01T08:00:00Z");
  private final ObjectMapper json = new ObjectMapper()
    .registerModule(new JavaTimeModule())
    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

  private RecordedData data(String expected, Map<String, List<Double>> trends) {
    var signal = new SignalReader.Signal("pool_pending", "等待连接的线程", "个", 5.0, 1.0, SignalReader.State.BREACH, 0.0);
    var snapshot = new SignalReader.Snapshot("shop", RECORDED, List.of(signal), List.of("pool_pending"), List.of(), List.of(), List.of());
    var since = RECORDED.minusSeconds(180);
    var logs = new LogReader.Result(
      true, "", true, RECORDED.minusSeconds(900), 40, Map.of("ERROR", 12),
      List.of(new LogReader.TopError("连接超时", null, 10, 4, since, RECORDED), new LogReader.TopError("磁盘已满", null, 2, 2, since, RECORDED)),
      List.of(new LogReader.Line(since, "ERROR", "连接超时，等待 3000 ms", null))
    );
    return new RecordedData(
      new LiveCase("c1", "考题", "shop", expected, null, RECORDED, json.valueToTree(snapshot), json.valueToTree(logs), trends), json
    );
  }

  private static TemporalUnitOffset aMoment() {
    return within(5, ChronoUnit.SECONDS);
  }

  /** 录制时 3 分钟前开始的错误，回放时仍然是 3 分钟前。 */
  @Test
  void timesMoveToThePresentTogether() {
    var data = data("POOL_EXHAUSTION", null);
    assertThat(data.snapshot().collectedAt()).isCloseTo(Instant.now(), aMoment());
    assertThat(data.snapshot().signals().getFirst().value()).isEqualTo(5);
    assertThat(data.logs("", 10).topErrors().getFirst().firstSeen()).isCloseTo(Instant.now().minusSeconds(180), aMoment());
  }

  @Test
  void trendsAreCutToTheRequestedRange() {
    var values = new ArrayList<Double>(IntStream.rangeClosed(0, 30).mapToObj(i -> (double) i).toList());
    values.set(29, null);
    var data = data("POOL_EXHAUSTION", Map.of("pool_pending", values));
    var points = data.trend("pool_pending", 15).points();
    assertThat(points).extracting(SignalReader.TrendPoint::value).containsExactly(23.0, 24.0, 25.0, 26.0, 27.0, 28.0, null, 30.0);
    assertThat(points.getLast().timestamp()).isCloseTo(Instant.now(), aMoment());
    assertThat(points.getFirst().timestamp()).isCloseTo(Instant.now().minusSeconds(14 * 60), aMoment());
    assertThat(data.trend("pool_pending", 60).points()).hasSize(31);
  }

  /** 没有录制不能说成当时没有数据，历史故障也不能透露答案。 */
  @Test
  void whatWasNotRecordedIsSaidSo() {
    var data = data("POOL_EXHAUSTION", null);
    assertThatThrownBy(() -> data.trend("pool_pending", 30)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("没有录制");
    assertThatThrownBy(() -> data.trend("nope", 30)).hasMessageContaining("没有信号 nope");
    assertThat(data.pastIncidents("连接")).isEmpty();
  }

  @Test
  void logsCanBeSearchedByKeyword() {
    var data = data("POOL_EXHAUSTION", null);
    assertThat(data.logs("磁盘", 10).topErrors()).extracting(LogReader.TopError::message).containsExactly("磁盘已满");
    assertThat(data.logs("3000", 10).samples()).hasSize(1);
    assertThat(data.logs("网络", 10).note()).contains("没有匹配的日志");
  }

  @Test
  void unknownAnswersAreRejected() {
    assertThatThrownBy(() -> data("SLOW", null)).hasMessageContaining("考题 c1 的分类无效");
  }
}
