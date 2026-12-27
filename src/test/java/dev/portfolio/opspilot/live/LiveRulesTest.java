package dev.portfolio.opspilot.live;

import static dev.portfolio.opspilot.live.LiveCause.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Investigation;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.junit.jupiter.api.Test;

class LiveRulesTest {

  @Test
  void separatesRootCauseFromSecondaryQueueing() {
    assertThat(classify("pool_pending", "pool_timeouts")).isEqualTo(POOL_EXHAUSTION);
    assertThat(classify("pool_pending", "connection_hold_ms", "error_ratio")).isEqualTo(SLOW_DATABASE);
    assertThat(classify("downstream_error_ratio", "error_ratio")).isEqualTo(DOWNSTREAM_FAILURE);
    assertThat(classify("heap_after_gc", "cpu_usage")).isEqualTo(JVM_MEMORY_PRESSURE);
    assertThat(classify("cpu_usage", "mean_latency_ms")).isEqualTo(CPU_SATURATION);
    assertThat(classify("pool_disconnected", "pool_pending", "pool_timeouts", "error_ratio")).isEqualTo(DATABASE_UNREACHABLE);
  }

  /** 少了一个实例，剩下的可能忙不过来；数据库或下游同时出故障则是另一回事，不能被它盖住。 */
  @Test
  void unreachableInstanceExplainsOverloadButNotOtherFaults() {
    assertThat(classify("up", "error_ratio", "pool_pending", "cpu_usage")).isEqualTo(INSTANCE_DOWN);
    assertThat(classify("up", "pool_disconnected", "error_ratio")).isEqualTo(UNKNOWN);
    assertThat(classify("up", "downstream_error_ratio")).isEqualTo(UNKNOWN);
  }

  @Test
  void refusesToGuessIndependentOrUnexplainedAnomalies() {
    assertThat(classify("connection_hold_ms", "downstream_error_ratio")).isEqualTo(UNKNOWN);
    assertThat(classify("mean_latency_ms")).isEqualTo(UNKNOWN);
    // 下游只是变慢、没有失败，解释不了 5xx。
    assertThat(classify("downstream_mean_ms")).isEqualTo(DOWNSTREAM_FAILURE);
    assertThat(classify("downstream_mean_ms", "error_ratio")).isEqualTo(UNKNOWN);
  }

  /** 其他资源都正常时，5xx 才归到应用自身；日志里没有对应的错误就转人工。 */
  @Test
  void serverErrorsAreBlamedOnTheApplicationOnlyWithLoggedExceptions() {
    assertThat(classify("error_ratio")).isEqualTo(APPLICATION_ERROR);
    assertThat(classify("error_ratio", "connection_hold_ms")).isEqualTo(SLOW_DATABASE);
    assertThat(LiveRules.classify(Set.of("error_ratio"), Set.of(), false)).isEqualTo(UNKNOWN);
  }

  @Test
  void missingCoreSignalsAreNotHealthy() {
    assertThat(LiveRules.classify(Set.of(), Set.of("pool_pending"), false)).isEqualTo(HEALTHY);
    assertThat(LiveRules.classify(Set.of(), Set.of("error_ratio"), false)).isEqualTo(UNKNOWN);
  }

