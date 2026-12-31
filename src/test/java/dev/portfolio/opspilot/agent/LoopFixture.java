package dev.portfolio.opspilot.agent;

import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.eval.MockGateway;
import dev.portfolio.opspilot.lab.*;
import dev.portfolio.opspilot.workflow.DocumentStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.*;
import org.springframework.ai.chat.messages.*;

final class LoopFixture implements AutoCloseable {

  // Match spring.jackson.serialization.write-dates-as-timestamps=false: numeric timestamps lose
  // nanosecond precision when read back as doubles, which breaks round-trip checks on Linux.
  final ObjectMapper json = new ObjectMapper()
    .findAndRegisterModules()
    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  final LabService lab = mock(LabService.class);
  final ToolExecutor tools = spy(new ToolExecutor(lab, new Runbooks(), json, mock(JvmInspector.class)));
  final MeterRegistry meters = new SimpleMeterRegistry();
  final AgentEngine engine;
  final Instant since = Instant.parse("2026-01-01T00:00:00Z");

  LoopFixture() {
    this(8, 12);
  }

  LoopFixture(int rounds, int calls) {
    when(lab.state()).thenReturn(
      new LabService.State("window", LabService.Scenario.HEALTHY, false, true, "checkout", since, null)
    );
    when(lab.metrics("window", since)).thenReturn(
      new LabService.Metrics("window", since, 6, 0, 0, 20, 0, 0, 15, 0, 4, 0, 4, List.of("trace"))
    );
    when(lab.trace("window", "trace")).thenReturn(new LabService.Trace("trace", since, 20, "OK", List.of()));
    engine = new AgentEngine(
      new AgentSettings("", "", "mock", rounds, calls, 60, 22, ""),
      new BaselineGateway(json),
      null,
      tools,
      mock(DocumentStore.class),
      lab,
      new RunMetrics(meters),
      json
    );
  }

  LabScope scope() {
    return new LabScope(lab, tools, "window", null);
  }

  Investigation run(List<MockGateway.Step> script) {
    return engine.execute(engine.prepare("window", "BASELINE", "protocol fixture"), new MockGateway(script));
  }

  List<MockGateway.Step> observations() {
    return new ArrayList<>(
      List.of(
        (m, e) -> call("get_metrics", "{}"),
        (m, e) -> call("get_trace", "{\"traceId\":\"trace\"}"),
        (m, e) -> call("search_runbooks", "{\"query\":\"HEALTHY\"}")
      )
    );
  }

  ModelGateway.Turn finish(List<Investigation.Evidence> evidence) {
    return call(
      "finish_diagnosis",
      json
        .valueToTree(
          Map.of(
            "causeCode",
            "HEALTHY",
            "summary",
            "当前窗口正常",
            "confidence",
            .9,
            "evidenceIds",
            evidence.stream().map(Investigation.Evidence::id).toList(),
            "runbookId",
            "RB-HEALTH-001",
            "actionKey",
            "NONE"
          )
        )
        .toString()
    );
  }

  static ModelGateway.Turn call(String name, String args) {
    return new ModelGateway.Turn(
      AssistantMessage.builder()
        .content("读取证据或提交结论")
        .toolCalls(List.of(new AssistantMessage.ToolCall(UUID.randomUUID().toString(), "function", name, args)))
        .build(),
      10,
      5
    );
  }

  @Override
  public void close() {
    engine.close();
  }
}
