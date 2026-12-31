package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

/** 用内置考题完整回放一遍；模型和 Prometheus 都是本机模拟服务。 */
@SpringBootTest(
  properties = {
    "spring.datasource.url=jdbc:h2:mem:live-replay",
    "agent.api-key=fixture-key",
    "live.services[0].name=shop",
  }
)
@AutoConfigureMockMvc
class LiveReplayTest {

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
  JdbcTemplate jdbc;

  @Autowired
  DocumentStore store;

  @Autowired
  LiveCases cases;

  @Autowired
  LiveReplay replay;

  @BeforeEach
  void reset() {
    jdbc.update("DELETE FROM documents");
    model.reset();
    model.gate = new CountDownLatch(0);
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

  /** 等评测结束，返回带结论原文的报告。 */
  private JsonNode finished() throws Exception {
    for (int i = 0; i < 400; i++) {
      var state = call("/live/replay", null, 200);
      if (!state.has("current")) return call("/live/replay/" + state.at("/reports/0/id").asText(), null, 200);
      Thread.sleep(50);
    }
    throw new AssertionError("评测没有在预期时间内结束");
  }

  /** 规则对内置考题的判断不能退步；改规则后如果这里失败，先看是哪道题变了。 */
  @Test
  void rulesGetTheRecordedFaultsRight() throws Exception {
    int runs = store.list("run", Investigation.class).size();
    call("/live/replay", Map.of("mode", "BASELINE"), 200);
    var report = finished();
    assertThat(report.path("results")).hasSize(cases.builtin().size()).hasSizeGreaterThan(10);
    assertThat(report.path("results")).allSatisfy(r -> {
      assertThat(r.path("verdict").asText()).as(r.path("caseId").asText() + "：" + r.path("summary").asText()).isEqualTo("CORRECT");
      assertThat(r.path("missing")).as(r.path("caseId").asText()).isEmpty();
    });
    // 不写入调查历史；定时刷新的概览里不带结论原文。
    assertThat(store.list("run", Investigation.class)).hasSize(runs);
    assertThat(call("/live/replay", null, 200).at("/reports/0/results/0/summary").asText()).isEmpty();
  }

  /** 录制的日志查不到内容时，说法要与读取真实日志时一致。 */
  @Test
  void recordedLogsExplainWhyNothingMatched() {
    var notes = cases.builtin().stream().collect(Collectors.toMap(LiveCase::id, c -> new RecordedData(c, json).logs("no-such-word", 5).note()));
    assertThat(notes).containsEntry("healthy", LogReader.SILENT).containsEntry("code-bug", LogReader.UNMATCHED);
  }

  /** 模型没有给出结论时算没有完成，不能由规则补上。 */
  @Test
  void theModelIsJudgedOnItsOwn() throws Exception {
    var first = cases.builtin().getFirst();
    model.calls("finish_diagnosis", """
      {"causeCode":"UNKNOWN","summary":"看不出原因","confidence":0.3,"evidenceIds":["EV-001"],"actionKey":"NONE"}""");
    call("/live/replay", Map.of("mode", "MODEL"), 200);
    var results = finished().path("results");
    assertThat(results.get(0).path("caseId").asText()).isEqualTo(first.id());
    assertThat(results.get(0).path("predicted").asText()).isEqualTo("UNKNOWN");
    assertThat(results.get(0).path("tokens").asInt()).isEqualTo(110);
    assertThat(results.get(1).path("verdict").asText()).isEqualTo("FAILED");
    assertThat(results.get(1).path("summary").asText()).startsWith("模型调用失败");
  }

  @Test
  void onlyOneAtATimeAndItCanBeStopped() throws Exception {
    model.gate = new CountDownLatch(1);
    model.says("还没想好");
    int before = replay.finished().size();
    call("/live/replay", Map.of("mode", "MODEL"), 200);
    assertThat(call("/live/replay", Map.of("mode", "BASELINE"), 409).path("error").asText()).contains("正在进行");
    call("/live/replay/stop", Map.of(), 200);
    for (int i = 0; i < 100 && replay.current().isPresent(); i++) Thread.sleep(50);
    assertThat(replay.current()).isEmpty();
    // 一道题都没有做完，不留记录。
    assertThat(replay.finished()).hasSize(before);
    model.gate.countDown();
    call("/live/replay", Map.of("mode", "GUESS"), 400);
  }

  /** 点了开始马上又停止，评测可能还没有轮到执行。 */
  @Test
  void stoppingBeforeItBeginsDoesNotBlockTheNextRun() throws Exception {
    var busy = new CountDownLatch(1);
    replay.jobs.submit(() -> {
      busy.await();
      return null;
    });
    replay.start("BASELINE");
    replay.stop();
    busy.countDown();
    for (int i = 0; i < 100 && replay.current().isPresent(); i++) Thread.sleep(50);
    assertThat(replay.current()).isEmpty();
    call("/live/replay", Map.of("mode", "BASELINE"), 200);
    assertThat(finished().path("results")).hasSize(cases.builtin().size());
  }

  /** 保存失败时这次的结果没有了，但不能从此一直显示“正在进行”。 */
  @Test
  void aReportThatCannotBeSavedDoesNotBlockTheNextRun() throws Exception {
    jdbc.execute("ALTER TABLE documents ADD CONSTRAINT no_replay CHECK (kind <> 'replay') NOCHECK");
    try {
      replay.start("BASELINE");
      for (int i = 0; i < 400 && replay.current().isPresent(); i++) Thread.sleep(50);
      assertThat(replay.current()).isEmpty();
    } finally {
      jdbc.execute("ALTER TABLE documents DROP CONSTRAINT no_replay");
    }
    call("/live/replay", Map.of("mode", "BASELINE"), 200);
    assertThat(finished().path("results")).hasSize(cases.builtin().size());
  }

  /** 每确认一次实际原因，就多一道题；内置分类以外的原因，转人工才算对。 */
  @Test
  void confirmedIncidentsBecomeCases() throws Exception {
    prometheus.values.put("connection_hold_ms", 900.0);
    String run = call("/live/investigations", Map.of("service", "shop", "mode", "BASELINE", "question", "检查"), 200).path("id").asText();
    for (int i = 0; i < 100 && !call("/investigations/" + run, null, 200).path("status").asText().equals("COMPLETED"); i++) Thread.sleep(50);
    call("/live/investigations/" + run + "/review", Map.of("actualCause", "OTHER", "resolution", "磁盘写满"), 200);

    var added = cases.confirmed().getFirst();
    assertThat(added.id()).isEqualTo(run);
    assertThat(added.expected()).isEqualTo("UNKNOWN");
    assertThat(added.title()).isEqualTo("其他原因：磁盘写满");
    assertThat(call("/live/replay", null, 200).path("confirmed").asInt()).isEqualTo(1);
    call("/live/replay", Map.of("mode", "BASELINE"), 200);
    var last = finished().path("results").get(cases.builtin().size());
    assertThat(last.path("builtin").asBoolean()).isFalse();
    assertThat(last.path("predicted").asText()).isEqualTo("SLOW_DATABASE");
    assertThat(last.path("verdict").asText()).isEqualTo("WRONG");
  }
}
