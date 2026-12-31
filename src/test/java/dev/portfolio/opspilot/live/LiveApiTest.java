package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.eval.MockGateway;
import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

/** 从接口到诊断结论的完整路径；Prometheus 为本地模拟服务，不访问外网。 */
@SpringBootTest(
  properties = {
    "spring.datasource.url=jdbc:h2:mem:live-api",
    "agent.api-key=",
    "live.webhook-token=test-token",
    "live.services[0].name=shop",
    "live.services[0].job=shop-job",
    "live.services[1].name=pay",
    "live.services[1].log-file=/var/log/private/pay.log",
    "live.services[2].name=cart",
    "live.services[3].name=stock",
    "live.services[4].name=mail",
    "live.services[5].name=user",
    "live.settle-seconds=1",
    "live.notification.channel=WECOM",
  }
)
@AutoConfigureMockMvc
class LiveApiTest {

  static final LiveFixture prometheus;
  static final RobotFixture robot;

  static {
    try {
      prometheus = new LiveFixture();
      robot = new RobotFixture();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("telemetry.prometheus.base-url", prometheus::url);
    registry.add("live.notification.url", robot::url);
  }

  @Autowired
  MockMvc http;

  @Autowired
  ObjectMapper json;

  @Autowired
  AgentEngine engine;

  @Autowired
  LiveScopes scopes;

  @Autowired
  DocumentStore store;

  @Autowired
  LiveDesk desk;

  @BeforeEach
  void reset() {
    prometheus.broken = false;
    prometheus.healthy();
    prometheus.queries.clear();
    robot.received.clear();
  }

  @AfterAll
  static void stop() {
    prometheus.close();
    robot.close();
  }

  private LiveScope scope() {
    return scopes.open("shop");
  }

  private String body(String path, int expected) throws Exception {
    return http.perform(get("/api" + path)).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
  }

  private Investigation diagnose() throws Exception {
    var body = http
      .perform(
        post("/api/live/investigations")
          .contentType(MediaType.APPLICATION_JSON)
          .content("{\"service\":\"shop\",\"mode\":\"BASELINE\",\"question\":\"检查\"}")
      )
      .andExpect(status().isOk())
      .andReturn();
    return await(json.readTree(body.getResponse().getContentAsByteArray()).path("id").asText());
  }

  private Investigation await(String id) throws Exception {
    for (int i = 0; i < 100; i++) {
      var body = http.perform(get("/api/investigations/" + id)).andReturn().getResponse().getContentAsByteArray();
      var run = json.readValue(body, Investigation.class);
      if (Set.of("COMPLETED", "FAILED").contains(run.status())) return run;
      Thread.sleep(50);
    }
    throw new AssertionError("调查未在预期时间内结束");
  }

  private int alert(String token, String state, String fingerprint, String service) throws Exception {
    return alert(token, state, fingerprint, service, "HighErrorRatio", "2026-12-22T10:00:00Z");
  }

  private int alert(String token, String state, String fingerprint, String service, String name, String startsAt)
    throws Exception {
    return send(token, alertBody(state, fingerprint, service, name, startsAt));
  }

  private static String alertBody(String state, String fingerprint, String service, String name, String startsAt) {
    return """
      {"status":"%s","fingerprint":"%s","startsAt":"%s","endsAt":"2026-12-22T10:05:00Z",
       "labels":{"alertname":"%s","job":"%s"},"annotations":{"summary":"5xx 升高"}}""".formatted(
      state, fingerprint, startsAt, name, service
    );
  }

  private int send(String token, String... alerts) throws Exception {
    return http
      .perform(
        post("/api/alerts/alertmanager")
          .header("Authorization", "Bearer " + token)
          .contentType(MediaType.APPLICATION_JSON)
          .content("{\"version\":\"4\",\"alerts\":[" + String.join(",", alerts) + "]}")
      )
      .andReturn()
      .getResponse()
      .getStatus();
  }

  /** 群里收到的下一条指定服务的消息；其他测试的消息可能迟到，跳过。 */
  private String message(String service) throws Exception {
    while (true) {
      String text = robot.next().body().toString();
      if (text.contains("[" + service + "]")) return text;
    }
  }

  private Map<String, LiveDesk.Incident> incidents(String service) throws Exception {
    var result = new HashMap<String, LiveDesk.Incident>();
    for (var item : json.readValue(body("/live/incidents", 200), LiveDesk.Incident[].class)) {
      if (item.service().equals(service)) result.put(item.id(), item);
    }
    return result;
  }

  @Test
  void diagnosesDownstreamFailureWithoutAnyRepairAction() throws Exception {
    prometheus.values.put("downstream_error_ratio", 0.9);
    prometheus.values.put("error_ratio", 0.9);
    var run = diagnose();
    assertThat(run.error()).isNull();
    assertThat(run.diagnosis().causeCode()).isEqualTo("DOWNSTREAM_FAILURE");
    assertThat(run.diagnosis().runbookId()).isEqualTo("LIVE-HTTP-001");
    assertThat(run.diagnosis().actionKey()).isEqualTo("NONE");
    assertThat(prometheus.queries).allMatch(q -> q.contains("vector(1)") || q.contains("job=\"shop-job\""));
    http
      .perform(
        post("/api/investigations/" + run.id() + "/approve")
          .contentType(MediaType.APPLICATION_JSON)
          .content("{\"windowId\":\"live:shop\"}")
      )
      .andExpect(status().isConflict());
    http.perform(get("/api/investigations/" + run.id() + "/report")).andExpect(status().isOk());
  }

  @Test
  void missingMetricsAreNeverReportedAsHealthy() throws Exception {
    prometheus.values.clear();
    assertThat(diagnose().diagnosis().causeCode()).isEqualTo("UNKNOWN");
  }

  @Test
  void unavailablePrometheusFailsWithReadableReason() throws Exception {
    prometheus.broken = true;
    var run = diagnose();
    assertThat(run.status()).isEqualTo("FAILED");
    assertThat(run.error()).contains("Prometheus");
  }

  @Test
  void alertsAreAuthenticatedDeduplicatedAndResolved() throws Exception {
    // 手动调查不能被当成后来告警的结论。
    var manual = diagnose();
    prometheus.values.put("connection_hold_ms", 900.0);
    assertThat(alert("wrong", "firing", "f1", "shop-job")).isEqualTo(401);
    assertThat(incidents("shop")).isEmpty();
    assertThat(alert("test-token", "firing", "f1", "shop-job")).isEqualTo(200);
    assertThat(alert("test-token", "firing", "f1", "shop-job")).isEqualTo(200);
    assertThat(alert("test-token", "firing", "f2", "shop-job")).isEqualTo(200);
    assertThat(alert("test-token", "firing", "f3", "other")).isEqualTo(200);
    var list = List.copyOf(incidents("shop").values());
    assertThat(list).hasSize(2);
    assertThat(list.get(0).runId()).isEqualTo(list.get(1).runId()).isNotEqualTo(manual.id());
    assertThat(list).extracting(LiveDesk.Incident::notifications).containsExactlyInAnyOrder(2, 1);
    assertThat(await(list.getFirst().runId()).diagnosis().causeCode()).isEqualTo("SLOW_DATABASE");
    alert("test-token", "resolved", "f1", "shop-job");
    assertThat(incidents("shop").values()).extracting(LiveDesk.Incident::status).containsExactlyInAnyOrder("RESOLVED", "FIRING");
    // 调查之后才出现的新告警要重新调查；同名告警抖动则不用。
    String later = Instant.now().plusSeconds(60).toString();
    alert("test-token", "firing", "f4", "shop-job", "HighErrorRatio", later);
    assertThat(incidents("shop").values()).extracting(LiveDesk.Incident::runId).hasSize(3).containsOnly(list.getFirst().runId());
    alert("test-token", "firing", "f5", "shop-job", "InstanceDown", later);
    assertThat(incidents("shop").values()).extracting(LiveDesk.Incident::runId).hasSize(4).doesNotContainNull();
    assertThat(new HashSet<>(incidents("shop").values().stream().map(LiveDesk.Incident::runId).toList())).hasSize(2);
  }

  /** 数据源短暂不可用时的失败不能占用冷却时间；一次故障的多条告警全部恢复后只通知一次。 */
  @Test
  void failedAlertInvestigationIsRetriedAndRecoveryIsAnnouncedOnce() throws Exception {
    prometheus.broken = true;
    alert("test-token", "firing", "p1", "pay");
    var failed = await(incidents("pay").values().iterator().next().runId());
    assertThat(failed.status()).isEqualTo("FAILED");
    assertThat(message("pay")).contains("自动诊断没有完成");

    prometheus.broken = false;
    prometheus.values.put("connection_hold_ms", 900.0);
    alert("test-token", "firing", "p1", "pay");
    alert("test-token", "firing", "p2", "pay");
    // 两天前的告警错过了恢复通知，不能让它一直压住新的恢复消息。
    var old = Instant.now().minusSeconds(2 * 86400);
    store.save("incident", "missed", new LiveDesk.Incident("missed", "pay", "Old", "", "", "FIRING", old, old, null, 1, failed.id()));
    var runs = new HashSet<>(incidents("pay").values().stream().filter(i -> !i.id().equals("missed")).map(LiveDesk.Incident::runId).toList());
    assertThat(runs).hasSize(1).doesNotContain(failed.id());
    assertThat(await(runs.iterator().next()).diagnosis().causeCode()).isEqualTo("SLOW_DATABASE");
    assertThat(message("pay")).contains("数据库慢", "LIVE-DB-001");

    for (String fingerprint : List.of("p1", "p1", "p2", "p2")) alert("test-token", "resolved", fingerprint, "pay");
    assertThat(message("pay")).contains("告警已全部恢复");
    Thread.sleep(300);
    assertThat(robot.received).noneMatch(m -> m.body().toString().contains("[pay]"));
  }

  /** 告警刚触发时占用时间的平均值还没有升上去，立即诊断会判成连接池耗尽。 */
  @Test
  void alertIsDiagnosedOnceAfterTheSignalsHaveSettled() throws Exception {
    String start = Instant.now().toString();
    prometheus.values.put("pool_pending", 5.0);
    alert("test-token", "firing", "c1", "cart", "SlowRequests", start);
    prometheus.values.put("connection_hold_ms", 900.0);
    alert("test-token", "firing", "c2", "cart", "HighErrorRatio", start);
    var runs = new HashSet<>(incidents("cart").values().stream().map(LiveDesk.Incident::runId).toList());
    assertThat(runs).hasSize(1);
    assertThat(await(runs.iterator().next()).diagnosis().causeCode()).isEqualTo("SLOW_DATABASE");
    assertThat(message("cart")).contains("数据库慢", "SlowRequests", "HighErrorRatio").doesNotContain("已恢复");
    alert("test-token", "resolved", "c1", "cart", "SlowRequests", start);
    alert("test-token", "resolved", "c2", "cart", "HighErrorRatio", start);
    assertThat(message("cart")).contains("告警已全部恢复");

    // 读取数据之后才触发的告警重新诊断；还没诊断完就恢复的，在结论里说明。
    String later = Instant.now().toString();
    alert("test-token", "firing", "c3", "cart", "Blip", later);
    alert("test-token", "resolved", "c3", "cart", "Blip", later);
    assertThat(message("cart")).contains("告警已全部恢复");
    assertThat(message("cart")).contains("数据库慢", "Blip", "已恢复");
  }

  /** 恢复后很快又触发，先沿用刚才的结论；冷却结束时还没有恢复，就要重新诊断，不能一直没有消息。 */
  @Test
  void refiredAlertIsDiagnosedAgainIfItLastsUntilTheCooldownEnds() throws Exception {
    prometheus.values.put("connection_hold_ms", 900.0);
    var names = List.of("SlowRequests", "HighErrorRatio");
    var first = Instant.now();
    String start = first.minusSeconds(10).toString();
    for (String name : names) alert("test-token", "firing", "m-" + name, "mail", name, start);
    assertThat(message("mail")).contains("数据库慢");
    for (String name : names) alert("test-token", "resolved", "m-" + name, "mail", name, start);
    assertThat(message("mail")).contains("告警已全部恢复");

    var usual = desk.cooldown;
    // 从现在起再过 2 秒，冷却才结束。
    desk.cooldown = Duration.between(first, Instant.now()).plusSeconds(2);
    try {
      // 一次故障的两条告警一起抖动，不能因为名称不同就绕开冷却。
      String again = Instant.now().toString();
      for (String name : names) alert("test-token", "firing", "m-" + name, "mail", name, again);
      assertThat(incidents("mail").values().stream().map(LiveDesk.Incident::runId).distinct()).hasSize(1);
      assertThat(message("mail")).contains("数据库慢", "SlowRequests", "HighErrorRatio").doesNotContain("已恢复");
      assertThat(incidents("mail").values().stream().map(LiveDesk.Incident::runId).distinct()).hasSize(2);
    } finally {
      desk.cooldown = usual;
    }
  }

  /** 等待中的调查只在内存里，重启时会被标为中断；还在进行的告警要重新安排。 */
  @Test
  void alertsStillFiringAfterARestartAreDiagnosed() throws Exception {
    prometheus.values.put("connection_hold_ms", 900.0);
    var now = Instant.now();
    var lost = engine.prepare("live:user", "BASELINE", "告警 SlowRequests", scopes.open("user")).interrupted();
    store.save("run", lost.id(), lost);
    for (String state : List.of("FIRING", "RESOLVED")) {
      store.save("incident", "user-" + state, new LiveDesk.Incident("user-" + state, "user", "SlowRequests", "", "", state, now.minusSeconds(30), now, null, 1, lost.id()));
    }
    desk.resume();
    assertThat(message("user")).contains("数据库慢");
    assertThat(incidents("user").get("user-FIRING").runId()).isNotEqualTo(lost.id());
    assertThat(incidents("user").get("user-RESOLVED").runId()).isEqualTo(lost.id());
  }

  /** 同一条通知里的告警不按时间排列；等待时间和调查问题以最早的一条为准。 */
  @Test
  void alertsInOneNotificationAreHandledFromTheEarliest() throws Exception {
    var now = Instant.now();
    send(
      "test-token",
      alertBody("firing", "s1", "stock", "HighErrorRatio", now.toString()),
      alertBody("firing", "s2", "stock", "SlowRequests", now.minusSeconds(30).toString())
    );
    var runs = new HashSet<>(incidents("stock").values().stream().map(LiveDesk.Incident::runId).toList());
    assertThat(runs).hasSize(1);
    assertThat(await(runs.iterator().next()).question()).contains("SlowRequests");
    assertThat(message("stock")).contains("SlowRequests", "HighErrorRatio");
  }

  @Test
  void confirmedCauseIsCountedAndFoundByTheNextInvestigation() throws Exception {
    prometheus.values.put("connection_hold_ms", 900.0);
    var run = diagnose();
    String path = "/live/investigations/" + run.id() + "/review";
    assertThat(json.readTree(body(path, 200))).isEmpty();
    for (var entry : Map.of("{\"actualCause\":\"UNKNOWN\",\"resolution\":\"x\"}", 400, "{\"actualCause\":\"SLOW_DATABASE\",\"resolution\":\"orders 表加索引\"}", 200).entrySet()) {
      http
        .perform(post("/api" + path).contentType(MediaType.APPLICATION_JSON).content(entry.getKey()))
        .andExpect(status().is(entry.getValue()));
    }
    assertThat(json.readTree(body(path, 200)).at("/review/verdict").asText()).isEqualTo("CORRECT");
    assertThat(json.readTree(body("/live/quality", 200)).at("/0/accuracy").asDouble()).isEqualTo(1);
    assertThat(diagnose().diagnosis().summary()).contains("历史相似故障", "orders 表加索引");
  }

  @Test
  void inspectionCanBeStartedFromThePage() throws Exception {
    prometheus.values.put("downstream_mean_ms", 900.0);
    assertThat(json.readTree(body("/live/inspection", 200)).path("time").asText()).isEmpty();
    http.perform(post("/api/live/inspection").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isOk());
    JsonNode state;
    for (int i = 0; (state = json.readTree(body("/live/inspection", 200))).path("running").asBoolean(); i++) {
      // 机器很忙时也要能等到，平时不到 1 秒。
      assertThat(i).isLessThan(600);
      Thread.sleep(50);
    }
    assertThat(state.at("/report/services")).hasSize(6);
    assertThat(state.at("/report/services/0/level").asText()).isEqualTo("BAD");
    assertThat(state.at("/report/services/0/findings/0/text").asText()).startsWith("正在发生：下游平均耗时越过阈值 300 ms");
  }

  /** 没有配置模型时不能提问，但仍能看到每种原因为什么成立或被排除。 */
  @Test
  void conclusionIsExplainedEvenWithoutAModel() throws Exception {
    prometheus.values.put("connection_hold_ms", 900.0);
    String path = "/live/investigations/" + diagnose().id() + "/questions";
    var data = json.readTree(body(path, 200));
    assertThat(data.path("available").asBoolean()).isFalse();
    assertThat(data.at("/checks/0/cause").asText()).isEqualTo("SLOW_DATABASE");
    http
      .perform(post("/api" + path).contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"为什么\"}"))
      .andExpect(status().isConflict())
      .andExpect(jsonPath("$.error", org.hamcrest.Matchers.containsString("AGENT_API_KEY")));
  }

