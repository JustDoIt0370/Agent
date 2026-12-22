package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.databind.JsonNode;
import dev.portfolio.opspilot.lab.LabService;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.ai.tool.ToolCallback;

/** 故障实验室的调查边界：绑定一个故障窗口，窗口变化后调查立即失效。 */
final class LabScope implements InvestigationScope {

  private final LabService lab;
  private final ToolExecutor executor;
  private final String window;
  private final Instant sampleFrom;
  private final Map<String, LabService.Trace> pinnedTraces = new HashMap<>();
  private Instant since;

  LabScope(LabService lab, ToolExecutor executor, String window, Instant sampleFrom) {
    this.lab = lab;
    this.executor = executor;
    this.window = window;
    this.sampleFrom = sampleFrom;
  }

  @Override
  public String promptVersion() {
    return InvestigationContext.VERSION;
  }

  @Override
  public String systemPrompt() {
    return InvestigationContext.SYSTEM;
  }

  @Override
  public String userMessage(String question) {
    return "调查当前 checkout-service 窗口。用户关注：" + question;
  }

  @Override
  public List<ToolCallback> tools() {
    return ToolCatalog.TOOLS;
  }

  @Override
  public void awaitReady() throws InterruptedException {
    since = sampleFrom == null ? lab.state().startedAt() : sampleFrom;
    lab.awaitSamples(window, since, 6, Duration.ofSeconds(8));
  }

  @Override
  public void requireActive() {
    lab.requireWindow(window);
  }

  @Override
  public JsonNode execute(String tool, JsonNode args, List<Investigation.Evidence> evidence) {
    return executor.execute(tool, args, window, since, evidence, pinnedTraces);
  }

  @Override
  public Investigation.Diagnosis validateDiagnosis(JsonNode args, List<Investigation.Evidence> evidence) {
    return executor.validateDiagnosis(args, evidence);
  }
}
