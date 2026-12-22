package dev.portfolio.opspilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.portfolio.opspilot.telemetry.*;
import dev.portfolio.opspilot.workflow.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Protocol fixture only: never represents a real monitored service. */
class PrometheusTest {

  HttpServer server;
  String base;
  volatile String mode = "ok";
  final List<String> requests = new CopyOnWriteArrayList<>();
  final List<String> auth = new CopyOnWriteArrayList<>();
  final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
  DocumentStore store;

  @BeforeEach
  void setup() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/prom/api/v1/", exchange -> {
      requests.add(exchange.getRequestURI().toString());
      auth.add(Objects.toString(exchange.getRequestHeaders().getFirst("Authorization"), ""));
      boolean range = exchange.getRequestURI().getPath().endsWith("query_range");
      int status = 200;
      String body;
      switch (mode) {
        case "error" -> {
          status = 401;
          body = "unit-test-secret must never be echoed";
        }
        case "redirect" -> {
          status = 302;
          exchange.getResponseHeaders().set("Location", base + "/redirected");
          body = "redirect";
        }
        case "large" -> body = "x".repeat(1024 * 1024 + 100);
        case "slow" -> {
          try {
            Thread.sleep(5500);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          body = "{}";
        }
        case "invalid" -> body = "not json";
        case "scalar" -> body = "{\"status\":\"success\",\"data\":{\"resultType\":\"scalar\",\"result\":[1,\"1\"]}}";
        case "histogram" -> body =
          "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[{\"metric\":{},\"histogram\":[1,{}]}]}}";
        case "empty" -> body =
          "{\"status\":\"success\",\"data\":{\"resultType\":\"" + (range ? "matrix" : "vector") + "\",\"result\":[]}}";
        case "partial" -> {
          if (range) {
            status = 503;
            body = "query failed";
          } else body = result(false, 1);
        }
        default -> body = result(range, mode.equals("many") ? 21 : 1);
      }
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      try {
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
      } catch (java.io.IOException ignored) {
      } finally {
        exchange.close();
      }
    });
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort() + "/prom";
    var ds = new DriverManagerDataSource("jdbc:h2:mem:prom_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
    store = new DocumentStore(new JdbcTemplate(ds), json);
  }

  String result(boolean range, int count) {
    var values = new ArrayList<Object>();
    long now = Instant.now().getEpochSecond();
    for (int i = 0; i < count; i++) values.add(
      Map.of(
        "metric",
        Map.of("instance", "fixture-" + i),
        range ? "values" : "value",
        range ? List.of(List.of(now - 30, "1"), List.of(now - 15, "NaN"), List.of(now, "+Inf")) : List.of(now, "1")
      )
    );
    try {
      return json.writeValueAsString(
        Map.of(
          "status",
          "success",
          "warnings",
          List.of("unit-test-secret warning"),
          "data",
          Map.of("resultType", range ? "matrix" : "vector", "result", values)
        )
      );
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  PrometheusService service() {
    return new PrometheusService(json, store, base, "unit-test-secret", "");
  }

  PrometheusClient client() {
    return new PrometheusClient(json, base, "unit-test-secret");
  }

  @AfterEach
  void close() {
    server.stop(0);
  }

  @Test
  void capturesBothQueryTypesAtSameEndAndPersistsSourceWithoutToken() throws Exception {
    var service = service();
    String job = "checkout\"} or up{job=\"other";
    var snapshot = service.capture("up", job, 15);
    assertThat(snapshot.source()).isEqualTo("PROMETHEUS");
    assertThat(snapshot.expression()).isEqualTo("up{job=" + json.writeValueAsString(job) + "}");
    assertThat(snapshot.status()).isEqualTo("COMPLETE");
    assertThat(requests).hasSize(2);
    assertThat(requests.get(0)).contains("/prom/api/v1/query?", "time=" + snapshot.end());
    assertThat(requests.get(1)).contains("/prom/api/v1/query_range?", "end=" + snapshot.end(), "step=15");
    assertThat(auth).containsOnly("Bearer unit-test-secret");
    assertThat(snapshot.range().series().getFirst().points().get(1).value()).isNull();
    assertThat(snapshot.range().series().getFirst().points().get(2).value()).isNull();
    assertThat(snapshot.range().series().getFirst().points().get(1).raw()).isEqualTo("NaN");
    assertThat(new PrometheusService(json, store, "", "", "").get(snapshot.id())).isEqualTo(snapshot);
    assertThat(json.writeValueAsString(snapshot)).doesNotContain("unit-test-secret");
    assertThat(json.writeValueAsString(service.status())).doesNotContain("unit-test-secret");
  }

  @Test
  void emptyPartialAndFailureRemainDistinctAndAreSaved() {
    var service = service();
    mode = "empty";
    assertThat(service.capture("up", "fixture", 5).status()).isEqualTo("NO_DATA");
    mode = "partial";
    assertThat(service.capture("up", "fixture", 5).status()).isEqualTo("PARTIAL");
    mode = "error";
    var failed = service.capture("up", "fixture", 5);
    assertThat(failed.status()).isEqualTo("FAILED");
    assertThat(failed.instant().message()).contains("401").doesNotContain("unit-test-secret");
    assertThat(service.history()).hasSize(3);
  }

  @Test
  void boundsResultsAndRejectsLargeInvalidOrRedirectedResponses() {
    var client = client();
    mode = "many";
    var many = client.query("up", 0, 60, 15, true);
    assertThat(many.truncated()).isTrue();
    assertThat(many.series()).hasSize(20);
    mode = "large";
    assertThat(client.query("up", 0, 60, 15, false).status()).isEqualTo("ERROR");
    mode = "invalid";
    assertThat(client.query("up", 0, 60, 15, false).status()).isEqualTo("ERROR");
    mode = "scalar";
    assertThat(client.query("up", 0, 60, 15, false).status()).isEqualTo("ERROR");
    mode = "histogram";
    assertThat(client.query("up", 0, 60, 15, false).status()).isEqualTo("ERROR");
    mode = "redirect";
    assertThat(client.query("up", 0, 60, 15, false).message()).contains("302");
    assertThat(requests).noneMatch(r -> r.contains("redirected"));
  }

  @Test
  void queryTimeoutDoesNotHangForever() {
    mode = "slow";
    long start = System.nanoTime();
    var result = client().query("up", 0, 60, 15, false);
    assertThat(result.status()).isEqualTo("ERROR");
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(6500);
  }

  @Test
  void validatesConfigurationAndApiAndExportsStoredSnapshot() throws Exception {
    assertThatThrownBy(() -> new PrometheusClient(json, "https://user:pass@example.com", "")).isInstanceOf(
      IllegalArgumentException.class
    );
    assertThatThrownBy(() -> new PrometheusClient(json, "http://example.com", "token")).isInstanceOf(
      IllegalArgumentException.class
    );
    var disabled = new PrometheusService(json, store, "", "", "");
    assertThat(disabled.status().get("configured")).isEqualTo(false);
    assertThatThrownBy(() -> disabled.capture("up", "fixture", 5)).isInstanceOf(IllegalStateException.class);
    var service = service();
    assertThatThrownBy(() -> service.capture("unknown", "fixture", 5)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.capture("up", "fixture", 1000)).isInstanceOf(IllegalArgumentException.class);
    assertThat(requests).isEmpty();
    var http = MockMvcBuilders.standaloneSetup(new PrometheusController(service))
      .setControllerAdvice(new ApiErrors())
      .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
      .build();
    var response = http
      .perform(
        post("/api/prometheus/snapshots")
          .contentType("application/json")
          .content("{\"queryId\":\"up\",\"job\":\"fixture\",\"minutes\":5}")
      )
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.source").value("PROMETHEUS"))
      .andReturn();
    String id = json.readTree(response.getResponse().getContentAsString()).path("id").asText();
    http
      .perform(get("/api/prometheus/snapshots/" + id + "/export"))
      .andExpect(status().isOk())
      .andExpect(header().string("Content-Disposition", "attachment; filename=prometheus-snapshot.json"));
    http
      .perform(post("/api/prometheus/snapshots").contentType("application/json").content("{}"))
      .andExpect(status().isBadRequest());
    http.perform(get("/api/prometheus/snapshots/missing")).andExpect(status().isNotFound());
  }
}
