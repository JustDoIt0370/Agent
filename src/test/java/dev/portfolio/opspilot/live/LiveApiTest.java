package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.eval.MockGateway;
import dev.portfolio.opspilot.agent.*;
import java.time.Instant;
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
  }
)
@AutoConfigureMockMvc
class LiveApiTest {

  static final LiveFixture prometheus;

  static {
    try {
      prometheus = new LiveFixture();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("telemetry.prometheus.base-url", prometheus::url);
  }

  @Autowired
  MockMvc http;

  @Autowired
  ObjectMapper json;

  @Autowired
  AgentEngine engine;

  @Autowired
  SignalReader signals;

  @Autowired
  LogReader logs;

  @Autowired
  LiveRunbooks runbooks;

  @BeforeEach
  void reset() {
    prometheus.broken = false;
    prometheus.healthy();
  }

  @AfterAll
  static void stop() {
    prometheus.close();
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
    String body = """
      {"version":"4","alerts":[{"status":"%s","fingerprint":"%s","startsAt":"%s","endsAt":"2026-12-22T10:05:00Z",
       "labels":{"alertname":"%s","job":"%s"},"annotations":{"summary":"5xx 升高"}}]}""".formatted(
      state, fingerprint, startsAt, name, service
    );
    return http
      .perform(
        post("/api/alerts/alertmanager")
          .header("Authorization", "Bearer " + token)
          .contentType(MediaType.APPLICATION_JSON)
          .content(body)
      )
      .andReturn()
      .getResponse()
      .getStatus();
  }

  private Map<String, LiveDesk.Incident> incidents() throws Exception {
    var body = http.perform(get("/api/live/incidents")).andReturn().getResponse().getContentAsByteArray();
    var result = new HashMap<String, LiveDesk.Incident>();
    for (var item : json.readValue(body, LiveDesk.Incident[].class)) result.put(item.id(), item);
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
    assertThat(incidents()).isEmpty();
    assertThat(alert("test-token", "firing", "f1", "shop-job")).isEqualTo(200);
    assertThat(alert("test-token", "firing", "f1", "shop-job")).isEqualTo(200);
    assertThat(alert("test-token", "firing", "f2", "shop-job")).isEqualTo(200);
    assertThat(alert("test-token", "firing", "f3", "other")).isEqualTo(200);
    var list = List.copyOf(incidents().values());
    assertThat(list).hasSize(2);
    assertThat(list.get(0).runId()).isEqualTo(list.get(1).runId()).isNotEqualTo(manual.id());
    assertThat(list).extracting(LiveDesk.Incident::notifications).containsExactlyInAnyOrder(2, 1);
    assertThat(await(list.getFirst().runId()).diagnosis().causeCode()).isEqualTo("SLOW_DATABASE");
    alert("test-token", "resolved", "f1", "shop-job");
    assertThat(incidents().values()).extracting(LiveDesk.Incident::status).containsExactlyInAnyOrder("RESOLVED", "FIRING");
    // 调查之后才出现的新告警要重新调查；同名告警抖动则不用。
    String later = Instant.now().plusSeconds(60).toString();
    alert("test-token", "firing", "f4", "shop-job", "HighErrorRatio", later);
    assertThat(incidents().values()).extracting(LiveDesk.Incident::runId).hasSize(3).containsOnly(list.getFirst().runId());
    alert("test-token", "firing", "f5", "shop-job", "InstanceDown", later);
    assertThat(incidents().values()).extracting(LiveDesk.Incident::runId).hasSize(4).doesNotContainNull();
    assertThat(new HashSet<>(incidents().values().stream().map(LiveDesk.Incident::runId).toList())).hasSize(2);
  }

  @Test
  void contradictoryConclusionIsReturnedToModelForCorrection() {
    prometheus.values.put("connection_hold_ms", 900.0);
    var scope = new LiveScope(LiveFixture.service(""), signals, logs, runbooks, json);
    var run = engine.prepare("live:shop", "BASELINE", "检查", scope);
    var script = List.<MockGateway.Step>of(
      (m, e) -> call("get_service_signals", "{}"),
      (m, e) -> finish("HEALTHY", "EV-001", ""),
      (m, e) -> call("search_runbooks", "{\"query\":\"慢查询\"}"),
      (m, e) -> finish("SLOW_DATABASE", "EV-001\",\"EV-002", "LIVE-DB-001")
    );
    var result = engine.execute(run, scope, new MockGateway(script));
    assertThat(result.error()).isNull();
    assertThat(result.diagnosis().causeCode()).isEqualTo("SLOW_DATABASE");
    assertThat(result.steps()).anyMatch(s -> s.kind().equals("REJECTED") && s.detail().contains("不能判为 HEALTHY"));
  }

  @Test
  void rejectsUnsupportedCauseAndRepairAction() {
    var scope = new LiveScope(LiveFixture.service(""), signals, logs, runbooks, json);
    var data = scope.execute("get_service_signals", json.createObjectNode(), List.of());
    var evidence = List.of(new Investigation.Evidence("EV-001", "get_service_signals", Instant.now(), data));
    assertThatThrownBy(() -> scope.validateDiagnosis(args("JVM_MEMORY_PRESSURE", "NONE"), evidence)).hasMessageContaining("越界");
    assertThatThrownBy(() -> scope.validateDiagnosis(args("HEALTHY", "RESTART"), evidence)).hasMessageContaining("只读");
    assertThatThrownBy(() -> scope.execute("restart", json.createObjectNode(), evidence)).hasMessageContaining("白名单");
  }

  @Test
  void modelRequestCarriesOnlyReadOnlyLiveTools() {
    var offered = new ArrayList<String>();
    var scope = new LiveScope(LiveFixture.service(""), signals, logs, runbooks, json);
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
        return next(messages, evidence);
      }
    };
    engine.execute(engine.prepare("live:shop", "BASELINE", "检查", scope), scope, spy);
    assertThat(new TreeSet<>(offered)).containsExactly(
      "finish_diagnosis", "get_service_signals", "get_signal_trend", "query_service_logs", "search_runbooks"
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
