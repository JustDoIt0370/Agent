package dev.portfolio.opspilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.lab.LabService;
import dev.portfolio.opspilot.workflow.DocumentStore;
import dev.portfolio.opspilot.workflow.OpsService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/** Core configuration and export assertions retained from the removed workspace suite. */
@SpringBootTest(properties = { "spring.datasource.url=jdbc:h2:mem:investigation-api", "agent.api-key=" })
@AutoConfigureMockMvc
class InvestigationApiTest {

  @Autowired
  DocumentStore store;

  @Autowired
  AgentEngine engine;

  @Autowired
  LabService lab;

  @Autowired
  MockMvc http;

  @Autowired
  ObjectMapper json;

  @Autowired
  OpsService ops;

  private Investigation historic() {
    var run = new Investigation(
      UUID.randomUUID().toString(),
      "historic-window",
      Instant.now(),
      "MODEL",
      "测试调查",
      "FAILED",
      List.of(),
      List.of(),
      null,
      "model failed",
      19,
      7,
      120
    );
    store.save("run", run.id(), run);
    return run;
  }

  @Test
  void snapshotsRealConfigurationAndDoesNotInventLegacyModel() throws Exception {
    var run = engine.prepare(lab.state().windowId(), "BASELINE", "配置留档");
    http
      .perform(get("/api/investigations/" + run.id() + "/context"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.model").value("RULE_BASELINE"))
      .andExpect(jsonPath("$.promptSha256").isString())
      .andExpect(jsonPath("$.apiKey").doesNotExist());
    http
      .perform(get("/api/investigations/" + historic().id() + "/context"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.recorded").value(false));
    http.perform(get("/api/investigations/missing/context")).andExpect(status().isNotFound());
  }

  @Test
  void savesHandoffWithVersionCheckAndExportsOnlyTheAcceptedNote() throws Exception {
    String url = "/api/investigations/" + historic().id();
    String first = "{\"version\":0,\"text\":\"核对慢查询\"}";
    String stale = "{\"version\":0,\"text\":\"过期草稿\"}";
    http.perform(get(url + "/handoff")).andExpect(jsonPath("$.version").value(0));
    http.perform(post(url + "/handoff").contentType("application/json").content(first))
      .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
    http.perform(post(url + "/handoff").contentType("application/json").content(stale)).andExpect(status().isConflict());
    http.perform(get(url + "/bundle")).andExpect(jsonPath("$.handoff.text").value("核对慢查询"));
    var markdown = http.perform(get(url + "/report")).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    assertThat(markdown).contains("人工填写的值班交接", "核对慢查询").doesNotContain("过期草稿");
    http.perform(post("/api/investigations/missing/handoff").contentType("application/json").content(first))
      .andExpect(status().isNotFound());
  }

  @Test
  void recentDirectoryPicksUpNewRunsAndOmitsEvidenceAndSteps() throws Exception {
    http.perform(get("/api/investigations?view=summary")).andExpect(status().isOk());
    var run = historic();
    http.perform(get("/api/investigations?view=summary"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$[0].id").value(run.id()))
      .andExpect(jsonPath("$[0].question").value(run.question()))
      .andExpect(jsonPath("$[0].evidence").doesNotExist())
      .andExpect(jsonPath("$[0].steps").doesNotExist());
    http.perform(get("/api/investigations")).andExpect(jsonPath("$[0].evidence").isArray());
  }

  @Test
  void followsOriginalQuestionWithFreshBaselineEvidenceAndDeduplicatesRetries() throws Exception {
    var source = historic();
    var window = lab.state().windowId();
    String path = "/api/investigations/" + source.id() + "/followups";
    String request = json.writeValueAsString(Map.of("requestId", UUID.randomUUID(), "windowId", window));
    String stale = json.writeValueAsString(Map.of("requestId", UUID.randomUUID(), "windowId", UUID.randomUUID()));
    http.perform(post(path).contentType("application/json").content(stale)).andExpect(status().isConflict());
    http.perform(post("/api/investigations/missing/followups").contentType("application/json").content(request))
      .andExpect(status().isNotFound());
    var queued = http.perform(post(path).contentType("application/json").content(request))
      .andExpect(status().isOk()).andExpect(jsonPath("$.question").value(source.question()))
      .andExpect(jsonPath("$.mode").value("BASELINE")).andExpect(jsonPath("$.windowId").value(window))
      .andReturn().getResponse().getContentAsByteArray();
    var child = json.readValue(queued, Investigation.class);
    assertThat(child.id()).isNotEqualTo(source.id());
    http.perform(post(path).contentType("application/json").content(request))
      .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(child.id()));
    http.perform(get("/api/investigations/" + child.id() + "/bundle"))
      .andExpect(jsonPath("$.context.sourceRunId").value(source.id())).andExpect(jsonPath("$.approval").isEmpty());
    long deadline = System.nanoTime() + java.time.Duration.ofSeconds(12).toNanos();
    while (!ops.busy().isEmpty() && System.nanoTime() < deadline) Thread.sleep(80);
    var finished = ops.investigation(child.id());
    assertThat(finished.status()).isEqualTo("COMPLETED");
    var trace = finished.evidence().stream().filter(e -> e.tool().equals("get_trace")).findFirst().orElseThrow();
    assertThat(json.treeToValue(trace.data().get("startedAt"), Instant.class)).isAfterOrEqualTo(child.createdAt());
    assertThat(ops.investigation(source.id())).isEqualTo(source);
    assertThat(ops.investigations().stream().filter(run -> run.id().equals(child.id()))).hasSize(1);
  }

  @Test
  void exportsEvidenceAndConfigurationWithoutPeripheralReview() throws Exception {
    var run = historic();
    String url = "/api/investigations/" + run.id();
    http
      .perform(get(url + "/bundle"))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.schemaVersion").value(2))
      .andExpect(jsonPath("$.investigation.id").value(run.id()))
      .andExpect(jsonPath("$.context.recorded").value(false))
      .andExpect(jsonPath("$.review").doesNotExist());
    var report = http
      .perform(get(url + "/report"))
      .andExpect(status().isOk())
      .andReturn()
      .getResponse()
      .getContentAsString(StandardCharsets.UTF_8);
    assertThat(report).contains("运行配置留档", run.id(), "model failed").doesNotContain("人工复盘");
  }
}
