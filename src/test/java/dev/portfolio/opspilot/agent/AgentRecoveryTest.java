package dev.portfolio.opspilot.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.portfolio.opspilot.eval.MockGateway;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;

class AgentRecoveryTest {

  @Test
  void plainTextReceivesOneReminderThenCanRecover() {
    try (var f = new LoopFixture()) {
      var script = new ArrayList<MockGateway.Step>();
      script.add((m, e) -> new ModelGateway.Turn(new AssistantMessage("准备调查"), 1, 2));
      script.add((m, e) -> {
        assertThat(m.getLast().getText()).contains("没有工具调用", "重试 1 次");
        return LoopFixture.call("get_metrics", "{}");
      });
      script.addAll(f.observations().subList(1, 3));
      script.add((m, e) -> f.finish(e));
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      assertThat(result.steps())
        .filteredOn(s -> s.kind().equals("MODEL"))
        .hasSize(5);
    }
  }

  @Test
  void secondPlainReplyStopsWithoutFurtherModelCalls() {
    try (var f = new LoopFixture()) {
      MockGateway.Step plain = (m, e) -> new ModelGateway.Turn(new AssistantMessage("纯文字"), 1, 2);
      var result = f.run(
        List.of(plain, plain, (m, e) -> {
          throw new AssertionError("第三轮不应执行");
        })
      );
      assertThat(result.status()).isEqualTo("FAILED");
      assertThat(result.error()).startsWith("NO_TOOL_CALLS");
    }
  }

  @Test
  void invalidDiagnosisReturnsSpecificErrorAndAllowsOneRepair() {
    try (var f = new LoopFixture()) {
      var script = f.observations();
      script.add((m, e) -> LoopFixture.call("finish_diagnosis", "{}"));
      script.add((m, e) -> {
        assertThat(m.getLast().toString()).contains("INVALID_DIAGNOSIS", "工具参数字段不匹配", "retryAllowed");
        return f.finish(e);
      });
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      assertThat(result.steps())
        .filteredOn(s -> s.kind().equals("REJECTED"))
        .hasSize(1);
      assertThat(result.steps().getLast().audit().toolErrorCount()).isEqualTo(1);
    }
  }

  @Test
  void secondInvalidDiagnosisTerminatesEvenWithinSameToolBatch() {
    try (var f = new LoopFixture()) {
      var result = f.run(
        List.of((m, e) ->
          new ModelGateway.Turn(
            AssistantMessage.builder()
              .content("提交")
              .toolCalls(
                List.of(
                  new AssistantMessage.ToolCall("1", "function", "finish_diagnosis", "{}"),
                  new AssistantMessage.ToolCall("2", "function", "finish_diagnosis", "bad json"),
                  new AssistantMessage.ToolCall("3", "function", "get_metrics", "{}")
                )
              )
              .build(),
            10,
            5
          )
        )
      );
      assertThat(result.status()).isEqualTo("FAILED");
      assertThat(result.error()).startsWith("INVALID_DIAGNOSIS");
      assertThat(result.evidence()).isEmpty();
      assertThat(result.steps())
        .filteredOn(s -> s.kind().equals("REJECTED"))
        .hasSize(2);
    }
  }

  @Test
  void runtimeFailureAndBadArgumentsReturnStructuredErrorsAndCanRecover() {
    try (var f = new LoopFixture()) {
      doThrow(new IllegalStateException("private upstream detail"))
        .when(f.tools)
        .execute(eq("get_recent_changes"), any(), anyString(), any(), anyList(), anyMap());
      var script = new ArrayList<MockGateway.Step>();
      script.add((m, e) -> LoopFixture.call("get_recent_changes", "{}"));
      script.add((m, e) -> {
        assertThat(m.getLast().toString()).contains("TOOL_ERROR").doesNotContain("private upstream detail");
        return LoopFixture.call("query_logs", "{\"limit\":0}");
      });
      script.add((m, e) -> {
        assertThat(m.getLast().toString()).contains("INVALID_ARGUMENTS", "limit 必须", "toolErrorCount");
        return LoopFixture.call("get_metrics", "{}");
      });
      script.addAll(f.observations().subList(1, 3));
      script.add((m, e) -> f.finish(e));
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      assertThat(result.steps().getLast().audit().toolErrorCount()).isEqualTo(2);
    }
  }