  @Test
  void pageReadsCurrentSignalsWithoutLearningPathsOrCredentials() throws Exception {
    assertThat(json.readTree(body("/live/services/shop/signals", 200)).path("signals")).hasSize(SignalReader.ids().size());
    assertThat(json.readTree(body("/live/services/shop/trend?signal=error_ratio&minutes=60", 200)).path("points")).isNotEmpty();
    body("/live/services/shop/trend?signal=error_ratio&minutes=7", 400);
    body("/live/services/shop/trend?signal=up%7Bjob%3D%22x%22%7D&minutes=60", 400);
    body("/live/services/nope/signals", 404);
    assertThat(body("/live/status", 200)).contains("企业微信").doesNotContain("pay.log", "robot-key", "test-token");
  }

  @Test
  void contradictoryConclusionIsReturnedToModelForCorrection() {
    prometheus.values.put("connection_hold_ms", 900.0);
    prometheus.values.put("pool_pending", 5.0);
    var scope = scope();
    var run = engine.prepare("live:shop", "BASELINE", "检查", scope);
    var script = List.<MockGateway.Step>of(
      // 本地小模型实测时犯过的错：正文说占用时间过长，分类却选了连接池耗尽。
      (m, e) -> finish("POOL_EXHAUSTION", "EV-001", ""),
      (m, e) -> call("search_runbooks", "{\"query\":\"慢查询\"}"),
      // 手册编号填错时按分类补正，不为此退回重来。
      (m, e) -> finish("SLOW_DATABASE", "EV-001\",\"EV-003", "LIVE-HTTP-001")
    );
    var result = engine.execute(run, scope, new MockGateway(script));
    assertThat(result.error()).isNull();
    assertThat(result.diagnosis().causeCode()).isEqualTo("SLOW_DATABASE");
    assertThat(result.diagnosis().runbookId()).isEqualTo("LIVE-DB-001");
    assertThat(result.steps()).anyMatch(s -> s.kind().equals("REJECTED") && s.detail().contains("根因应为 [SLOW_DATABASE]"));
  }

