package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import dev.portfolio.opspilot.workflow.DocumentStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 回放评测：把录制的故障重新诊断一遍，与正确原因对照。换模型、改规则或改手册之后重跑，就能看出变好还是变差。
 *
 * <p>与真实诊断使用同一套工具、提示词和一致性检查，只是数据来自录制。在单独的线程执行，不影响告警；不写入调查历史。
 */
@Service
public class LiveReplay {

  private static final Logger log = LoggerFactory.getLogger(LiveReplay.class);
  private static final int KEPT = 10;

  public enum Verdict {
    CORRECT,
    WRONG,
    /** 能判断的故障却转给了人工。 */
    HANDED_OFF,
    /** 模型超时、报错或始终没有提交结论。 */
    FAILED,
  }

  /** missing 是结论里没有提到、但应该提到的内容。 */
  public record Result(
    String caseId,
    String title,
    boolean builtin,
    String expected,
    String predicted,
    Verdict verdict,
    List<String> missing,
    String summary,
    long durationMs,
    Integer tokens
  ) {
    Result brief() {
      return new Result(caseId, title, builtin, expected, predicted, verdict, missing, "", durationMs, tokens);
    }
  }

  /** finishedAt 为 null 表示正在进行；结束后 results 仍少于 total，说明中途停止了。 */
  public record Report(
    String id,
    Instant startedAt,
    Instant finishedAt,
    String mode,
    String model,
    String promptVersion,
    int total,
    List<Result> results
  ) {
    /** 不带结论原文，供页面定时读取。 */
    Report brief() {
      return with(results.stream().map(Result::brief).toList(), finishedAt);
    }

    Report with(List<Result> results, Instant finishedAt) {
      return new Report(id, startedAt, finishedAt, mode, model, promptVersion, total, List.copyOf(results));
    }
  }

  private final LiveCases cases;
  private final LiveScopes scopes;
  private final AgentEngine engine;
  private final AgentSettings agent;
  private final LiveRules rules;
  private final DocumentStore store;
  private final ObjectMapper json;
  /** 测试要先占住它，所以不是 private。 */
  final ExecutorService jobs = Executors.newSingleThreadExecutor(ResourceShutdown.threads("replay"));
  private volatile Report current;
  /** 最近几次评测，新的在前。 */
  private volatile List<Report> finished = List.of();
  private Future<?> running;

  public LiveReplay(
    LiveCases cases,
    LiveScopes scopes,
    AgentEngine engine,
    AgentSettings agent,
    LiveRules rules,
    DocumentStore store,
    ObjectMapper json
  ) {
    this.cases = cases;
    this.scopes = scopes;
    this.engine = engine;
    this.agent = agent;
    this.rules = rules;
    this.store = store;
    this.json = json;
  }

  @PostConstruct
  void load() {
    finished = store.list("replay", Report.class).stream().limit(KEPT).toList();
  }

  /** 正在进行的评测；没有时为空。 */
  public Optional<Report> current() {
    return Optional.ofNullable(current);
  }

  public List<Report> finished() {
    return finished;
  }

  public Report find(String id) {
    return store.get("replay", id, Report.class);
  }

  public synchronized Report start(String mode) {
    engine.requireMode(mode);
    if (current != null) throw new IllegalStateException("评测正在进行，请等待完成或先停止");
    var items = new LinkedHashMap<LiveCase, Boolean>();
    cases.builtin().forEach(c -> items.put(c, true));
    cases.confirmed().forEach(c -> items.put(c, false));
    current = new Report(
      UUID.randomUUID().toString(),
      Instant.now(),
      null,
      mode,
      mode.equals("MODEL") ? agent.model() : "",
      LiveScope.VERSION,
      items.size(),
      List.of()
    );
    running = jobs.submit(() -> run(items));
    return current;
  }

  /** 停止后保留已经完成的部分。 */
  public synchronized void stop() {
    if (current == null) return;
    String id = current.id();
    running.cancel(true);
    // 还没有轮到执行就取消的评测不会运行，也就不会自己收尾；排在它后面再检查一次。
    jobs.execute(() -> release(id));
  }

  private synchronized void release(String id) {
    if (current != null && current.id().equals(id)) current = null;
  }

  private void run(Map<LiveCase, Boolean> items) {
    var results = new ArrayList<Result>();
    try {
      for (var entry : items.entrySet()) {
        var result = run(entry.getKey(), entry.getValue());
        if (Thread.currentThread().isInterrupted()) break;
        results.add(result);
        current = current.with(results, null);
      }
    } catch (RuntimeException e) {
      log.error("Replay failed", e);
    } finally {
      finish(results);
    }
  }

  /** 与 stop 互斥，保存到一半时不会被打断；保存失败也要清空 current，否则再也不能开始下一次。 */
  private synchronized void finish(List<Result> results) {
    // 停止时线程带着中断标记，不清除的话数据库写入会失败。
    Thread.interrupted();
    try {
      if (results.isEmpty()) return;
      var report = current.with(results, Instant.now());
      store.save("replay", report.id(), report);
      finished = Stream.concat(Stream.of(report), finished.stream()).limit(KEPT).toList();
    } catch (RuntimeException e) {
      log.error("Replay report could not be saved", e);
    } finally {
      current = null;
    }
  }

  private Result run(LiveCase item, boolean builtin) {
    var scope = scopes.open(item.service(), new RecordedData(item, json));
    var run = engine.rehearse(LiveDesk.TARGET + item.service(), current.mode(), "检查该服务当前是否异常，并给出排查方向。", scope, rules);
    String predicted = run.diagnosis() == null ? "" : run.diagnosis().causeCode();
    String summary = run.diagnosis() == null ? run.error() : run.diagnosis().summary();
    return new Result(
      item.id(),
      item.title(),
      builtin,
      item.expected(),
      predicted,
      verdict(item.expected(), predicted),
      predicted.isEmpty() ? List.of() : item.missing(summary),
      summary,
      run.durationMs(),
      run.inputTokens() == null || run.outputTokens() == null ? null : run.inputTokens() + run.outputTokens()
    );
  }

  static Verdict verdict(String expected, String predicted) {
    if (predicted.isEmpty()) return Verdict.FAILED;
    if (predicted.equals(expected)) return Verdict.CORRECT;
    return predicted.equals(LiveCause.UNKNOWN.name()) ? Verdict.HANDED_OFF : Verdict.WRONG;
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(jobs);
  }
}
