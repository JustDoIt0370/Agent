package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.lab.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = { "spring.datasource.url=jdbc:h2:mem:hidden-changes", "agent.api-key=" })
class HiddenChangesTest {

  @Autowired
  LabService lab;

  @Autowired
  ToolExecutor tools;

  @Autowired
  ObjectMapper json;

  @Test
  void mockObservesFilteredOrByteIdenticalChanges() throws Exception {
    var faults = new LabFaults(160, 1, 600, 600, 503, "", "banner");
    try {
      for (boolean hide : List.of(false, true)) {
        var state = lab.resetForEvaluation(faults, hide);
        var original = json.valueToTree(lab.changes(state.windowId()));
        var gateway = new MockGateway(
          List.of((m, e) -> {
            var actual = tools.execute(
              "get_recent_changes",
              json.createObjectNode(),
              state.windowId(),
              state.startedAt(),
              List.of(),
              new HashMap<>()
            );
            assertThat(actual.toString()).isEqualTo(original.toString());
            var fields = new ArrayList<String>();
            actual.forEach(c -> fields.add(c.path("field").asText()));
            assertThat(fields).contains("workload.concurrency", "ui.banner");
            if (hide) assertThat(fields).containsExactly("workload.concurrency", "ui.banner");
            else assertThat(fields).contains(
              "checkout.sqlDelayMs",
              "inventory.latencyMs",
              "checkout.reservedConnections",
              "inventory.responseStatus"
            );
            return EvalFixtures.call("get_recent_changes", Map.of());
          })
        );
        gateway.next(List.of(), List.of());
      }
      assertThat(EvalOptions.parse(new String[] {}).hideFaultChanges()).isFalse();
      assertThat(EvalOptions.parse(new String[] { "--hide-fault-changes=true" }).hideFaultChanges()).isTrue();
      assertThatThrownBy(() -> EvalOptions.parse(new String[] { "--hide-fault-changes=yes" })).isInstanceOf(
        IllegalArgumentException.class
      );
    } finally {
      lab.resetForEvaluation(LabFaults.forScenario(LabService.Scenario.HEALTHY));
    }
  }
}
