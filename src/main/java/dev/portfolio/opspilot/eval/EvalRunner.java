package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.lab.LabService;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

@Service
public class EvalRunner {

  private static final String QUESTION = "根据当前观测判断服务健康状况，引用证据并选择受支持的动作。";
  private final LabService lab;
  private final AgentEngine engine;
  private final BaselineGateway baseline;
  private final SpringAiGateway live;
  private final AgentSettings settings;
  private final DocumentStore store;
  private final ObjectMapper json;

  public EvalRunner(
    LabService lab,
    AgentEngine engine,
    BaselineGateway baseline,
    SpringAiGateway live,
    AgentSettings settings,
    DocumentStore store,
    ObjectMapper json
  ) {
    this.lab = lab;
    this.engine = engine;
    this.baseline = baseline;
    this.live = live;
    this.settings = settings;
    this.store = store;
    this.json = json;
  }

  public EvaluationReport run(CaseCatalog.Dataset dataset, EvalOptions options) {
    if (options.gateway().equals("model") && !settings.liveAvailable()) throw new IllegalStateException("模型未配置");
    return run(dataset, options, () -> options.gateway().equals("model") ? live : baseline);
  }

  public EvaluationReport run(CaseCatalog.Dataset dataset, EvalOptions options, Supplier<ModelGateway> gateways) {
    var results = new ArrayList<EvaluationReport.Attempt>();
    String cleanupError = null;
    String promptHash = "unavailable";
    Instant created = Instant.now();
    try {
      // Each repeat uses the same case order; report contains every attempt, including failures.
      for (int repetition = 1; repetition <= options.k(); repetition++) {
        for (var item : dataset.cases()) {
          var result = attempt(item, repetition, options, gateways.get());
          results.add(result);
          try {
            promptHash = store
              .get("context", result.investigation().id(), JsonNode.class)
              .path("promptSha256")
              .asText();
          } catch (NoSuchElementException ignored) {}
          System.out.printf(
            "eval %s repeat=%d status=%s passed=%s%n",
            item.id(),
            repetition,
            result.investigation().status(),
            result.passed()
          );
        }
      }
    } finally {
      try {
        lab.activate(LabService.Scenario.HEALTHY);
      } catch (RuntimeException e) {
        cleanupError = "恢复健康窗口失败：" + e.getClass().getSimpleName();
      }
    }
    return new EvaluationReport(
      1,
      UUID.randomUUID().toString(),
      created,
      options.gateway(),
      options.gateway().equals("model") ? settings.model() : "RULE_BASELINE",
      promptHash,
      dataset.sha256(),
      ScoringPolicy.CURRENT.id(),
      options.k(),
      new EvaluationReport.Pricing(options.inputPrice(), options.outputPrice(), options.currency()),
      dataset.cases(),
      EvalStatistics.summarize(results, options.k()),
      List.copyOf(results),
      cleanupError,
      options.hideFaultChanges()
    );
  }

  private EvaluationReport.Attempt attempt(EvalCase item, int repetition, EvalOptions options, ModelGateway gateway) {
    var audit = new GatewayAudit(gateway);
    long start = System.nanoTime();
    Investigation run;
    try {
      var state = lab.resetForEvaluation(item.injection(), options.hideFaultChanges());
      run = engine.execute(
        engine.prepare(state.windowId(), options.gateway().equals("model") ? "MODEL" : "BASELINE", QUESTION),
        audit
      );
    } catch (RuntimeException e) {
      run = new Investigation(
        UUID.randomUUID().toString(),
        "unavailable",
        Instant.now(),
        options.gateway().toUpperCase(Locale.ROOT),
        QUESTION,
        "FAILED",
        List.of(),
        List.of(),
        null,
        "评测初始化或执行失败：" + e.getClass().getSimpleName(),
        0,
        0,
        0
      );
    }
    return EvalScorer.score(
      item,
      repetition,
      run,
      audit.snapshot(),
      options,
      TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
      json
    );
  }
}