  @Test
  void conclusionNamesTheSourceTheOngoingErrorAndPastResolution() throws Exception {
    var first = Instant.now().minus(3, ChronoUnit.MINUTES);
    String summary = summary(
      """
      {"signals":[
        {"id":"error_ratio","title":"HTTP 5xx 比例","unit":"ratio","value":0.06,"threshold":0.01,"earlier":0.0},
        {"id":"connection_hold_ms","title":"单次占用连接时间","unit":"ms","value":450,"threshold":200,"earlier":null},
        {"id":"recent_starts","title":"30 分钟内启动的实例","unit":"个","value":1,"threshold":null}],
       "breaches":["error_ratio","connection_hold_ms"],"missing":[],"rising":[],
       "hotspots":[{"signal":"error_ratio","by":"接口","name":"GET /orders/{id}","value":0.12,"perSecond":10}]}""",
      "{\"scannedLines\":60,\"coveredFrom\":\"" + first.minus(12, ChronoUnit.MINUTES) + "\",\"topErrors\":[{\"message\":\"Failed to obtain JDBC Connection\",\"location\":\"shop.OrderDao.find(OrderDao.java:42)\",\"count\":40,\"recent\":9,\"firstSeen\":\"" + first + "\"}]}",
      "[{\"actualCause\":\"SLOW_DATABASE\",\"resolution\":\"加索引\",\"reviewedAt\":\"2026-12-01T02:00:00Z\"}]"
    );
    assertThat(summary.lines()).containsExactly(
      "单次占用数据库连接的时间过长，优先排查慢查询、锁等待和长事务。",
      "越界信号：HTTP 5xx 比例 6.0%（阈值 1.0%，1 小时前 0.0%）；单次占用连接时间 450 ms（阈值 200 ms）。",
      "主要来源：接口 GET /orders/{id}（HTTP 5xx 比例 12.0%）。",
      "近期变化：有 1 个实例在 30 分钟内启动过，请核对是否与发布或重启有关。",
      "最近 2 分钟最多的错误（9 次，" + LiveRules.CLOCK.format(first.atZone(java.time.ZoneId.systemDefault())) + " 首次出现）：Failed to obtain JDBC Connection",
      "代码位置：shop.OrderDao.find(OrderDao.java:42)",
      "历史相似故障：2026-12-01 确认为“数据库慢”，处理方式：加索引"
    );
  }

  /** 读到的日志从头就有这个错误时，第一条不是故障开始的时间。 */
  @Test
  void errorsAsOldAsTheLogAreNotGivenAStartTime() throws Exception {
    var from = Instant.now().minus(15, ChronoUnit.MINUTES);
    String summary = summary(
      "{\"signals\":[],\"breaches\":[],\"missing\":[],\"rising\":[],\"hotspots\":[]}",
      "{\"scannedLines\":60,\"coveredFrom\":\"" + from + "\",\"topErrors\":[{\"message\":\"stock returned 503\",\"count\":40,\"recent\":9,\"firstSeen\":\"" + from.plusSeconds(2) + "\"}]}",
      "[]"
    );
    assertThat(summary).contains("最近 2 分钟最多的错误（9 次，15 分钟前就已出现）：stock returned 503");
  }

  /** 下游失败 3%，没有达到 5% 的阈值，但本服务的 5xx 已经越界。 */
  @Test
  void sourcesOfACauseBelowItsThresholdAreNamedToo() throws Exception {
    String summary = summary(
      """
      {"signals":[
        {"id":"error_ratio","title":"HTTP 5xx 比例","unit":"ratio","value":0.03,"threshold":0.01,"earlier":0.0},
        {"id":"downstream_error_ratio","title":"下游失败比例","unit":"ratio","value":0.03,"threshold":0.05,"earlier":0.0}],
       "breaches":["error_ratio"],"missing":[],"rising":["downstream_error_ratio"],
       "hotspots":[{"signal":"error_ratio","by":"接口","name":"GET /orders/{id}","value":0.03,"perSecond":10},
         {"signal":"downstream_error_ratio","by":"下游","name":"stock GET /stock/{id}","value":0.03,"perSecond":10}]}""",
      "{\"scannedLines\":60,\"topErrors\":[]}",
      "[]"
    );
    assertThat(summary.lines()).containsExactly(
      "下游有少量请求失败，比例还没有越过阈值，但已经能解释本服务的 5xx。",
      "越界信号：HTTP 5xx 比例 3.0%（阈值 1.0%，1 小时前 0.0%）。",
      "主要来源：接口 GET /orders/{id}（HTTP 5xx 比例 3.0%）；下游 stock GET /stock/{id}（下游失败比例 3.0%）。",
      "近期变化：下游失败比例 3.0%，1 小时前 0.0%。",
      "日志：最近 2 分钟没有 ERROR。"
    );
  }

  @Test
  void errorsThatAlreadyStoppedAreNotBlamed() throws Exception {
    String summary = summary(
      "{\"signals\":[],\"breaches\":[],\"missing\":[],\"rising\":[],\"hotspots\":[]}",
      "{\"scannedLines\":900,\"topErrors\":[{\"message\":\"stock returned 503\",\"count\":900,\"recent\":0}]}",
      "[]"
    );
    assertThat(summary).contains("最近 2 分钟没有 ERROR").doesNotContain("503");
  }