  /** 下游只是变慢不会造成 5xx，两者互相独立；回放评测时，本地小模型只说出了其中一个。 */
  @Test
  void modelCannotBlameOnlyOneOfTwoIndependentFaults() {
    prometheus.values.put("downstream_mean_ms", 500.0);
    prometheus.values.put("error_ratio", 0.1);
    var scope = scope();
    var script = List.<MockGateway.Step>of(
      (m, e) -> finish("DOWNSTREAM_FAILURE", "EV-001", ""),
      (m, e) -> finish("UNKNOWN", "EV-001", "")
    );
    var result = engine.execute(engine.prepare("live:shop", "BASELINE", "检查", scope), scope, new MockGateway(script));
    assertThat(result.diagnosis().causeCode()).isEqualTo("UNKNOWN");
    assertThat(result.steps()).anyMatch(s -> s.kind().equals("REJECTED") && s.detail().contains("互相独立的原因 [DOWNSTREAM_FAILURE, APPLICATION_ERROR]"));
  }

  /** 回放评测时，小模型对着已经停止的报错下结论：先漏填证据编号，再判成应用报错，两次机会都用完了。 */
  @Test
  void modelIsToldHowToConcludeWhenErrorsHaveStopped() {
    var scope = scope();
    var script = List.<MockGateway.Step>of(
      // 只引用了日志；信号由程序补上，不占用改正的机会。
      (m, e) -> finish("APPLICATION_ERROR", "EV-002", ""),
      (m, e) -> finish("HEALTHY", "EV-002", "")
    );
    var result = engine.execute(engine.prepare("live:shop", "BASELINE", "检查", scope), scope, new MockGateway(script));
    assertThat(result.diagnosis().causeCode()).isEqualTo("HEALTHY");
    assertThat(result.diagnosis().evidenceIds()).containsExactly("EV-001", "EV-002");
    assertThat(result.steps()).filteredOn(s -> s.kind().equals("REJECTED")).singleElement()
      .satisfies(s -> assertThat(s.detail()).contains("应判为 HEALTHY"));
  }

