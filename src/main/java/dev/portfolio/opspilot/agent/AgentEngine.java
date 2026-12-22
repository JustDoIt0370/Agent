package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.lab.LabService;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import dev.portfolio.opspilot.workflow.DocumentStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * 管理一次调查的生命周期：校验模式、写入 PENDING 记录、等待样本、运行 {@link AgentLoop}、处理异常并落库。
 *
 * <p>调用方：OpsService、EvalRunner。
 * <ul>
 *   <li>{@code modelWorkers}：模型调用专用的有界线程池（2 个线程、队列长度 2，满时拒绝），避免慢请求占满服务线程。</li>
 *   <li>{@link #recover()}：启动时把上次进程遗留的 PENDING/RUNNING 调查标记为中断。</li>
 *   <li>{@link #prepare}：校验模式并写入 PENDING 记录。</li>
 *   <li>{@link #executeLogged}：等待取证条件就绪（实验室需至少 6 个样本），再运行 AgentLoop。</li>
 * </ul>
 */
@Service
public class AgentEngine {

  private static final Logger log = LoggerFactory.getLogger(AgentEngine.class);

  private final AgentSettings settings;
  private final BaselineGateway baseline;
  private final SpringAiGateway live;
  private final ToolExecutor executor;
  private final DocumentStore store;
  private final LabService lab;
  private final ObjectMapper json;
  private final ExecutorService modelWorkers = new ThreadPoolExecutor(
    2,
    2,
    0,
    TimeUnit.SECONDS,
    new ArrayBlockingQueue<>(2),
    ResourceShutdown.threads("agent"),
    new ThreadPoolExecutor.AbortPolicy()
  );

  public AgentEngine(
    AgentSettings settings,
    BaselineGateway baseline,
    SpringAiGateway live,
    ToolExecutor executor,
    DocumentStore store,
    LabService lab,
    ObjectMapper json
  ) {
    this.settings = settings;
    this.baseline = baseline;
    this.live = live;
    this.executor = executor;
    this.store = store;
    this.lab = lab;
    this.json = json;
  }

  @PostConstruct
  void recover() {
    store
      .list("run", Investigation.class)
      .stream()
      .filter(r -> Set.of("PENDING", "RUNNING").contains(r.status()))
      .forEach(r -> {
        log.warn("Marking unfinished investigation as interrupted after restart: runId={} status={}", r.id(), r.status());
        store.save("run", r.id(), r.interrupted());
      });
  }

  public Investigation prepare(String window, String mode, String question) {
    return prepare(window, mode, question, UUID.randomUUID().toString(), null);
  }

  public Investigation prepare(String window, String mode, String question, String runId, String sourceRunId) {
    return prepare(window, mode, question, runId, sourceRunId, InvestigationContext.VERSION, InvestigationContext.SYSTEM);
  }

  /** 为实验室以外的调查对象创建记录；{@code target} 写入 windowId，用来标识调查对象。 */
  public Investigation prepare(String target, String mode, String question, InvestigationScope scope) {
    return prepare(target, mode, question, UUID.randomUUID().toString(), null, scope.promptVersion(), scope.systemPrompt());
  }

  private Investigation prepare(
    String window,
    String mode,
    String question,
    String runId,
    String sourceRunId,
    String promptVersion,
    String prompt
  ) {
    if (!Set.of("BASELINE", "MODEL").contains(mode)) throw new IllegalArgumentException("未知诊断模式");
    if (mode.equals("MODEL") && !settings.liveAvailable()) throw new IllegalStateException(
      "请配置 AGENT_API_KEY 后重启，再选择模型 Agent"
    );
    var run = new Investigation(
      runId,
      window,
      Instant.now(),
      mode,
      question,
      "PENDING",
      List.of(),
      List.of(),
      null,
      null,
      0,
      0,
      0
    );
    InvestigationContext.save(store, run, settings, sourceRunId, promptVersion, prompt);
    store.save("run", run.id(), run);
    return run;
  }

  public Investigation execute(Investigation run) {
    return execute(run, run.mode().equals("MODEL") ? live : baseline);
  }

  public Investigation executeFreshBaseline(Investigation run) {
    return execute(run, baseline, new LabScope(lab, executor, run.windowId(), run.createdAt()));
  }

  public Investigation execute(Investigation run, ModelGateway gateway) {
    return execute(run, gateway, new LabScope(lab, executor, run.windowId(), null));
  }

  /** MODEL 模式使用真实模型；BASELINE 模式使用调用方提供的规则。 */
  public Investigation execute(Investigation run, InvestigationScope scope, ModelGateway rules) {
    return execute(run, run.mode().equals("MODEL") ? live : rules, scope);
  }

  private Investigation execute(Investigation run, ModelGateway gateway, InvestigationScope scope) {
    MDC.put("runId", shortId(run.id()));
    try {
      return executeLogged(run, gateway, scope);
    } finally {
      MDC.remove("runId");
    }
  }

  private Investigation executeLogged(Investigation run, ModelGateway gateway, InvestigationScope scope) {
    long start = System.nanoTime();
    log.info(
      "Investigation started: mode={} gateway={} window={} question={}",
      run.mode(),
      gateway.getClass().getSimpleName(),
      run.windowId(),
      ToolOutput.shorten(run.question(), 120)
    );
    var loop = new AgentLoop(run, settings, scope, json, modelWorkers, start);
    String error = null;
    try {
      if (scope instanceof LabScope) {
        loop.add("STATUS", "等待至少 6 个完整请求样本", "", 0, "", "采样由真实 JDBC 和 HTTP 请求产生", null);
      }
      save(run, loop, "RUNNING", null, start);
      scope.awaitReady();
      loop.run(gateway, state -> save(run, state, "RUNNING", null, start));
    } catch (TimeoutException e) {
      error = "诊断超过时间预算，已停止等待模型";
      log.warn("Investigation exceeded time budget of {}s", settings.timeoutSeconds());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      error = "诊断已被中断";
      log.warn("Investigation interrupted");
    } catch (ExecutionException e) {
      error = "模型调用失败，请检查模型服务、工具调用兼容性和配置后重试";
      log.error("Model call failed", e.getCause() == null ? e : e.getCause());
    } catch (IllegalStateException e) {
      error = ToolOutput.shorten(e.getMessage(), 400);
      // Budget exhaustion and protocol violations are expected outcomes; keep the stack at DEBUG.
      log.warn("Investigation stopped: {}", error);
      log.debug("Investigation stop detail", e);
    } catch (Exception e) {
      error = "诊断执行失败，请重试并查看服务日志";
      log.error("Investigation failed unexpectedly", e);
    }
    if (error != null) {
      loop.diagnosis = null;
      loop.add("ERROR", "调查已停止", "", 0, "", error, null);
    }
    var result = save(run, loop, error == null ? "COMPLETED" : "FAILED", error, start);
    log.info(
      "Investigation finished: status={} cause={} action={} steps={} evidence={} tokens(in/out)={}/{} durationMs={}",
      result.status(),
      result.diagnosis() == null ? "-" : result.diagnosis().causeCode(),
      result.diagnosis() == null ? "-" : result.diagnosis().actionKey(),
      result.steps().size(),
      result.evidence().size(),
      result.inputTokens(),
      result.outputTokens(),
      result.durationMs()
    );
    return result;
  }

  static String shortId(String id) {
    return id == null || id.length() <= 8 ? String.valueOf(id) : id.substring(0, 8);
  }

  private Investigation save(Investigation run, AgentLoop loop, String status, String error, long start) {
    var snapshot = new Investigation(
      run.id(),
      run.windowId(),
      run.createdAt(),
      run.mode(),
      run.question(),
      status,
      loop.steps,
      loop.evidence,
      loop.diagnosis,
      error,
      loop.inputTokens,
      loop.outputTokens,
      AgentLoop.elapsed(start)
    );
    store.save("run", run.id(), snapshot);
    return snapshot;
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(modelWorkers);
  }
}
