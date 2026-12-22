package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.*;

/**
 * 有界的模型-工具循环：每轮请求模型、执行它返回的工具调用、把结果追加回对话，直到得到通过校验的诊断或预算用尽。
 *
 * <p>{@link AgentEngine} 为每次调查创建一个实例并调用 {@link #run}。主要状态：
 * <ul>
 *   <li>{@code messages}：发给模型的完整对话（系统提示、用户问题、模型回复、工具结果）。</li>
 *   <li>{@code evidence}：本次调查采集的证据，按 EV-001、EV-002 编号。</li>
 *   <li>{@code diagnosis}：通过校验的诊断；不为 null 时循环结束。</li>
 * </ul>
 * <p>预算：轮次、工具调用次数和总耗时来自 {@code agent.*} 配置；单轮模型等待 22 秒和上下文 60000 字符是代码常量。
 *
 * <p>Bounded protocol loop. Recovery consumes the same round, tool, time and context budgets.
 */
final class AgentLoop {

  private static final Logger log = LoggerFactory.getLogger(AgentLoop.class);

  final List<Investigation.Step> steps = new ArrayList<>();
  final List<Investigation.Evidence> evidence = new ArrayList<>();
  final List<Message> messages = new ArrayList<>();
  Investigation.Diagnosis diagnosis;
  Integer inputTokens = 0;
  Integer outputTokens = 0;
  private final AgentSettings settings;
  private final InvestigationScope scope;
  private final ToolSession tools;
  private final ExecutorService workers;
  private final long deadline;
  private int calls;
  private int missingCalls;

  AgentLoop(
    Investigation run,
    AgentSettings settings,
    InvestigationScope scope,
    ObjectMapper json,
    ExecutorService workers,
    long start
  ) {
    this.settings = settings;
    this.scope = scope;
    this.tools = new ToolSession(scope, json);
    this.workers = workers;
    this.deadline = start + Duration.ofSeconds(settings.timeoutSeconds()).toNanos();
    messages.add(new SystemMessage(scope.systemPrompt()));
    messages.add(new UserMessage(scope.userMessage(run.question())));
  }