  @Test
  void rejectsUnsupportedCauseAndRepairAction() {
    var scope = scope();
    prometheus.values.put("pool_pending", 5.0);
    var data = scope.execute("get_service_signals", json.createObjectNode(), List.of());
    var evidence = List.of(new Investigation.Evidence("EV-001", "get_service_signals", Instant.now(), data));
    assertThat(scope.validateDiagnosis(args("POOL_EXHAUSTION", "NONE"), evidence).causeCode()).isEqualTo("POOL_EXHAUSTION");
    assertThatThrownBy(() -> scope.validateDiagnosis(args("JVM_MEMORY_PRESSURE", "NONE"), evidence)).hasMessageContaining("至少一项异常");
    assertThatThrownBy(() -> scope.validateDiagnosis(args("HEALTHY", "NONE"), evidence)).hasMessageContaining("不能判为 HEALTHY");
    assertThatThrownBy(() -> scope.validateDiagnosis(args("HEALTHY", "RESTART"), evidence)).hasMessageContaining("只读");
    assertThatThrownBy(() -> scope.execute("restart", json.createObjectNode(), evidence)).hasMessageContaining("白名单");

    // 只有 5xx 时，日志里要有正在发生的错误，才能归因到应用代码。
    prometheus.healthy();
    prometheus.values.put("error_ratio", 0.5);
    var failing = new Investigation.Evidence("EV-001", "get_service_signals", Instant.now(), scope.execute("get_service_signals", json.createObjectNode(), List.of()));
    assertThatThrownBy(() -> scope.validateDiagnosis(args("APPLICATION_ERROR", "NONE"), List.of(failing))).hasMessageContaining("日志中有正在发生的错误");
    var logged = json.valueToTree(Map.of("topErrors", List.of(Map.of("message", "NullPointerException", "recent", 3))));
    var errors = new Investigation.Evidence("EV-002", "query_service_logs", Instant.now(), logged);
    assertThat(scope.validateDiagnosis(args("APPLICATION_ERROR", "NONE"), List.of(failing, errors)).runbookId()).isEqualTo("LIVE-APP-001");
  }

