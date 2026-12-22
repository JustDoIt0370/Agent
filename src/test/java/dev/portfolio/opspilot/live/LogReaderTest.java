package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogReaderTest {

  private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

  @TempDir
  Path dir;

  private LogReader.Result read(String text, String keyword) throws Exception {
    var file = Files.writeString(dir.resolve("app.log"), text);
    return new LogReader().search(LiveFixture.service(file.toString()), keyword, 5, NOW);
  }

  @Test
  void groupsSameErrorAndDropsOldLines() throws Exception {
    var result = read(
      """
      2026-12-22T08:00:00.000Z ERROR 9 --- [shop] [exec-1] shop.Api : 很早的错误
      2026-12-22T09:58:00.000Z ERROR 9 --- [shop] [exec-1] shop.Api : order 1001 failed
      java.net.SocketTimeoutException: timeout
      	at shop.Api.call(Api.java:10)
      2026-12-22T17:59:00.000+08:00 ERROR 9 --- [shop] [exec-22] shop.Api : order 1002 failed
      java.net.SocketTimeoutException: timeout
      2026-12-22T09:59:30.000Z  INFO 9 --- [shop] [exec-1] shop.Api : ok
      """,
      ""
    );
    assertThat(result.timeFiltered()).isTrue();
    assertThat(result.levels()).isEqualTo(Map.of("ERROR", 2, "INFO", 1));
    assertThat(result.topErrors()).hasSize(1);
    assertThat(result.topErrors().getFirst().count()).isEqualTo(2);
    assertThat(result.topErrors().getFirst().message()).startsWith("shop.Api: order 1001").contains("SocketTimeoutException");
    assertThat(result.toString()).doesNotContain("Api.java:10", "很早的错误");
  }

  @Test
  void redactsSecretsBeforeReturning() throws Exception {
    var result = read(
      "2026-12-22T09:59:00Z ERROR login password=hunter2 token: abc.def phone 13812345678 mail a.b@example.com " +
      "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9 id 110101199003077758 {\"apiKey\":\"k-123456\"}\n",
      ""
    );
    assertThat(result.toString()).doesNotContain(
      "hunter2", "abc.def", "13812345678", "a.b@example.com", "eyJhbGci", "110101199003077758", "k-123456"
    );
    assertThat(result.toString()).contains("[手机号]", "[证件号]", "[邮箱]");
  }

  @Test
  void reportsUnusableLogsInsteadOfFailing() throws Exception {
    var none = new LogReader().search(LiveFixture.service(""), "", 5, NOW);
    assertThat(none.configured()).isFalse();
    var missing = new LogReader().search(LiveFixture.service(dir.resolve("no.log").toString()), "", 5, NOW);
    assertThat(missing.note()).contains("无法读取").doesNotContain("no.log");
    assertThat(read("plain line\n", "").timeFiltered()).isFalse();
  }

  @Test
  void readsOnlyTheTailAndTreatsKeywordAsText() throws Exception {
    String line = "2026-12-22T09:59:00Z ERROR a.c failed\n";
    var result = read("2026-12-22T09:59:00Z ERROR FIRST\n" + line.repeat(LogReader.TAIL_BYTES / line.length() + 10), "a.c");
    assertThat(result.scannedLines()).isPositive().isLessThanOrEqualTo(LogReader.TAIL_BYTES / line.length());
    assertThat(read("2026-12-22T09:59:00Z ERROR abc\n", "a.c").scannedLines()).isZero();
  }
}
