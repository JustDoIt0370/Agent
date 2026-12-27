package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.*;

class SignalReaderTest {

  LiveFixture prometheus;

  @BeforeEach
  void start() throws Exception {
    prometheus = new LiveFixture();
  }

  @AfterEach
  void stop() {
    prometheus.close();
  }

  private SignalReader.Snapshot snapshot() {
    return prometheus.reader().snapshot(LiveFixture.service(""));
  }

  private static Map<String, String> endpoint(String uri) {
    return Map.of("method", "GET", "uri", uri);
  }

  @Test
  void namesOnlySourcesThatAreAbnormalThemselves() {
    prometheus.values.put("error_ratio", 0.06);
    prometheus.sources.put("error_ratio", List.of(
      new LiveFixture.Source(endpoint("/orders/{id}"), 0.12),
      new LiveFixture.Source(endpoint("/health"), 0.002)
    ));
    var hotspots = snapshot().hotspots();
    assertThat(hotspots).extracting(SignalReader.Hotspot::name).containsExactly("GET /orders/{id}");
    assertThat(hotspots.getFirst()).extracting("by", "value", "perSecond").containsExactly("接口", 0.12, LiveFixture.PER_SECOND);
  }

  @Test
  void keepsTheBiggestSourceWhenNoneIsAbnormalAlone() {
    prometheus.values.put("error_ratio", 0.011);
    prometheus.sources.put("error_ratio", List.of(
      new LiveFixture.Source(endpoint("/a"), 0.004),
      new LiveFixture.Source(endpoint("/b"), 0.009)
    ));
    assertThat(snapshot().hotspots()).extracting(SignalReader.Hotspot::name).containsExactly("GET /b");
  }

  @Test
  void addsTheSlowestEndpointOnlyWhenNoEndpointIsAlreadyNamed() {
    prometheus.sources.put("mean_latency_ms", List.of(new LiveFixture.Source(endpoint("/orders"), 300)));
    prometheus.sources.put("error_ratio", List.of(new LiveFixture.Source(endpoint("/pay"), 0.5)));
    prometheus.values.put("connection_hold_ms", 450.0);
    assertThat(snapshot().hotspots()).extracting(SignalReader.Hotspot::name).containsExactly("GET /orders");
    prometheus.values.put("error_ratio", 0.5);
    assertThat(snapshot().hotspots()).extracting(SignalReader.Hotspot::name).containsExactly("GET /pay");
  }

  /** 根因可能还没有越界，只是明显升高，同样要指出来源；没有异常时不必多查。 */
  @Test
  void namesTheSourceOfRisingSignalsWhenSomethingIsAbnormal() {
    prometheus.earlier.put("downstream_error_ratio", 0.0);
    prometheus.values.put("downstream_error_ratio", 0.03);
    prometheus.sources.put("downstream_error_ratio", List.of(
      new LiveFixture.Source(Map.of("client_name", "stock", "method", "GET", "uri", "/stock/{id}"), 0.03)
    ));
    assertThat(snapshot().rising()).containsExactly("downstream_error_ratio");
    assertThat(snapshot().hotspots()).isEmpty();
    prometheus.values.put("error_ratio", 0.03);
    assertThat(snapshot().hotspots()).extracting(SignalReader.Hotspot::name).containsExactly("stock GET /stock/{id}");
  }

  @Test
  void splitsByInstanceOnlyWhenThereAreSeveral() {
    prometheus.values.put("mean_latency_ms", 900.0);
    prometheus.sources.put("mean_latency_ms", List.of(new LiveFixture.Source(Map.of("instance", "10.0.0.2:8080"), 1700)));
    assertThat(snapshot().hotspots()).isEmpty();
    prometheus.values.put("instances", 3.0);
    assertThat(snapshot().hotspots()).extracting(SignalReader.Hotspot::by).containsExactly("实例");
  }

  @Test
  void comparesWithOneHourAgoAndReportsSharpRises() {
    prometheus.earlier.putAll(Map.of("mean_latency_ms", 40.0, "downstream_mean_ms", 1.0, "pool_active", 1.0));
    prometheus.values.putAll(Map.of("mean_latency_ms", 300.0, "downstream_mean_ms", 5.0, "pool_active", 9.0));
    var snapshot = snapshot();
    // 5 ms 离阈值还很远，活跃连接数平时就会波动，都不算明显升高。
    assertThat(snapshot.rising()).containsExactly("mean_latency_ms");
    assertThat(snapshot.breaches()).isEmpty();
    var signals = new HashMap<String, SignalReader.Signal>();
    snapshot.signals().forEach(s -> signals.put(s.id(), s));
    assertThat(signals.get("mean_latency_ms").earlier()).isEqualTo(40.0);
    assertThat(signals.get("error_ratio").earlier()).isNull();
  }

  /** 信号之间共用指标，读错一个就会把结论带偏；每个信号都应该取到自己的数值。 */
  @Test
  void everySignalReadsItsOwnExpression() {
    int next = 1;
    for (String id : SignalReader.ids()) prometheus.values.put(id, (double) next++);
    assertThat(snapshot().signals()).extracting(SignalReader.Signal::id).doesNotHaveDuplicates().hasSize(next - 1);
    for (var signal : snapshot().signals()) assertThat(signal.value()).as(signal.id()).isEqualTo(prometheus.values.get(signal.id()));
  }

  /** 与单个连接池的上限比较，所以取最严重的一个；几个实例加起来会误报泄漏。 */
  @Test
  void unreturnedConnectionsAreCountedPerPool() {
    snapshot();
    assertThat(prometheus.queries).anyMatch(q -> q.startsWith("max(clamp_min(")).noneMatch(q -> q.startsWith("sum(clamp_min("));
  }

  @Test
  void repeatedPageRefreshesShareOneReading() {
    var reader = prometheus.reader();
    reader.recent(LiveFixture.service(""));
    int queries = prometheus.queries.size();
    reader.recent(LiveFixture.service(""));
    assertThat(prometheus.queries).hasSize(queries);
  }

  @Test
  void trendKeepsMissingTimesInsteadOfJoiningTheValuesAroundThem() {
    prometheus.earlier.put("error_ratio", 0.2);
    prometheus.values.put("error_ratio", 0.4);
    var points = prometheus.reader().trend(LiveFixture.service(""), "error_ratio", 15).points();
    assertThat(points).hasSize(31);
    assertThat(points.getFirst().value()).isEqualTo(0.2);
    assertThat(points.getLast().value()).isEqualTo(0.4);
    assertThat(points.subList(1, 30)).allMatch(p -> p.value() == null);
    prometheus.earlier.clear();
    prometheus.values.clear();
    assertThat(prometheus.reader().trend(LiveFixture.service(""), "error_ratio", 15).points()).isEmpty();
  }
}
