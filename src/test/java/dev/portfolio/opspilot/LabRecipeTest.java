package dev.portfolio.opspilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.lab.LabService;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = { "spring.datasource.url=jdbc:h2:mem:lab-recipes", "agent.api-key=" })
@AutoConfigureMockMvc
class LabRecipeTest {
  @Autowired MockMvc http;
  @Autowired LabService lab;
  @Autowired DocumentStore store;
  @Autowired ObjectMapper json;

  private static final String MIXED = """
    {"sqlDelayMs":140,"reservedConnections":0,"connectionTimeoutMs":600,"partnerDelayMs":12,"partnerStatus":503}
    """;

  @Test
  void savingAndLoadingRecipesNeverActivatesThemAndIdenticalRetriesReuseTheEntry() throws Exception {
    String windowId = lab.state().windowId();
    String name = "命名混合演练-" + java.util.UUID.randomUUID();
    String body = "{\"name\":\"" + name + "\",\"parameters\":" + MIXED + "}";
    var saved = http.perform(post("/api/lab/drills/recipes").contentType("application/json").content(body))
      .andExpect(status().isOk()).andReturn();
    String id = json.readTree(saved.getResponse().getContentAsByteArray()).path("id").asText();
    http.perform(post("/api/lab/drills/recipes").contentType("application/json").content(body))
      .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
    http.perform(post("/api/lab/drills/recipes").contentType("application/json").content(body.replace("140", "160")))
      .andExpect(status().isConflict());
    http.perform(get("/api/lab/drills/recipes")).andExpect(status().isOk())
      .andExpect(jsonPath("$[?(@.id == '" + id + "')].parameters.sqlDelayMs").value(org.hamcrest.Matchers.contains(140)));
    http.perform(post("/api/lab/drills/recipes/mixed-http/remove").contentType("application/json").content("{}"))
      .andExpect(status().isBadRequest());
    store.save("other-document", id, "keep");
    http.perform(post("/api/lab/drills/recipes/" + id + "/remove").contentType("application/json").content("{}"))
      .andExpect(status().isOk());
    assertThat(store.get("other-document", id, String.class)).isEqualTo("keep");
    http.perform(get("/api/lab/drills/recipes")).andExpect(jsonPath("$[?(@.id == '" + id + "')]").isEmpty());
    assertThat(lab.state().windowId()).isEqualTo(windowId);
  }

  @Test
  void validatesBeforeMutationAndBindsApplyToObservedWindow() throws Exception {
    var first = lab.state();
    String body = "{\"expectedWindow\":\"" + first.windowId() + "\",\"parameters\":" + MIXED + "}";
    try {
      http.perform(post("/api/lab/drills/activate").contentType("application/json").content(body.replace("140", "0.4")))
        .andExpect(status().isBadRequest());
      assertThat(lab.state().windowId()).isEqualTo(first.windowId());
      var result = http.perform(post("/api/lab/drills/activate").contentType("application/json").content(body))
        .andExpect(status().isOk()).andExpect(jsonPath("$.parameters.partnerStatus").value(503)).andReturn();
      String id = json.readTree(result.getResponse().getContentAsByteArray()).path("windowId").asText();
      assertThat(id).isNotEqualTo(first.windowId());
      http.perform(post("/api/lab/drills/activate").contentType("application/json").content(body)).andExpect(status().isConflict());
      var metrics = lab.awaitSamples(id, lab.state().startedAt(), 6, Duration.ofSeconds(6));
      assertThat(metrics.errors()).isEqualTo(metrics.samples());
      assertThat(metrics.meanSqlMs()).isGreaterThanOrEqualTo(120);
      var observed = http.perform(get("/api/lab/drills/windows/{id}/observations", id))
        .andExpect(status().isOk()).andExpect(jsonPath("$.metrics.windowId").value(id)).andReturn();
      var snapshot = json.readTree(observed.getResponse().getContentAsByteArray());
      assertThat(snapshot.at("/metrics/samples").intValue()).isGreaterThanOrEqualTo(6);
      int outcomes = 0;
      for (var count : snapshot.path("outcomes")) outcomes += count.intValue();
      assertThat(outcomes).isEqualTo(snapshot.at("/metrics/samples").intValue());
      assertThat(snapshot.at("/metrics/errors").intValue()).isEqualTo(outcomes);
      assertThat(snapshot.path("traces").size()).isEqualTo(5);
      for (int i = 0; i < snapshot.path("traces").size(); i++) {
        var trace = snapshot.path("traces").get(i);
        assertThat(trace.path("id").asText()).isEqualTo(snapshot.at("/metrics/traceIds/" + i).asText());
        assertThat(trace.path("spans").size()).isGreaterThan(0);
      }
      http.perform(get("/api/lab/drills/windows/{id}/observations", first.windowId())).andExpect(status().isConflict());
    } finally {
      lab.activate(LabService.Scenario.HEALTHY);
    }
  }
}