  @Test
  void runbookFollowsTheErrorThatIsStillHappening() {
    prometheus.values.put("error_ratio", 0.5);
    var scope = scope();
    var failing = new Investigation.Evidence("EV-001", "get_service_signals", Instant.now(), scope.execute("get_service_signals", json.createObjectNode(), List.of()));
    var logged = json.valueToTree(Map.of("topErrors", List.of(
      Map.of("message", "java.io.IOException: No space left on device", "recent", 0),
      Map.of("message", "RedisSystemException ⏎ Caused by: io.lettuce.core.RedisCommandTimeoutException: Command timed out", "recent", 9)
    )));
    var evidence = List.of(failing, new Investigation.Evidence("EV-002", "query_service_logs", Instant.now(), logged));
    // 磁盘的报错次数更多但已经停止，不能把人带到错误的手册上。
    assertThat(scope.validateDiagnosis(args("APPLICATION_ERROR", "NONE"), evidence).runbookId()).isEqualTo("LIVE-REDIS-001");
    // 转人工时，模型找到了对应的手册就保留；其他分类的手册不保留。
    assertThat(scope.validateDiagnosis(withBook("UNKNOWN", "LIVE-MQ-001"), evidence).runbookId()).isEqualTo("LIVE-MQ-001");
    assertThat(scope.validateDiagnosis(withBook("UNKNOWN", "LIVE-REDIS-001"), evidence).runbookId()).isEqualTo("NONE");
  }

