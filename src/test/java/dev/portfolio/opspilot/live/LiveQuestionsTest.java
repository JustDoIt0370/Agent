package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

/** 从接口到模型请求的完整路径；模型和 Prometheus 都是本机模拟服务。 */
@SpringBootTest(
  properties = {
    "spring.datasource.url=jdbc:h2:mem:live-questions",
    "agent.api-key=fixture-key",
    "live.services[0].name=shop",
  }
)
@AutoConfigureMockMvc
class LiveQuestionsTest {

  static final LiveFixture prometheus;
  static final ModelFixture model;

  static {
    try {
      prometheus = new LiveFixture();
      model = new ModelFixture();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("telemetry.prometheus.base-url", prometheus::url);
    registry.add("agent.base-url", model::url);
  }

  @Autowired
  MockMvc http;

  @Autowired
  ObjectMapper json;

  @Autowired
  DocumentStore store;

  @Autowired
  LiveQuestions questions;

  @BeforeEach
  void reset() {
    prometheus.healthy();
    model.reset();
  }

  @AfterAll
  static void stop() {
    prometheus.close();
    model.close();
  }

  private JsonNode call(String path, Object body, int expected) throws Exception {
    var request = body == null
      ? get("/api" + path)
      : post("/api" + path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    var response = http.perform(request).andReturn().getResponse();
    assertThat(response.getStatus()).as(path).isEqualTo(expected);
    return json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
  }

  private String diagnose() throws Exception {
    String id = call("/live/investigations", Map.of("service", "shop", "mode", "BASELINE", "question", "检查"), 200).path("id").asText();
    for (int i = 0; i < 100; i++) {
      if (call("/investigations/" + id, null, 200).path("status").asText().equals("COMPLETED")) return id;
      Thread.sleep(50);
    }
    throw new AssertionError("调查未在预期时间内结束");
  }

  private static String path(String run) {
    return "/live/investigations/" + run + "/questions";
  }

  private JsonNode ask(String run, String question, int expected) throws Exception {
    return call(path(run), Map.of("question", question), expected);
  }

  private JsonNode answer(String run) throws Exception {
    for (int i = 0; i < 100; i++) {
      var last = call(path(run), null, 200).path("exchanges").get(call(path(run), null, 200).path("exchanges").size() - 1);
      if (!last.path("answer").isNull() || !last.path("error").isNull()) return last;
      Thread.sleep(50);
    }
    throw new AssertionError("没有在预期时间内得到答复");
  }

  /** 发给模型的消息，格式为“角色：正文”。 */
  private static List<String> messages(JsonNode request) {
    var result = new ArrayList<String>();
    request.path("messages").forEach(m -> result.add(m.path("role").asText() + "：" + m.path("content").asText()));
    return result;
  }

  @Test
  void answersFromTheDiagnosisAndMayReadMoreData() throws Exception {
    prometheus.values.putAll(Map.of("connection_hold_ms", 900.0, "pool_pending", 5.0));
    String run = diagnose();
    String before = call("/investigations/" + run, null, 200).toString();
    int known = call("/investigations/" + run, null, 200).path("evidence").size();

    model.calls("get_signal_trend", "{\"signal\":\"pool_pending\",\"minutes\":30}").says("排队是数据库慢引起的（EV-001）。");
    ask(run, "为什么不是连接池的问题？", 200);
    var first = answer(run);
    assertThat(first.path("answer").asText()).isEqualTo("排队是数据库慢引起的（EV-001）。");
    assertThat(first.at("/evidence/0/id").asText()).isEqualTo("EV-%03d".formatted(known + 1));
    assertThat(first.path("tokens").asInt()).isEqualTo(220);

    var request = model.requests.getFirst();
    var sent = messages(request);
    assertThat(sent).hasSize(2);
    assertThat(sent.get(1))
      .contains("数据库慢：成立", "连接池耗尽：次生现象", "\"evidenceId\":\"EV-001\"", "query_service_logs")
      .contains("问题：为什么不是连接池的问题？（提问时间 ");
    assertThat(request.path("tools").findValuesAsText("name")).contains("get_service_signals").doesNotContain("finish_diagnosis");

    // 第二个问题带着前面的问答和当时补充的证据。
    String asked = sent.get(1);
    model.requests.clear();
    model.says("先看慢日志。");
    ask(run, "先做什么？", 200);
    assertThat(answer(run).path("answer").asText()).isEqualTo("先看慢日志。");
    sent = messages(model.requests.getFirst());
    assertThat(sent).hasSize(4);
    // 前面的内容不变，只在后面补上当时读取的数据，模型服务可以复用已经处理过的部分。
    assertThat(sent.get(1)).startsWith(asked).contains("回答时读取的数据", "\"evidenceId\":\"" + first.at("/evidence/0/id").asText() + "\"");
    assertThat(sent.get(2)).isEqualTo("assistant：排队是数据库慢引起的（EV-001）。");
    assertThat(sent.get(3)).startsWith("user：先做什么？");

    // 追问不改变原来的调查记录。
    assertThat(call("/investigations/" + run, null, 200).toString()).isEqualTo(before);
  }

  /** 诊断是 10 分钟前的，程序先重新读取信号；刚读过的不重复读。 */
  @Test
  void outdatedSignalsAreReadAgainBeforeAnswering() throws Exception {
    prometheus.values.put("connection_hold_ms", 900.0);
    var run = store.get("run", diagnose(), Investigation.class);
    saveOld("old-run", run, run.evidence());
    prometheus.healthy();

    model.says("已经恢复：占用时间从 900 ms 降到 20 ms。");
    ask("old-run", "现在恢复了吗？", 200);
    var first = answer("old-run");
    assertThat(first.path("evidence").findValuesAsText("tool")).containsExactly("get_service_signals");
    String asked = messages(model.requests.getFirst()).getLast();
    assertThat(asked.substring(asked.indexOf("回答时读取的数据"))).contains("EV-%03d".formatted(run.evidence().size() + 1), "\"breaches\":[]");

    model.requests.clear();
    model.says("可以观察一会儿再关闭告警。");
    ask("old-run", "还要做什么？", 200);
    assertThat(answer("old-run").path("evidence")).isEmpty();
    assertThat(messages(model.requests.getFirst()).get(1)).isEqualTo(asked);
  }

  /** 上次读了信号但没有答成，模型看不到那份数据，再问时要重新读。 */
  @Test
  void signalsReadForAFailedAnswerAreReadAgain() throws Exception {
    var run = store.get("run", diagnose(), Investigation.class);
    saveOld("old-failed", run, run.evidence());
    ask("old-failed", "现在恢复了吗？", 200);
    var failed = answer("old-failed");
    assertThat(failed.path("error").asText()).startsWith("模型调用失败");
    assertThat(failed.path("evidence").findValuesAsText("tool")).containsExactly("get_service_signals");
    model.requests.clear();
    model.says("已经恢复。");
    ask("old-failed", "再看一次", 200);
    assertThat(answer("old-failed").path("evidence").findValuesAsText("tool")).containsExactly("get_service_signals");
    assertThat(messages(model.requests.getFirst()).getLast()).contains("再看一次", "回答时读取的数据");
  }

  /** 证据很多、又连续追问时，仍要给这次的问题留出位置。 */
  @Test
  void longConversationsStillLeaveRoomForTheNextAnswer() throws Exception {
    var run = store.get("run", diagnose(), Investigation.class);
    var big = json.valueToTree(Map.of("text", "x".repeat(5500)));
    var evidence = new ArrayList<>(run.evidence());
    for (int i = 0; i < 8; i++) evidence.add(new Investigation.Evidence("EV-1%02d".formatted(i), "query_service_logs", Instant.now(), big));
    saveOld("old-long", run, evidence);
    var asked = new ArrayList<LiveQuestions.Exchange>();
    for (int i = 0; i < 4; i++) {
      var read = List.of(new Investigation.Evidence("EV-2%02d".formatted(i), "query_service_logs", Instant.now(), big));
      asked.add(new LiveQuestions.Exchange("第 " + i + " 问", Instant.now(), "答".repeat(1500), null, read, 100, 1000));
    }
    store.save("questions", "old-long", new LiveQuestions.Conversation("old-long", asked));
    for (int i = 0; i < 2; i++) model.calls("query_service_logs", "{\"keyword\":\"" + i + "\",\"limit\":10}");
    model.says("好。");
    ask("old-long", "然后呢？", 200);
    assertThat(answer("old-long").path("answer").asText()).isEqualTo("好。");
  }

  /** 另存一份 10 分钟前的诊断。 */
  private void saveOld(String id, Investigation run, List<Investigation.Evidence> evidence) {
    var old = evidence.stream().map(e -> new Investigation.Evidence(e.id(), e.tool(), e.collectedAt().minusSeconds(600), e.data())).toList();
    store.save("run", id, new Investigation(id, run.windowId(), run.createdAt(), run.mode(), run.question(), run.status(), run.steps(), old, run.diagnosis(), null, 0, 0, 0));
  }

  @Test
  void failureIsExplainedAndDoesNotBlockTheNextQuestion() throws Exception {
    String run = diagnose();
    ask(run, "现在恢复了吗？", 200);
    assertThat(answer(run).path("error").asText()).startsWith("模型调用失败");
    model.requests.clear();
    model.says("已经恢复。");
    ask(run, "再看一次", 200);
    assertThat(answer(run).path("answer").asText()).isEqualTo("已经恢复。");
    // 没有得到答复的问题不进入对话。
    assertThat(messages(model.requests.getFirst())).noneMatch(m -> m.contains("现在恢复了吗？"));
  }

  /** 模型一直查询时要求它直接回答；仍然查询就停止。 */
  @Test
  void endlessQueriesAreStopped() throws Exception {
    String run = diagnose();
    for (int i = 0; i < 4; i++) model.calls("search_runbooks", "{\"query\":\"第 " + i + " 次\"}");
    ask(run, "怎么办？", 200);
    assertThat(answer(run).path("error").asText()).contains("没有给出回答");
    assertThat(model.requests).hasSize(4);
    assertThat(messages(model.requests.getLast()).getLast()).contains("不要再查询");
  }

  @Test
  void oneQuestionAtATimeAndOnlyAboutFinishedLiveDiagnoses() throws Exception {
    String run = diagnose();
    model.gate = new CountDownLatch(1);
    model.says("好。");
    ask(run, "第一个", 200);
    assertThat(ask(run, "第二个", 409).path("error").asText()).contains("还在回答");
    model.gate.countDown();
    assertThat(answer(run).path("answer").asText()).isEqualTo("好。");
    ask(run, " ", 400);
    ask("nope", "在吗", 404);
    store.save("run", "lab", new Investigation("lab", "w1", Instant.now(), "BASELINE", "q", "COMPLETED", List.of(), List.of(), null, null, 0, 0, 0));
    ask("lab", "在吗", 409);
  }

  @Test
  void unfinishedAnswersAreClosedAfterARestart() {
    store.save("questions", "old", new LiveQuestions.Conversation("old", List.of(LiveQuestions.Exchange.asked("还在吗"))));
    questions.recover();
    assertThat(questions.find("old").getFirst().error()).contains("重新提问");
  }
}
