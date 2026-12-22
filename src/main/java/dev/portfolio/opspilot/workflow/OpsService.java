package dev.portfolio.opspilot.workflow;

import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.lab.LabService;
import dev.portfolio.opspilot.lab.RecipeParameters;
import dev.portfolio.opspilot.lab.RecipeWindow;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class OpsService {

  private static final Logger log = LoggerFactory.getLogger(OpsService.class);

  public record Approval(
    String id,
    String runId,
    String windowId,
    String actionKey,
    String status,
    Instant approvedAt,
    Instant appliedAt,
    LabService.Metrics verification,
    String message
  ) {}

  public record EvalCase(
    String scenario,
    String expected,
    String actual,
    boolean passed,
    String runId,
    int toolCalls,
    long durationMs
  ) {}

  public record Evaluation(
    String id,
    String mode,
    String status,
    Instant createdAt,
    List<EvalCase> cases,
    int total,
    int passed,
    String error
  ) {
    public Evaluation {
      cases = List.copyOf(cases);
    }
  }

  private final LabService lab;
  private final AgentEngine engine;
  private final DocumentStore store;
  private final AgentSettings settings;
  private final RepairWorkflow repairs;
  private final ExecutorService jobs = Executors.newSingleThreadExecutor(ResourceShutdown.threads("operations"));
  private volatile String busy = "";

  public OpsService(LabService lab, AgentEngine engine, DocumentStore store, AgentSettings settings) {
    this.lab = lab;
    this.engine = engine;
    this.store = store;
    this.settings = settings;
    this.repairs = new RepairWorkflow(lab, store);
  }

  @PostConstruct
  void recover() {
    for (Approval a : store.list("approval", Approval.class))
      if (Set.of("APPLYING", "VERIFYING").contains(a.status())) store.save(
        "approval",
        a.id(),
        new Approval(
          a.id(),
          a.runId(),
          a.windowId(),
          a.actionKey(),
          "INTERRUPTED",
          a.approvedAt(),
          a.appliedAt(),
          a.verification(),
          "服务已重启，旧窗口已失效；不会重复执行动作。"
        )
      );
    for (Evaluation e : store.list("evaluation", Evaluation.class))
      if (e.status().equals("RUNNING")) store.save(
        "evaluation",
        e.id(),
        new Evaluation(
          e.id(),
          e.mode(),
          "FAILED",
          e.createdAt(),
          e.cases(),
          e.total(),
          e.passed(),
          "服务重启导致评测中断"
        )
      );
  }

  public String busy() {
    return busy;
  }

  private synchronized void begin(String operation) {
    if (!busy.isEmpty()) throw new IllegalStateException("当前正在执行 " + busy + "，完成后可继续操作");
    busy = operation;
  }

  private synchronized void end() {
    busy = "";
  }

  public synchronized LabService.State activate(LabService.Scenario scenario) {
    begin("故障切换");
    try {
      var state = lab.activate(scenario);
      log.info("Lab scenario activated: scenario={} window={}", scenario, state.windowId());
      return state;
    } finally {
      end();
    }
  }

  public synchronized RecipeWindow activateRecipe(String expectedWindow, RecipeParameters parameters) {
    begin("演练配置切换");
    try {
      lab.requireWindow(expectedWindow);
      lab.openIsolatedWindow(parameters.faults());
      return lab.recipeWindow();
    } finally {
      end();
    }
  }

  public Investigation investigate(String mode, String question) {
    return investigate(mode, question, UUID.randomUUID().toString(), null);
  }

  synchronized Investigation investigate(String mode, String question, String runId, String sourceRunId) {
    begin("诊断调查");
    try {
      var run = engine.prepare(lab.state().windowId(), mode, question, runId, sourceRunId);
      jobs.submit(() -> {
        try {
          if (sourceRunId == null) engine.execute(run);
          else engine.executeFreshBaseline(run);
        } catch (RuntimeException e) {
          // Exceptions inside a submitted Runnable are otherwise swallowed by the Future.
          log.error("Background investigation job failed: runId={}", run.id(), e);
        } finally {
          end();
        }
      });
      return run;
    } catch (RuntimeException e) {
      end();
      throw e;
    }
  }

  public List<Investigation> investigations() {
    return store.list("run", Investigation.class);
  }

  public Investigation investigation(String id) {
    return store.get("run", id, Investigation.class);
  }

  public Approval approval(String id) {
    try {
      return store.get("approval", id, Approval.class);
    } catch (NoSuchElementException e) {
      return null;
    }
  }

  public synchronized Approval approve(String id, String expectedWindow) {
    Approval previous = approval(id);
    if (previous != null) {
      if (!previous.windowId().equals(expectedWindow)) throw new IllegalStateException("审批窗口不匹配");
      return previous;
    }
    Investigation run = investigation(id);
    if (
      !run.status().equals("COMPLETED") || run.diagnosis() == null || run.diagnosis().actionKey().equals("NONE")
    ) throw new IllegalStateException("此诊断没有可执行的修复动作");
    if (!run.windowId().equals(expectedWindow)) throw new IllegalStateException("审批窗口不匹配");
    if (run.createdAt().plus(Duration.ofMinutes(20)).isBefore(Instant.now())) throw new IllegalStateException(
      "诊断超过 20 分钟，请重新采样后审批"
    );
    lab.requireWindow(run.windowId());
    begin("修复与验证");
    try {
      var receipt = new Approval(
        id,
        id,
        run.windowId(),
        run.diagnosis().actionKey(),
        "APPLYING",
        Instant.now(),
        null,
        null,
        "人工确认已记录，准备执行本地白名单动作"
      );
      store.save("approval", id, receipt);
      log.info("Repair approved: runId={} action={} window={}", id, receipt.actionKey(), receipt.windowId());
      jobs.submit(() -> {
        try {
          repairs.execute(receipt);
        } catch (RuntimeException e) {
          log.error("Background repair job failed: runId={}", id, e);
        } finally {
          end();
        }
      });
      return receipt;
    } catch (RuntimeException e) {
      end();
      throw e;
    }
  }

  public synchronized Evaluation evaluate(String mode) {
    if (!Set.of("BASELINE", "MODEL").contains(mode)) throw new IllegalArgumentException("未知诊断模式");
    if (mode.equals("MODEL") && !settings.liveAvailable()) throw new IllegalStateException("模型未配置");
    begin("场景评测");
    try {
      var report = new Evaluation(UUID.randomUUID().toString(), mode, "RUNNING", Instant.now(), List.of(), 4, 0, null);
      store.save("evaluation", report.id(), report);
      jobs.submit(() -> performEvaluation(report));
      return report;
    } catch (RuntimeException e) {
      end();
      throw e;
    }
  }

  private void performEvaluation(Evaluation report) {
    var cases = new ArrayList<EvalCase>();
    String error = null;
    try {
      for (var scenario : LabService.Scenario.values()) {
        var state = lab.activate(scenario);
        var run = engine.execute(
          engine.prepare(state.windowId(), report.mode(), "根据当前观测判断服务健康状况，引用证据。")
        );
        String actual = run.diagnosis() == null ? "FAILED" : run.diagnosis().causeCode();
        boolean passed =
          actual.equals(scenario.name()) && run.status().equals("COMPLETED") && run.evidence().size() >= 3;
        int toolCalls = (int) run.steps().stream().filter(step -> !step.tool().isEmpty()).count();
        cases.add(
          new EvalCase(
            scenario.name(),
            scenario.name(),
            actual,
            passed,
            run.id(),
            toolCalls,
            run.durationMs()
          )
        );
        store.save("evaluation", report.id(), evaluation(report, "RUNNING", cases, null));
      }
    } catch (Exception e) {
      error = "评测中断，请检查服务状态后重试";
      log.error("Evaluation {} aborted after {} cases", report.id(), cases.size(), e);
    } finally {
      try {
        lab.activate(LabService.Scenario.HEALTHY);
      } catch (Exception e) {
        error = "评测结束时未能恢复健康窗口，请手动切换";
        log.error("Evaluation {} could not restore healthy window", report.id(), e);
      }
      log.info(
        "Evaluation finished: id={} mode={} passed={}/{} error={}",
        report.id(),
        report.mode(),
        cases.stream().filter(EvalCase::passed).count(),
        cases.size(),
        error == null ? "-" : error
      );
      store.save("evaluation", report.id(), evaluation(report, error == null ? "COMPLETED" : "FAILED", cases, error));
      end();
    }
  }

  private Evaluation evaluation(Evaluation original, String status, List<EvalCase> cases, String error) {
    return new Evaluation(
      original.id(),
      original.mode(),
      status,
      original.createdAt(),
      cases,
      original.total(),
      (int) cases.stream().filter(EvalCase::passed).count(),
      error
    );
  }

  public List<Evaluation> evaluations() {
    return store.list("evaluation", Evaluation.class);
  }

  public Evaluation evaluation(String id) {
    return store.get("evaluation", id, Evaluation.class);
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(jobs);
  }
}
