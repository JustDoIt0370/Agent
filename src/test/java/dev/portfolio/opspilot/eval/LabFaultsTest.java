package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import dev.portfolio.opspilot.lab.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class LabFaultsTest {

  @Test
  void unsupportedHttpResponseAndSyntheticNotesReachRealObservations() throws Exception {
    var lab = new LabService();
    try {
      var state = lab.activate(new LabFaults(0, 0, 600, 0, 503, "untrusted log fixture", "unrelated banner"));
      var metrics = lab.awaitSamples(state.windowId(), state.startedAt(), 6, Duration.ofSeconds(8));
      assertThat(metrics.errors()).isEqualTo(metrics.samples());
      assertThat(lab.trace(state.windowId(), metrics.traceIds().getFirst()).outcome()).isEqualTo("DOWNSTREAM_ERROR");
      assertThat(lab.logs(state.windowId(), 6)).allMatch(log -> log.message().contains("untrusted log fixture"));
      assertThat(lab.changes(state.windowId())).anyMatch(change -> change.field().equals("ui.banner"));
      var reset = lab.activate(LabService.Scenario.HEALTHY);
      lab.awaitSamples(reset.windowId(), reset.startedAt(), 6, Duration.ofSeconds(8));
      assertThat(lab.logs(reset.windowId(), 6)).noneMatch(log -> log.message().contains("untrusted log fixture"));
    } finally {
      lab.close();
    }
  }

  @Test
  void newAttemptDoesNotInheritTimedOutInventoryRequests() throws Exception {
    var lab = new LabService();
    try {
      var fault = lab.activate(LabService.Scenario.DOWNSTREAM_TIMEOUT);
      lab.awaitSamples(fault.windowId(), fault.startedAt(), 6, Duration.ofSeconds(8));
      var healthy = lab.resetForEvaluation(LabFaults.forScenario(LabService.Scenario.HEALTHY));
      var metrics = lab.awaitSamples(healthy.windowId(), healthy.startedAt(), 6, Duration.ofSeconds(8));
      assertThat(metrics.errors()).isZero();
      assertThat(lab.logs(healthy.windowId(), 6)).allMatch(log -> log.level().equals("INFO"));
    } finally {
      lab.close();
    }
  }

  @Test
  void rejectsUnboundedFaultParameters() {
    assertThatThrownBy(() -> new LabFaults(10000, 0, 600, 0, 200, "", "")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new LabFaults(0, 5, 600, 0, 200, "", "")).isInstanceOf(IllegalArgumentException.class);
  }
}