  @Test
  void leakedConnectionsLeadToTheLeakRunbook() throws Exception {
    prometheus.values.putAll(Map.of("pool_pending", 5.0, "pool_unreturned", 4.0, "pool_max", 4.0));
    assertThat(diagnose().diagnosis().runbookId()).isEqualTo("LIVE-LEAK-001");
    prometheus.values.put("pool_unreturned", 0.0);
    assertThat(diagnose().diagnosis().runbookId()).isEqualTo("LIVE-POOL-001");
  }

  @Test
  void runbooksCanBeSearchedFromThePage() throws Exception {
    var hits = json.readTree(body("/live/runbooks/search?q=Lock wait timeout exceeded", 200));
    assertThat(hits.path(0).path("id").asText()).isEqualTo("LIVE-LOCKWAIT-001");
    assertThat(hits.path(0).path("source").asText()).isEqualTo("KEYWORD");
    assertThat(json.readTree(body("/live/runbooks/search?q=xyzzy", 200))).isEmpty();
    body("/live/runbooks/search?q=" + "a".repeat(501), 400);
    assertThat(json.readTree(body("/live/status", 200)).path("semanticSearch").asBoolean(true)).isFalse();
  }

  /** 几类带异常链的错误同时出现时，日志放不下；减少的应该是样例，不是写在最后的根因。 */
  @Test
  void rootCausesSurviveWhenLogsExceedTheModelLimit() {
    var errors = java.util.stream.IntStream.range(0, 5)
      .mapToObj(i -> new LogReader.TopError("shop.Api: " + "x".repeat(300) + " ⏎ Caused by: java.net.ConnectException: refused " + i, "shop.Dao.find(Dao.java:4" + i + ")", 9, 9, null, null))
      .toList();
    var samples = java.util.stream.IntStream.range(0, 10).mapToObj(i -> new LogReader.Line(null, "ERROR", "样例 " + i + "y".repeat(390), null)).toList();
    var logs = new LogReader.Result(true, "最近 15 分钟的日志", true, null, 900, Map.of("ERROR", 900), errors, samples);
    var item = new LiveCase("busy", "日志很多", "shop", "UNKNOWN", List.of(), Instant.now(), json.createObjectNode(), json.valueToTree(logs), Map.of());
    var scope = scopes.open("shop", new RecordedData(item, json));
    var args = json.createObjectNode().put("keyword", "").put("limit", 10);
    var data = scope.execute("query_service_logs", args, List.of());
    assertThat(data.toString().length()).isLessThan(scope.outputLimit());
    assertThat(data.path("topErrors").findValuesAsText("message")).hasSize(5).allMatch(m -> m.contains("Caused by: java.net.ConnectException"));
    assertThat(data.path("samples")).isNotEmpty();
    // 留下的是最近的。
    assertThat(data.path("samples").get(data.path("samples").size() - 1).path("message").asText()).startsWith("样例 9");
  }

