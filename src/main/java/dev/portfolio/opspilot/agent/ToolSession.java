package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;

/**
 * 单次调查内的工具调用层，位于 {@link AgentLoop} 与 {@link InvestigationScope} 之间；每次调查一个实例，不跨调查共享。
 *
 * <ul>
 *   <li>缓存：同一工具、相同参数的重复调用直接返回首次结果（CACHE_HIT），不重新执行。</li>
 *   <li>裁剪：完整结果存入 {@code evidence}，返回给模型的文本经 {@code ToolOutput} 截断。</li>
 *   <li>错误回传：参数错误或诊断校验失败时，把原因以 JSON 返回给模型；{@code finish_diagnosis} 第 2 次校验失败时终止调查。</li>
 * </ul>
 *
 * <p>Per-investigation tool cache and recovery state; never shared between windows or runs.
 */
final class ToolSession {

  private static final Logger log = LoggerFactory.getLogger(ToolSession.class);

  record Key(String tool, JsonNode args) {}

  record Result(
    String response,
    String kind,
    String evidenceId,
    String detail,
    Investigation.Audit audit,
    Investigation.Diagnosis diagnosis,
    boolean terminal
  ) {}

  private final InvestigationScope scope;
  private final ObjectMapper json;
  private final ToolOutput output;
  private final Map<Key, Investigation.Evidence> cache = new HashMap<>();
  private int errors;
  private int invalidDiagnoses;

  ToolSession(InvestigationScope scope, ObjectMapper json) {
    this.scope = scope;
    this.json = json;
    this.output = new ToolOutput(json, scope.outputLimit());
  }

  Result invoke(
    ToolCall call,
    List<Investigation.Evidence> evidence,
    int round,
    String intent
  ) {
    try {
      if (call.arguments() == null || call.arguments().length() > 8000) {
        throw new IllegalArgumentException("工具参数过长或缺失");
      }
      JsonNode args = json.readTree(call.arguments());
      if (args == null || !args.isObject()) throw new IllegalArgumentException("工具参数必须是 JSON 对象");
      if ("finish_diagnosis".equals(call.name())) {
        var diagnosis = scope.validateDiagnosis(args, evidence);
        String response = "{\"accepted\":true,\"requiresHumanApproval\":true}";
        return new Result(
          response,
          "DIAGNOSIS",
          "",
          diagnosis.summary(),
          audit(call, round, intent, null, "", false),
          diagnosis,
          false
        );
      }
      Key key = new Key(call.name(), args.deepCopy());
      var item = cache.get(key);
      boolean hit = item != null;
      if (!hit) {
        var data = scope.execute(call.name(), args, evidence);
        item = new Investigation.Evidence(
          "EV-" + String.format("%03d", evidence.size() + 1),
          call.name(),
          Instant.now(),
          data
        );
      }
      var view = hit ? cached(item) : output.render(item.id(), item.data());
      if (!hit) {
        evidence.add(item);
        cache.put(key, item);
      }
      String detail = hit ? "结果未变化：复用本次调查首次观测，未重新执行工具" : "证据已采集并绑定本次诊断";
      return new Result(
        view.text(),
        hit ? "CACHE_HIT" : "TOOL",
        item.id(),
        detail,
        audit(call, round, intent, view, "", hit),
        null,
        false
      );
    } catch (Exception e) {
      errors++;
      boolean invalid =
        "finish_diagnosis".equals(call.name()) &&
        (e instanceof IllegalArgumentException || e instanceof JsonProcessingException);
      if (invalid) invalidDiagnoses++;
      boolean terminal = invalidDiagnoses >= 2;
      String code = invalid
        ? "INVALID_DIAGNOSIS"
        : e instanceof IllegalArgumentException || e instanceof JsonProcessingException
          ? "INVALID_ARGUMENTS"
          : "TOOL_ERROR";
      String detail =
        e instanceof IllegalArgumentException
          ? ToolOutput.shorten(e.getMessage(), 400)
          : e instanceof JsonProcessingException
            ? "参数不是合法 JSON，请使用工具 schema 指定的字段"
            : "工具执行失败（" + e.getClass().getSimpleName() + "），可改用其他证据或重试";
      if (code.equals("TOOL_ERROR")) log.error("Tool {} failed unexpectedly (errors={})", call.name(), errors, e);
      else log.warn(
        "Tool {} rejected: code={} terminal={} errors={} reason={}",
        call.name(),
        code,
        terminal,
        errors,
        detail
      );
      var error = json
        .createObjectNode()
        .put("code", code)
        .put("message", detail)
        .put("retryAllowed", !terminal)
        .put("toolErrorCount", errors);
      String response = json.createObjectNode().set("error", error).toString();
      return new Result(
        response,
        "REJECTED",
        "",
        detail,
        audit(call, round, intent, null, code, false),
        null,
        terminal
      );
    }
  }

  private ToolOutput.View cached(Investigation.Evidence item) {
    String text = json
      .createObjectNode()
      .put("evidenceId", item.id())
      .put("cacheHit", true)
      .put("message", "结果未变化：复用已返回的证据快照，本次未重新采样；需要新观测请发起新调查")
      .toString();
    return new ToolOutput.View(text, text.length(), text.length(), false);
  }

  private Investigation.Audit audit(
    ToolCall call,
    int round,
    String intent,
    ToolOutput.View view,
    String errorCode,
    boolean hit
  ) {
    return new Investigation.Audit(
      round,
      intent,
      ToolOutput.shorten(call.arguments(), 8000),
      null,
      null,
      view != null && view.truncated(),
      view == null ? null : view.originalChars(),
      view == null ? null : view.returnedChars(),
      errorCode,
      errors,
      hit
    );
  }

  int errorCount() {
    return errors;
  }
}