  /**
   * 每轮依次：检查超时与调查对象；剩余 2 轮时追加收敛提醒；检查上下文长度；请求模型。
   * 模型没有调用工具时，允许提醒后重试 1 次；否则逐个执行工具调用，把结果合并成一条 ToolResponseMessage 追加到对话。
   */
  void run(ModelGateway gateway, Consumer<AgentLoop> checkpoint) throws Exception {
    for (int round = 1; round <= settings.maxRounds() && diagnosis == null; round++) {
      checkBudget();
      if (settings.maxRounds() - round + 1 == 2) {
        String reminder = "必须在剩余轮次内基于已有证据提交 finish_diagnosis；当前剩余 2 轮。";
        messages.add(new UserMessage(reminder));
        add("REMINDER", "即将达到轮次上限", "", 0, "", reminder, null);
        log.info("Round {}: injected convergence reminder (2 rounds left)", round);
      }
      int chars = contextChars();
      if (chars > 60000) {
        log.warn("Round {}: context budget exhausted ({} chars)", round, chars);
        throw new IllegalStateException("上下文预算已用尽");
      }
      var turn = next(gateway, round);
      var message = turn.message();
      messages.add(message);
      if (!message.hasToolCalls()) {
        checkpoint.accept(this);
        if (++missingCalls > 1) throw new IllegalStateException(
          "NO_TOOL_CALLS：模型重试后仍未调用工具或提交结构化诊断"
        );
        String reminder =
          "上轮没有工具调用或 finish_diagnosis。请调用只读工具补充证据，或提交 finish_diagnosis；允许重试 1 次。";
        messages.add(new UserMessage(reminder));
        add("REMINDER", "提醒模型使用工具协议", "", 0, "", reminder, null);
        log.warn("Round {}: model returned no tool call, reminder sent (retry {}/1)", round, missingCalls);
        continue;
      }
      var responses = new ArrayList<ToolResponseMessage.ToolResponse>();
      for (var call : message.getToolCalls()) {
        checkBudget();
        if (++calls > settings.maxToolCalls()) {
          log.warn("Round {}: tool call budget exhausted (max {})", round, settings.maxToolCalls());
          throw new IllegalStateException("工具调用预算已用尽");
        }
        long start = System.nanoTime();
        String intent = ToolOutput.shorten(message.getText(), 1000);
        log.debug("Round {}: tool={} args={}", round, call.name(), ToolOutput.shorten(call.arguments(), 500));
        var result = tools.invoke(call, evidence, round, intent);
        // A stale window or interruption is fatal, not a recoverable tool exception.
        checkBudget();
        diagnosis = result.diagnosis();
        log.info(
          "Round {}: tool={} result={} evidence={} durationMs={}",
          round,
          call.name(),
          result.kind(),
          result.evidenceId().isEmpty() ? "-" : result.evidenceId(),
          elapsed(start)
        );
        add(
          result.kind(),
          result.kind().equals("DIAGNOSIS") ? "诊断已完成，修复尚未执行" : call.name(),
          call.name(),
          elapsed(start),
          result.evidenceId(),
          result.detail(),
          result.audit()
        );
        responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), result.response()));
        checkpoint.accept(this);
        if (result.terminal()) throw new IllegalStateException("INVALID_DIAGNOSIS：" + result.detail());
        if (diagnosis != null) break;
      }
      messages.add(ToolResponseMessage.builder().responses(responses).build());
    }
    if (diagnosis == null) throw new IllegalStateException("达到轮次上限，尚无通过校验的诊断");
    checkBudget();
  }

  /** 在 modelWorkers 上执行一次模型请求，等待时间取 22 秒与剩余总时间中的较小值；超时或失败时取消请求。 */
  private ModelGateway.Turn next(ModelGateway gateway, int round) throws Exception {
    long start = System.nanoTime();
    var requestMessages = List.copyOf(messages);
    var requestEvidence = List.copyOf(evidence);
    Future<ModelGateway.Turn> pending = workers.submit(() -> gateway.next(requestMessages, requestEvidence, scope.tools()));
    try {
      var turn = pending.get(Math.min(deadline - start, Duration.ofSeconds(22).toNanos()), TimeUnit.NANOSECONDS);
      Integer input = turn.usageKnown() ? turn.inputTokens() : null;
      Integer output = turn.usageKnown() ? turn.outputTokens() : null;
      inputTokens = inputTokens == null || input == null ? null : inputTokens + input;
      outputTokens = outputTokens == null || output == null ? null : outputTokens + output;
      String intent = ToolOutput.shorten(turn.message().getText(), 1000);
      String code = turn.message().hasToolCalls() ? "" : "NO_TOOL_CALLS";
      log.info(
        "Round {}: model responded toolCalls={} tokens(in/out)={}/{} durationMs={}",
        round,
        turn.message().hasToolCalls() ? turn.message().getToolCalls().size() : 0,
        input,
        output,
        elapsed(start)
      );
      add(
        "MODEL",
        "第 " + round + " 轮模型响应",
        "",
        elapsed(start),
        "",
        intent,
        new Investigation.Audit(round, intent, null, input, output, false, null, null, code, tools.errorCount(), false)
      );
      return turn;
    } catch (Exception e) {
      pending.cancel(true);
      log.warn("Round {}: model call failed after {}ms: {}", round, elapsed(start), e.getClass().getSimpleName());
      inputTokens = null;
      outputTokens = null;
      add(
        "MODEL",
        "第 " + round + " 轮模型调用失败",
        "",
        elapsed(start),
        "",
        "未取得模型响应与用量",
        new Investigation.Audit(
          round,
          "",
          null,
          null,
          null,
          false,
          null,
          null,
          "MODEL_ERROR",
          tools.errorCount(),
          false
        )
      );
      throw e;
    }
  }

  private int contextChars() {
    int size = 0;
    for (var message : messages) {
      if (!(message instanceof ToolResponseMessage) && message.getText() != null) size += message.getText().length();
      if (message instanceof AssistantMessage assistant) {
        for (var call : assistant.getToolCalls()) size += call.arguments() == null ? 0 : call.arguments().length();
      }
      if (message instanceof ToolResponseMessage tool) {
        for (var response : tool.getResponses()) size += response.responseData().length();
      }
    }
    return size;
  }

  private void checkBudget() throws InterruptedException, TimeoutException {
    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    scope.requireActive();
    if (System.nanoTime() >= deadline) throw new TimeoutException();
  }

  void add(
    String kind,
    String title,
    String tool,
    long duration,
    String evidenceId,
    String detail,
    Investigation.Audit audit
  ) {
    steps.add(
      new Investigation.Step(steps.size() + 1, kind, title, tool, Instant.now(), duration, evidenceId, detail, audit)
    );
  }

  static long elapsed(long start) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
  }
}