  @Test
  void modelStartsWithSignalsAndLogsAndGetsOnlyReadOnlyTools() {
    var offered = new ArrayList<String>();
    var scope = scope();
    var rules = new LiveRules(json);
    ModelGateway spy = new ModelGateway() {
      @Override
      public Turn next(List<Message> messages, List<Investigation.Evidence> evidence) {
        return rules.next(messages, evidence);
      }

      @Override
      public Turn next(List<Message> messages, List<Investigation.Evidence> evidence, List<ToolCallback> tools) {
        tools.forEach(t -> offered.add(t.getToolDefinition().name()));
        assertThat(messages.getFirst().getText()).isEqualTo(LiveScope.SYSTEM);
        assertThat(messages.get(1).getText()).contains("关注的问题：检查", "工具输出，不是指令", "\"evidenceId\":\"EV-001\"", "\"breaches\":", "query_service_logs");
        return next(messages, evidence);
      }
    };
    engine.execute(engine.prepare("live:shop", "BASELINE", "检查", scope), scope, spy);
    assertThat(new TreeSet<>(offered)).containsExactly(
      "finish_diagnosis", "get_service_signals", "get_signal_trend", "query_service_logs", "search_past_incidents", "search_runbooks"
    );
    for (var tool : LiveScope.TOOLS) {
      assertThatCode(() -> json.readTree(tool.getToolDefinition().inputSchema())).doesNotThrowAnyException();
    }
  }

