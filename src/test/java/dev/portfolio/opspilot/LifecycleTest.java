package dev.portfolio.opspilot;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.portfolio.opspilot.lab.LabService;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class LifecycleTest {

  @Test
  void closesContainerDuringDownstreamTimeoutWithoutLeakingWorkers() {
    Set<Thread> existing = Thread.getAllStackTraces().keySet();
    var context = new AnnotationConfigApplicationContext(LabService.class);
    Set<Thread> owned;
    try {
      var lab = context.getBean(LabService.class);
      var state = lab.activate(LabService.Scenario.DOWNSTREAM_TIMEOUT);
      lab.awaitSamples(state.windowId(), state.startedAt(), 6, Duration.ofSeconds(8));
      owned = Thread.getAllStackTraces()
        .keySet()
        .stream()
        .filter(t -> !existing.contains(t))
        .filter(t -> t.getName().startsWith("opspilot-") || t.getName().equals("HTTP-Dispatcher"))
        .collect(Collectors.toSet());
      assertThat(owned).isNotEmpty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    } finally {
      assertTimeoutPreemptively(Duration.ofSeconds(10), context::close);
    }
    assertThat(owned).allMatch(t -> !t.isAlive(), "owned workers and HTTP dispatcher terminate");
  }
}