  @Test
  void finalTwoRoundsReminderArrivesBeforeSeventhCallAndBudgetIsNotExtended() {
    try (var f = new LoopFixture()) {
      var script = new ArrayList<MockGateway.Step>();
      for (int i = 1; i <= 8; i++) {
        int round = i;
        script.add((m, e) -> {
          long reminders = m
            .stream()
            .filter(
              x -> x instanceof UserMessage && x.getText().contains("必须在剩余轮次内基于已有证据提交 finish_diagnosis")
            )
            .count();
          assertThat(reminders).isEqualTo(round >= 7 ? 1 : 0);
          return LoopFixture.call("get_metrics", "{}");
        });
      }
      var result = f.run(script);
      assertThat(result.error()).contains("轮次上限");
      assertThat(result.steps())
        .filteredOn(s -> s.kind().equals("MODEL"))
        .hasSize(8);
      verify(f.lab, times(1)).metrics("window", f.since);
    }
  }

  @Test
  void cacheHitsStillConsumeToolBudgetAndDoNotCrossInvestigations() {
    try (var f = new LoopFixture(8, 1)) {
      var result = f.run(
        List.of((m, e) -> LoopFixture.call("get_metrics", "{}"), (m, e) -> LoopFixture.call("get_metrics", "{}"))
      );
      assertThat(result.error()).contains("工具调用预算");
      f.run(List.of((m, e) -> LoopFixture.call("get_metrics", "{}")));
      verify(f.lab, times(2)).metrics("window", f.since);
    }
  }

  @Test
  void aConclusionIsAcceptedAfterTheLastAllowedQuery() {
    // observations() 正好查询 3 次。
    try (var f = new LoopFixture(8, 3)) {
      var script = f.observations();
      script.add((m, e) -> f.finish(e));
      assertThat(f.run(script).status()).isEqualTo("COMPLETED");
    }
  }

  /** 模型超时或不可用时，真实服务的诊断由规则接手，沿用已经采集的证据。 */
  @Test
  void rulesTakeOverWithTheSameEvidenceWhenTheModelFails() {
    try (var f = new LoopFixture()) {
      var model = new MockGateway(
        List.of((m, e) -> LoopFixture.call("get_metrics", "{}"), (m, e) -> {
          throw new IllegalStateException("503 from provider");
        })
      );
      var result = f.engine.execute(f.engine.prepare("window", "BASELINE", "x"), model, new BaselineGateway(f.json), f.scope());
      assertThat(result.status()).isEqualTo("COMPLETED");
      assertThat(result.diagnosis().causeCode()).isEqualTo("HEALTHY");
      assertThat(result.error()).startsWith("模型没有完成诊断").contains("由规则给出").doesNotContain("503");
      assertThat(result.evidence()).extracting(Investigation.Evidence::id).doesNotHaveDuplicates();
      assertThat(result.inputTokens()).isNull();
      verify(f.lab, times(1)).metrics("window", f.since);
    }
  }

  @Test
  void rulesDoNotTakeOverWhenNothingCouldBeRead() {
    try (var f = new LoopFixture()) {
      var model = new MockGateway(List.of((m, e) -> {
        throw new IllegalStateException("down");
      }));
      ModelGateway rules = (m, e) -> {
        throw new AssertionError("没有证据时不应换用规则");
      };
      var result = f.engine.execute(f.engine.prepare("window", "BASELINE", "x"), model, rules, f.scope());
      assertThat(result.status()).isEqualTo("FAILED");
      assertThat(result.error()).startsWith("模型调用失败");
    }
  }

  @Test
  void windowInvalidationIsFatalEvenWhenToolThrows() {
    try (var f = new LoopFixture()) {
      doAnswer(invocation -> {
        doThrow(new IllegalStateException("窗口已改变")).when(f.lab).requireWindow("window");
        throw new IllegalStateException("工具发现窗口变化");
      })
        .when(f.tools)
        .execute(anyString(), any(), anyString(), any(), anyList(), anyMap());
      var result = f.run(List.of((m, e) -> LoopFixture.call("get_metrics", "{}")));
      assertThat(result.error()).isEqualTo("窗口已改变");
    }
  }
}