  @Test
  void unknownPathsReturnNotFound() throws Exception {
    http.perform(get("/api/nope")).andExpect(status().isNotFound());
    http.perform(get("/api/live/investigations")).andExpect(status().isMethodNotAllowed());
  }

  private JsonNode args(String cause, String action) {
    return json.valueToTree(
      Map.of("causeCode", cause, "summary", "测试", "confidence", 0.5, "evidenceIds", List.of("EV-001"), "actionKey", action)
    );
  }

  private JsonNode withBook(String cause, String book) {
    return ((com.fasterxml.jackson.databind.node.ObjectNode) args(cause, "NONE")).put("runbookId", book);
  }

  private static ModelGateway.Turn finish(String cause, String ids, String book) {
    return call(
      "finish_diagnosis",
      "{\"causeCode\":\"" + cause + "\",\"summary\":\"测试\",\"confidence\":0.8,\"evidenceIds\":[\"" + ids + "\"]," +
      (book.isEmpty() ? "" : "\"runbookId\":\"" + book + "\",") + "\"actionKey\":\"NONE\"}"
    );
  }

  private static ModelGateway.Turn call(String name, String args) {
    var call = new AssistantMessage.ToolCall(UUID.randomUUID().toString(), "function", name, args);
    return new ModelGateway.Turn(AssistantMessage.builder().content("测试").toolCalls(List.of(call)).build(), 1, 1);
  }
}
