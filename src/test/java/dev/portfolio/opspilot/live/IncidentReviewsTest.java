package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.live.IncidentReviews.Verdict;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class IncidentReviewsTest {

  private final IncidentReviews reviews = new IncidentReviews(
    new DocumentStore(
      new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:reviews_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "")),
      new ObjectMapper().findAndRegisterModules()
    )
  );

  private static Investigation run(String target, String mode, String cause, String summary, String error) {
    var diagnosis = cause == null ? null : new Investigation.Diagnosis(cause, summary, 0.8, List.of("EV-001"), "NONE", "NONE");
    return new Investigation(
      UUID.randomUUID().toString(), target, Instant.now(), mode, "告警", cause == null ? "FAILED" : "COMPLETED",
      List.of(), List.of(), diagnosis, error, 1000, 200, 3000
    );
  }

  private static Investigation run(String mode, String cause) {
    return run("live:shop", mode, cause, "响应变慢", null);
  }

  @Test
  void accuracyIgnoresHandoffsAndCreditsRulesForFallbacks() {
    assertThat(reviews.save(run("BASELINE", "SLOW_DATABASE"), "SLOW_DATABASE", "加索引").verdict()).isEqualTo(Verdict.CORRECT);
    assertThat(reviews.save(run("BASELINE", "DOWNSTREAM_FAILURE"), "OTHER", "代码缺陷").verdict()).isEqualTo(Verdict.WRONG);
    assertThat(reviews.save(run("BASELINE", "UNKNOWN"), "SLOW_DATABASE", "锁等待").verdict()).isEqualTo(Verdict.HANDED_OFF);
    reviews.save(run("MODEL", "HEALTHY"), "HEALTHY", "误报");
    // 模型没有完成、由规则接手的调查，判断算规则的。
    reviews.save(run("live:shop", "MODEL", "SLOW_DATABASE", "响应变慢", "模型没有完成诊断：超时"), "SLOW_DATABASE", "加索引");
    var quality = new HashMap<String, IncidentReviews.Quality>();
    reviews.quality().forEach(q -> quality.put(q.mode(), q));
    assertThat(quality.get("BASELINE")).extracting("reviewed", "correct", "wrong", "handedOff", "accuracy").containsExactly(4, 2, 1, 1, 2 / 3.0);
    assertThat(quality.get("MODEL")).extracting("reviewed", "accuracy", "meanTokens").containsExactly(1, 1.0, 1200L);
  }

  @Test
  void onlyConfirmedIncidentsOfTheSameServiceAreFound() {
    reviews.save(run("live:other", "BASELINE", "SLOW_DATABASE", "慢查询", null), "SLOW_DATABASE", "另一个服务");
    assertThat(reviews.search("shop", "慢查询")).isEmpty();
    var saved = run("live:shop", "BASELINE", "SLOW_DATABASE", "单次占用连接时间过长", null);
    reviews.save(saved, "SLOW_DATABASE", "orders 表缺少索引，password=hunter2");
    var hit = reviews.search("shop", "数据库慢").getFirst();
    assertThat(hit.runId()).isEqualTo(saved.id());
    assertThat(hit.resolution()).contains("缺少索引").doesNotContain("hunter2");
    // 重复确认以最后一次为准。
    reviews.save(saved, "OTHER", "其实是锁等待");
    assertThat(reviews.all()).hasSize(2);
    assertThat(reviews.find(saved.id()).orElseThrow().verdict()).isEqualTo(Verdict.WRONG);
  }

  @Test
  void rejectsLabRunsUnfinishedRunsAndUnknownCauses() {
    assertThatThrownBy(() -> reviews.save(run("window-1", "BASELINE", "SLOW_SQL", "实验室", null), "OTHER", "x")).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> reviews.save(run("BASELINE", null), "OTHER", "x")).isInstanceOf(IllegalStateException.class);
    for (String cause : List.of("UNKNOWN", "SLOW_SQL")) {
      assertThatThrownBy(() -> reviews.save(run("BASELINE", "HEALTHY"), cause, "x")).isInstanceOf(IllegalArgumentException.class);
    }
  }
}