  /** 日志读不到时不能写成“没有 ERROR”；实例已经不可达时，也不必再列出因此缺少的数据。 */
  @Test
  void stoppedInstanceIsNamedAndUnreadableLogsAreReported() throws Exception {
    String summary = summary(
      """
      {"signals":[
        {"id":"up","title":"实例状态（最差的一个）","unit":"0/1","value":0,"threshold":1},
        {"id":"heap_after_gc","title":"GC 后堆占用","unit":"ratio","value":null,"threshold":0.85}],
       "breaches":["up"],"missing":["heap_after_gc"],"rising":[],
       "hotspots":[{"signal":"up","by":"实例","name":"10.0.0.8:8080","value":0}]}""",
      "{\"scannedLines\":0,\"note\":\"日志文件无法读取\",\"topErrors\":[]}",
      "[]"
    );
    assertThat(summary.lines()).containsExactly(
      "Prometheus 无法抓取至少一个实例，服务可能已退出或网络不通。",
      "越界信号：至少一个实例不可达。",
      "主要来源：实例 10.0.0.8:8080（不可达）。",
      "日志：日志文件无法读取。"
    );
  }

  /** 同一个分类，排查方向可能完全不同，由数据决定。 */
  @Test
  void adviceDependsOnTheNumbersBehindTheSameCause() throws Exception {
    assertThat(advice(Map.of("pool_pending", 6.0, "pool_max", 10.0, "pool_unreturned", 8.1))).contains("约 8 个连接", "连接泄漏");
    assertThat(advice(Map.of("pool_pending", 6.0, "pool_max", 10.0, "pool_unreturned", 1.2))).contains("突发流量").doesNotContain("泄漏");
    assertThat(advice(Map.of("cpu_usage", 0.97, "process_cpu", 0.9))).contains("主要由本服务占用");
    assertThat(advice(Map.of("cpu_usage", 0.97, "process_cpu", 0.05))).contains("只占用了 5.0%", "其他进程");
    assertThat(advice(Map.of("connection_hold_ms", 900.0, "downstream_error_ratio", 0.5))).contains("数据库慢、下游异常", "分别排查");
    // 没有请求时错误率算不出来，不是采集出了问题。
    assertThat(advice(Map.of("request_rate", 0.0))).contains("没有收到请求");
    assertThat(advice(Map.of())).contains("检查指标采集");
  }

  /** 除连接池上限等参考值外，给出的信号都算越界。 */
  private static String advice(Map<String, Double> values) throws Exception {
    var signals = values.entrySet().stream().map(e -> Map.of("id", e.getKey(), "title", e.getKey(), "unit", "ratio", "value", e.getValue(), "threshold", 1)).toList();
    var breaches = values.keySet().stream().filter(id -> !Set.of("pool_max", "pool_unreturned", "process_cpu", "request_rate").contains(id)).toList();
    var missing = breaches.isEmpty() ? List.of("error_ratio", "mean_latency_ms") : List.of();
    var snapshot = Map.of("signals", signals, "breaches", breaches, "missing", missing, "rising", List.of(), "hotspots", List.of());
    return summary(new ObjectMapper().writeValueAsString(snapshot), "{\"scannedLines\":0,\"note\":\"未接入\"}", "[]").lines().findFirst().orElseThrow();
  }

  private static String summary(String signals, String logs, String past) throws Exception {
    var json = new ObjectMapper();
    var evidence = new ArrayList<Investigation.Evidence>();
    for (var entry : List.of(
      Map.entry("get_service_signals", signals),
      Map.entry("query_service_logs", logs),
      Map.entry("search_runbooks", "[]"),
      Map.entry("search_past_incidents", past)
    )) evidence.add(new Investigation.Evidence("EV-00" + (evidence.size() + 1), entry.getKey(), Instant.now(), json.readTree(entry.getValue())));
    var finish = new LiveRules(json).next(List.of(), evidence).message().getToolCalls().getFirst();
    assertThat(finish.name()).isEqualTo("finish_diagnosis");
    return json.readTree(finish.arguments()).path("summary").asText();
  }

  private static LiveCause classify(String... breaches) {
    return LiveRules.classify(Set.of(breaches), Set.of(), true);
  }
}
