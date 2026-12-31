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
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * 管理一次调查的生命周期：校验模式、写入 PENDING 记录、等待样本、运行 {@link AgentLoop}、处理异常并落库。
 *
 * <p>调用方：实验室的 OpsService、EvalRunner，以及真实服务的 LiveDesk、LiveQuestions、LiveReplay。
 * <ul>
 *   <li>{@code modelWorkers}：模型调用专用的有界线程池（2 个线程、队列长度 2，满时拒绝），避免慢请求占满服务线程。</li>
 *   <li>{@link #recover()}：启动时把上次进程遗留的 PENDING/RUNNING 调查标记为中断。</li>
 *   <li>{@link #prepare}：校验模式并写入 PENDING 记录。</li>
 *   <li>{@link #executeLogged}：等待取证条件就绪（实验室需至少 6 个样本），再运行 AgentLoop。</li>
 *   <li>{@link #answer}：回答对一次已完成调查的追问，不改变原来的记录。</li>
 *   <li>{@link #rehearse}：用录制的数据运行一次调查，不留档。</li>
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
  private final RunMetrics metrics;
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
    RunMetrics metrics,
    ObjectMapper json
  ) {
    this.settings = settings;
    this.baseline = baseline;
    this.live = live;
    this.executor = executor;
    this.store = store;
    this.lab = lab;
    this.metrics = metrics;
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
    requireMode(mode);
    var run = pending(runId, window, mode, question);
    InvestigationContext.save(store, run, settings, sourceRunId, promptVersion, prompt);
    store.save("run", run.id(), run);
    return run;
  }

  /** 模式有效，并且选择模型时已经配置。 */
  public void requireMode(String mode) {
    if (!Set.of("BASELINE", "MODEL").contains(mode)) throw new IllegalArgumentException("未知诊断模式");
    if (mode.equals("MODEL") && !settings.liveAvailable()) throw new IllegalStateException(
      "请配置 AGENT_API_KEY 后重启，再选择模型 Agent"
    );
  }

  private static Investigation pending(String id, String target, String mode, String question) {
    return new Investigation(id, target, Instant.now(), mode, question, "PENDING", List.of(), List.of(), null, null, 0, 0, 0);
  }

  public Investigation execute(Investigation run) {
    return execute(run, run.mode().equals("MODEL") ? live : baseline);
  }

  public Investigation executeFreshBaseline(Investigation run) {
    return execute(run, baseline, null, new LabScope(lab, executor, run.windowId(), run.createdAt()));
  }

  public Investigation execute(Investigation run, ModelGateway gateway) {
    return execute(run, gateway, null, new LabScope(lab, executor, run.windowId(), null));
  }

  /** BASELINE 模式使用调用方提供的规则；MODEL 模式使用真实模型，模型没有给出结论时由规则接手。 */
  public Investigation execute(Investigation run, InvestigationScope scope, ModelGateway rules) {
    return run.mode().equals("MODEL") ? execute(run, live, rules, scope) : execute(run, rules, null, scope);
  }

  /** 只运行、不留档，用于回放评测。模型没有给出结论就算没有完成，不用规则补上，否则测不出模型的水平。 */
  public Investigation rehearse(String target, String mode, String question, InvestigationScope scope, ModelGateway rules) {
    requireMode(mode);
    var run = pending(UUID.randomUUID().toString(), target, mode, question);
    return execute(run, mode.equals("MODEL") ? live : rules, null, scope, state -> {});
  }

  Investigation execute(Investigation run, ModelGateway gateway, ModelGateway fallback, InvestigationScope scope) {
    var result = execute(run, gateway, fallback, scope, state -> store.save("run", state.id(), state));
    metrics.record(result);
    return result;
  }

  private Investigation execute(
    Investigation run,
    ModelGateway gateway,
    ModelGateway fallback,
    InvestigationScope scope,
    Consumer<Investigation> recorder
  ) {
    MDC.put("runId", shortId(run.id()));
    try {
      return executeLogged(run, gateway, fallback, scope, recorder);
    } finally {
      MDC.remove("runId");
    }
  }

  private Investigation executeLogged(
    Investigation run,
    ModelGateway gateway,
    ModelGateway fallback,
    InvestigationScope scope,
    Consumer<Investigation> recorder
  ) {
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
      recorder.accept(snapshot(run, loop, "RUNNING", null, start));
      scope.awaitReady();
      loop.run(gateway, state -> recorder.accept(snapshot(run, state, "RUNNING", null, start)));
    } catch (Exception e) {
      error = failure(e);
    }
    if (error != null) {
      loop.diagnosis = null;
      loop.add("ERROR", "调查已停止", "", 0, "", error, null);
    }
    // 没有证据说明数据源不可用，换成规则也给不出结论。
    if (error != null && fallback != null && !loop.evidence.isEmpty() && !Thread.currentThread().isInterrupted()) {
      var rules = loop.restart(System.nanoTime());
      try {
        rules.run(fallback, state -> recorder.accept(snapshot(run, state, "RUNNING", null, start)));
        loop = rules;
        error = "模型没有完成诊断：" + error + "。以下结论由规则给出。";
      } catch (Exception e) {
        log.warn("Rules could not finish the investigation either: {}", e.getMessage());
      }
    }
    var result = snapshot(run, loop, loop.diagnosis != null ? "COMPLETED" : "FAILED", error, start);
    recorder.accept(result);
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

  /** 把异常转换为可以显示给用户的原因，并按性质记录日志。 */
  private String failure(Exception e) {
    switch (e) {
      case TimeoutException timeout -> {
        log.warn("Time budget of {}s exceeded", settings.timeoutSeconds());
        return "超过时间预算，已停止等待模型";
      }
      case InterruptedException interrupted -> {
        Thread.currentThread().interrupt();
        log.warn("Interrupted while waiting for the model or samples");
        return "执行已被中断";
      }
      case ExecutionException failed -> {
        log.error("Model call failed", e.getCause() == null ? e : e.getCause());
        return "模型调用失败，请检查模型服务、工具调用兼容性和配置后重试";
      }
      case IllegalStateException expected -> {
        // Budget exhaustion and protocol violations are expected outcomes; keep the stack at DEBUG.
        log.warn("Stopped: {}", e.getMessage());
        log.debug("Stop detail", e);
        return ToolOutput.shorten(e.getMessage(), 400);
      }
      default -> {
        log.error("Failed unexpectedly", e);
        return "执行失败，请重试并查看服务日志";
      }
    }
  }

  /** 一次追问的答复。text 为 null 时 error 说明原因；evidence 只含这次新读取的数据。 */
  public record Reply(String text, String error, List<Investigation.Evidence> evidence, Integer tokens, long durationMs) {}

  /** 一次问答；evidence 是回答时读取的数据，answer 为 null 表示正在回答的这一次。 */
  public record Exchange(String question, List<Investigation.Evidence> evidence, String answer) {}

  /**
   * 就一次已经完成的调查回答追问，占用调用线程直到得到答复或超时。
   *
   * @param known 诊断和历次追问读取过的全部证据，新证据的编号接着往下排
   * @param background 诊断的结论等背景，后面会附上诊断时的证据
   * @param conversation 之前的问答，最后一条是本次的问题
   */
  public Reply answer(
    Investigation run,
    List<Investigation.Evidence> known,
    String background,
    List<Exchange> conversation,
    InvestigationScope scope
  ) {
    MDC.put("runId", shortId(run.id()));
    long start = System.nanoTime();
    var loop = new AgentLoop(run, settings, scope, json, modelWorkers, start);
    loop.evidence.addAll(known);
    String text = null;
    String error = null;
    try {
      text = loop.answer(live, background, conversation);
    } catch (Exception e) {
      error = failure(e);
    } finally {
      MDC.remove("runId");
    }
    return new Reply(
      text,
      error,
      List.copyOf(loop.evidence.subList(known.size(), loop.evidence.size())),
      loop.inputTokens == null || loop.outputTokens == null ? null : loop.inputTokens + loop.outputTokens,
      AgentLoop.elapsed(start)
    );
  }

  static String shortId(String id) {
    return id == null || id.length() <= 8 ? String.valueOf(id) : id.substring(0, 8);
  }

  private static Investigation snapshot(Investigation run, AgentLoop loop, String status, String error, long start) {
    return new Investigation(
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
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(modelWorkers);
  }
}
