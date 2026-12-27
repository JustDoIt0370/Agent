package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.telemetry.LokiClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class LogReaderTest {

  private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

  private final LogReader reader = new LogReader(new ObjectMapper(), new LokiClient(new ObjectMapper(), "", "", ""));

  @TempDir
  Path dir;

  private LogReader.Result read(String text, String keyword) throws Exception {
    var file = Files.writeString(dir.resolve("app.log"), text);
    return reader.search(LiveFixture.service(file.toString()), keyword, 5, NOW);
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
      	at shop.Api.call(Api.java:10)
      2026-12-22T09:59:30.000Z  INFO 9 --- [shop] [exec-1] shop.Api : ok
      """,
      ""
    );
    assertThat(result.timeFiltered()).isTrue();
    assertThat(result.levels()).isEqualTo(Map.of("ERROR", 2, "INFO", 1));
    assertThat(result.topErrors()).hasSize(1);
    assertThat(result.topErrors().getFirst().count()).isEqualTo(2);
    assertThat(result.topErrors().getFirst().message()).startsWith("shop.Api: order 1001").contains("SocketTimeoutException");
    assertThat(result.toString()).doesNotContain("很早的错误");
  }

  /** 框架的帧跳过；异常链只留第一个和根因；根因里没有业务代码时，位置取外层的。 */
  @Test
  void findsBusinessCodeAndRootCauseInTheStack() throws Exception {
    var error = read(
      """
      2026-12-22T09:59:00.000Z ERROR 9 --- [shop] [exec-1] shop.Api : order failed

      org.springframework.jdbc.CannotGetJdbcConnectionException: Failed to obtain JDBC Connection
      	at org.springframework.jdbc.core.JdbcTemplate.execute(JdbcTemplate.java:653) ~[spring-jdbc-6.2.19.jar!/:6.2.19]
      	at com.shop.order.OrderDao.find(OrderDao.java:42) ~[!/:1.0.0]
      	at com.shop.order.OrderApi$$SpringCGLIB$$0.get(<generated>) ~[!/:1.0.0]
      	at java.base/java.lang.Thread.run(Thread.java:1583) ~[na:na]
      Caused by: java.sql.SQLTransientConnectionException: HikariPool-1 - Connection is not available
      	at com.zaxxer.hikari.pool.HikariPool.getConnection(HikariPool.java:163) ~[HikariCP-6.3.3.jar!/:na]
      	... 60 common frames omitted
      Caused by: java.net.ConnectException: Connection refused
      	at java.base/sun.nio.ch.Net.connect0(Native Method) ~[na:na]
      """,
      ""
    ).topErrors().getFirst();
    assertThat(error.location()).isEqualTo("com.shop.order.OrderDao.find(OrderDao.java:42)");
    assertThat(error.message()).isEqualTo(
      "shop.Api: order failed ⏎ org.springframework.jdbc.CannotGetJdbcConnectionException: Failed to obtain JDBC Connection" +
      " ⏎ … ⏎ Caused by: java.net.ConnectException: Connection refused"
    );
  }

  /** Spring 按状态码抛出的是内部类；有的根因不以 Exception 结尾；出错的地方可能在构造方法里。 */
  @Test
  void recognizesNestedExceptionsUnusualRootCausesAndConstructors() throws Exception {
    var error = read(
      """
      2026-12-22T09:59:00.000Z ERROR 9 --- [shop] [exec-1] shop.Api : order failed

      org.springframework.web.client.HttpServerErrorException$ServiceUnavailable: 503 : [no body]
      	at org.springframework.web.client.HttpServerErrorException.create(HttpServerErrorException.java:112) ~[spring-web.jar:6.2.19]
      	at shop.Stock.<init>(Stock.java:21) ~[!/:1.0.0]
      	at shop.Api.order(Api.java:30) ~[!/:1.0.0]
      Caused by: shop.StockClosed: 库存服务维护中
      	... 60 common frames omitted
      """,
      ""
    ).topErrors().getFirst();
    assertThat(error.location()).isEqualTo("shop.Stock.<init>(Stock.java:21)");
    assertThat(error.message()).isEqualTo(
      "shop.Api: order failed ⏎ org.springframework.web.client.HttpServerErrorException$ServiceUnavailable: 503 : [no body]" +
      " ⏎ Caused by: shop.StockClosed: 库存服务维护中"
    );
  }

  /** 同一处代码反复抛空指针时，JVM 会省略堆栈；位置从更早的同类异常取得。 */
  @Test
  void recoversTheLocationWhenTheJvmOmitsRepeatedStacks() throws Exception {
    String bare = "2026-12-22T09:59:%02d.000Z ERROR 9 --- [shop] [exec-1] shop.Api : order failed\n\njava.lang.NullPointerException%s\n";
    var known = read(bare.formatted(1, ": \"price\" is null\n\tat shop.Pay.price(Pay.java:7)") + bare.formatted(2, "").repeat(3), "").topErrors();
    assertThat(known).hasSize(2);
    assertThat(known.getFirst().count()).isEqualTo(3);
    assertThat(known.getFirst().location()).startsWith("shop.Pay.price(Pay.java:7)（JVM 省略");
    assertThat(read(bare.formatted(2, ""), "").topErrors().getFirst().location()).contains("往前翻日志");
    // 其他没有堆栈的错误不加说明。
    assertThat(read("2026-12-22T09:59:00Z ERROR order rejected\n", "").topErrors().getFirst().location()).isNull();
  }

  /** 每次报错都打印完整堆栈时，读到的日志可能不足 15 分钟；不能把读到的第一条当成故障开始的时间。 */
  @Test
  void saysHowFarBackABusyLogWasRead() throws Exception {
    var text = new StringBuilder();
    String stack = "\tat shop.Api.call(Api.java:10)\n".repeat(900);
    for (int second = 1500; second > 0; second--) {
      text.append(NOW.minusSeconds(second)).append(" ERROR 9 --- [shop] [exec-1] shop.Api : order failed\n").append(stack);
    }
    assertThat(text.length()).isGreaterThan(LogReader.TAIL_BYTES + 1024 * 1024);
    var busy = read(text.toString(), "");
    assertThat(busy.note()).contains("日志量较大");
    assertThat(busy.coveredFrom()).isAfter(NOW.minus(LogReader.WINDOW)).isEqualTo(busy.topErrors().getFirst().firstSeen());
    assertThat(busy.topErrors().getFirst().recent()).isEqualTo(120);

    var normal = read(text.substring(text.length() - 1024 * 1024), "");
    assertThat(normal.note()).isEqualTo("最近 15 分钟的日志");
    assertThat(normal.coveredFrom()).isEqualTo(NOW.minus(LogReader.WINDOW));
  }

  /** 报错很多时文件很快写满，Spring Boot 默认每 10 MB 切割一次并压缩；切割之前的报错仍要算进来。 */
  @Test
  void readsOnIntoTheFilesThatWereJustRotated() throws Exception {
    String error = " ERROR 9 --- [shop] [exec-1] shop.Api : order failed\n\tat shop.Api.call(Api.java:10)\n";
    zip("app.log.2026-12-22.0.gz", "2026-12-22T09:50:00Z" + error, NOW.minusSeconds(420));
    zip("app.log.2026-12-22.1.gz", "2026-12-22T09:55:00Z" + error, NOW.minusSeconds(60));
    // 早就切割好的、另一份日志和另一个实例的，都不能混进来。
    zip("app.log.2026-12-21.0.gz", "2026-12-22T09:51:00Z" + error, NOW.minus(LogReader.WINDOW).minusSeconds(1));
    Files.writeString(dir.resolve("app-error.log"), "2026-12-22T09:52:00Z" + error);
    Files.writeString(dir.resolve("app-2.log"), "2026-12-22T09:53:00Z" + error);

    for (String current : List.of("2026-12-22T09:59:30Z" + error, "")) {
      var result = read(current, "");
      assertThat(result.note()).isEqualTo("最近 15 分钟的日志");
      assertThat(result.topErrors()).hasSize(1);
      var top = result.topErrors().getFirst();
      assertThat(top.count()).isEqualTo(current.isEmpty() ? 2 : 3);
      assertThat(top.firstSeen()).isEqualTo("2026-12-22T09:50:00Z");
      assertThat(top.location()).isEqualTo("shop.Api.call(Api.java:10)");
    }
  }

  @Test
  void recognizesCommonNamesOfRotatedFiles() throws Exception {
    for (String name : List.of("app.log.1", "app.log-20261222", "app-2026-12-22.0.log", "app.2026-12-22.log")) {
      var file = Files.writeString(dir.resolve(name), "2026-12-22T09:50:00Z ERROR order failed\n");
      assertThat(read("2026-12-22T09:59:30Z ERROR order failed\n", "").scannedLines()).as(name).isEqualTo(2);
      Files.delete(file);
    }
  }

  /** 配置的是链接时，旧文件和真正的文件放在一起。 */
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void followsLinksToTheRotatedFiles() throws Exception {
    var data = Files.createDirectory(dir.resolve("data"));
    Files.writeString(data.resolve("shop.log.1"), "2026-12-22T09:50:00Z ERROR order failed\n");
    Files.writeString(data.resolve("shop.log"), "2026-12-22T09:59:30Z ERROR order failed\n");
    var link = Files.createSymbolicLink(dir.resolve("app.log"), data.resolve("shop.log"));
    assertThat(reader.search(LiveFixture.service(link.toString()), "", 5, NOW).scannedLines()).isEqualTo(2);
  }

  /** 旧文件还在压缩时读不了，要说清楚只读到了哪里，不能把读到的第一条当成故障开始的时间。 */
  @Test
  void saysHowFarBackItReadWhenARotatedFileIsUnreadable() throws Exception {
    zip("app.log.2026-12-22.0.gz", "2026-12-22T09:50:00Z ERROR order failed\n", NOW);
    var zipped = dir.resolve("app.log.2026-12-22.0.gz");
    Files.write(zipped, Arrays.copyOf(Files.readAllBytes(zipped), 20));
    var result = read("2026-12-22T09:58:30Z ERROR order failed\n", "");
    assertThat(result.scannedLines()).isEqualTo(1);
    assertThat(result.note()).contains("只读取了最近约 2 分钟");
    assertThat(result.coveredFrom()).isEqualTo("2026-12-22T09:58:30Z");
  }

  private void zip(String name, String text, Instant modified) throws Exception {
    var file = dir.resolve(name);
    try (var out = new GZIPOutputStream(Files.newOutputStream(file))) {
      out.write(text.getBytes(StandardCharsets.UTF_8));
    }
    Files.setLastModifiedTime(file, FileTime.from(modified));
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
    var none = reader.search(LiveFixture.service(""), "", 5, NOW);
    assertThat(none.configured()).isFalse();
    var missing = reader.search(LiveFixture.service(dir.resolve("no.log").toString()), "", 5, NOW);
    assertThat(missing.note()).contains("无法读取").doesNotContain("no.log");
    assertThat(read("plain line\n", "").timeFiltered()).isFalse();
    assertThat(read("2026-12-22T08:00:00Z ERROR old\n", "").note()).contains("最近 15 分钟没有日志");
  }

  /** 15 分钟窗口里可能还有上一次故障留下的大量错误，不能当成当前故障的依据。 */
  @Test
  void ongoingErrorsRankAboveMoreFrequentOnesThatStopped() throws Exception {
    var result = read(
      "2026-12-22T09:50:00Z ERROR stock returned 503\n".repeat(20) + "2026-12-22T09:59:30Z ERROR Failed to obtain JDBC Connection\n",
      ""
    );
    assertThat(result.topErrors()).extracting(LogReader.TopError::recent).containsExactly(1, 0);
    assertThat(result.topErrors().getFirst().message()).contains("JDBC Connection");
  }

  @Test
  void searchesByLevelAndExplainsWhyNothingMatched() throws Exception {
    String log = "2026-12-22T09:59:00Z ERROR 9 --- [shop] [exec-1] shop.Api : order rejected\n";
    assertThat(read(log, "error").scannedLines()).isEqualTo(1);
    assertThat(read(log, "database").note()).contains("1 条 ERROR", "空字符串");
    assertThat(read("2026-12-22T09:59:00Z INFO started\n", "database").note()).contains("没有匹配");
    assertThat(read("2026-12-22T08:00:00Z ERROR old\n", "database").note()).contains("一条日志都没有");
  }

  @Test
  void readsStructuredLogsInCommonLayouts() throws Exception {
    var result = read(
      """
      {"@timestamp":"2026-12-22T09:59:00.123Z","log.level":"ERROR","log.logger":"shop.Api","message":"order 1 failed","error.type":"java.net.SocketTimeoutException"}
      {"@timestamp":"2026-12-22T17:59:10.000+08:00","level":"ERROR","logger_name":"shop.Api","message":"pay failed","token":"abcdef","stack_trace":"java.lang.IllegalStateException: no price\\n\\tat shop.Pay.price(Pay.java:7)\\n"}
      {"orderId":7}
      """,
      ""
    );
    assertThat(result.levels()).isEqualTo(Map.of("ERROR", 2));
    assertThat(result.topErrors().getFirst().message()).isEqualTo("shop.Api: order 1 failed ⏎ java.net.SocketTimeoutException");
    assertThat(result.topErrors().getLast().message()).endsWith("IllegalStateException: no price");
    assertThat(result.topErrors().getLast().location()).isEqualTo("shop.Pay.price(Pay.java:7)");
    assertThat(result.toString()).doesNotContain("abcdef");
  }

  @Test
  void readsOnlyTheTailAndTreatsKeywordAsText() throws Exception {
    String line = "2026-12-22T09:59:00Z ERROR a.c failed\n";
    var result = read("2026-12-22T09:59:00Z ERROR FIRST\n" + line.repeat(LogReader.TAIL_BYTES / line.length() + 10), "a.c");
    assertThat(result.scannedLines()).isPositive().isLessThanOrEqualTo(LogReader.TAIL_BYTES / line.length());
    assertThat(read("2026-12-22T09:59:00Z ERROR abc\n", "a.c").scannedLines()).isZero();
  }

  private static final String FAILURE =
    """
    17:59:00 ERROR 9 --- [shop] [exec-1] shop.Api : order %d failed

    java.lang.NullPointerException: "price" is null
    \tat shop.Pay.price(Pay.java:7) ~[!/:1.0.0]
    \tat shop.Api.call(Api.java:10) ~[!/:1.0.0]""";

  private LogReader.Result readLoki(LokiFixture loki, String token) {
    var service = new LiveSettings.Service("shop", "", "", "{app=\"shop\"}", "", null);
    try (var client = loki.client(token)) {
      return new LogReader(new ObjectMapper(), client).search(service, "", 5, NOW);
    }
  }

  /** 堆栈的每一行是一条日志，两个实例同时报错；正文里的时间没有写时区，以 Loki 记录的为准。 */
  @Test
  void keepsErrorsAndTheirStacksTogetherInLoki() throws Exception {
    try (var loki = new LokiFixture()) {
      loki.push("a", NOW.minusSeconds(600), "2026-12-22 17:50:00 INFO 9 --- [shop] [exec-1] shop.Api : ok");
      loki.push("a", NOW.minusSeconds(60), "2026-12-22 " + FAILURE.formatted(1001));
      loki.push("b", NOW.minusSeconds(60), "2026-12-22 17:59:00 ERROR 9 --- [shop] [exec-1] shop.Api : stock returned 503");
      loki.pushWhole("b", NOW.minusSeconds(30), "2026-12-22 " + FAILURE.formatted(1002));
      loki.push("a", NOW.minusSeconds(1200), "2026-12-22 " + FAILURE.formatted(1000));
      var result = readLoki(loki, "loki-token");
      assertThat(result.note()).isEqualTo("最近 15 分钟的日志");
      assertThat(result.levels()).isEqualTo(Map.of("ERROR", 3, "INFO", 1));
      assertThat(result.topErrors()).extracting(LogReader.TopError::count).containsExactly(2, 1);
      var error = result.topErrors().getFirst();
      assertThat(error.location()).isEqualTo("shop.Pay.price(Pay.java:7)");
      assertThat(error.message()).isEqualTo("shop.Api: order 1001 failed ⏎ java.lang.NullPointerException: \"price\" is null");
      assertThat(error.lastSeen()).isEqualTo(NOW.minusSeconds(30));
      assertThat(result.topErrors().getLast().location()).isNull();
      assertThat(loki.queries).allMatch(query -> query.startsWith("{app=\"shop\"} !~ `"));
    }
  }

  /** 容器日志常常不在正文里写时间，只能靠缩进和异常类名认出堆栈。 */
  @Test
  void recognizesStacksWithoutTimeInTheText() throws Exception {
    try (var loki = new LokiFixture()) {
      loki.push("a", NOW.minusSeconds(60), "ERROR shop.Api - order 1 failed\njava.lang.NullPointerException: x\n\tat shop.Pay.price(Pay.java:7)\nINFO shop.Api - ok");
      var result = readLoki(loki, "loki-token");
      assertThat(result.levels()).isEqualTo(Map.of("ERROR", 1, "INFO", 1));
      assertThat(result.topErrors().getFirst().location()).isEqualTo("shop.Pay.price(Pay.java:7)");
    }
  }

  @Test
  void pagesThroughLokiAndSaysHowFarBackItRead() throws Exception {
    try (var loki = new LokiFixture()) {
      for (int i = 0; i < 9000; i++) loki.push("a", NOW.minusMillis(1000 + i * 90L), "2026-12-22 17:59:00 ERROR order rejected");
      var all = readLoki(loki, "loki-token");
      assertThat(all.topErrors().getFirst().count()).isEqualTo(9000);
      assertThat(all.note()).isEqualTo("最近 15 分钟的日志");
      assertThat(loki.queries).hasSizeBetween(3, 4);

      for (int i = 0; i < 40000; i++) loki.push("b", NOW.minusMillis(1000 + i * 20L), "2026-12-22 17:59:00 ERROR order rejected");
      var busy = readLoki(loki, "loki-token");
      assertThat(busy.note()).startsWith("日志量较大，只读取了最近约");
      assertThat(busy.coveredFrom()).isBetween(NOW.minusSeconds(720), NOW.minusSeconds(420));
    }
  }

  /** 采集程序只精确到毫秒时，很多条日志的时间相同，一页会在它们中间截断。 */
  @Test
  void linesWithTheSameTimeAreNeitherLostNorRepeatedBetweenPages() throws Exception {
    try (var loki = new LokiFixture()) {
      for (int i = 0; i < 7000; i++) loki.pushWhole(i % 2 == 0 ? "a" : "b", NOW.minusMillis(1000 + i / 7), "2026-12-22 17:59:00 ERROR order rejected");
      assertThat(readLoki(loki, "loki-token").topErrors().getFirst().count()).isEqualTo(7000);
      // 同一时刻的日志比一页还多，读不全，但要能继续往前读。
      for (int i = 0; i < 6000; i++) loki.pushWhole("a", NOW.minusMillis(500), "2026-12-22 17:59:00 WARN burst");
      var result = readLoki(loki, "loki-token");
      assertThat(result.levels().get("ERROR")).isEqualTo(7000);
      assertThat(result.levels().get("WARN")).isBetween(5000, 6000);
    }
  }

  @Test
  void explainsWhyLokiCannotBeRead() throws Exception {
    try (var loki = new LokiFixture()) {
      assertThat(readLoki(loki, "wrong").note()).contains("HTTP 401", "log-query").doesNotContain("loki-token");
      assertThat(readLoki(loki, "loki-token").note()).contains("最近 15 分钟没有日志", "log-query");
    }
    var service = new LiveSettings.Service("shop", "", "", "{app=\"shop\"}", "", null);
    assertThat(reader.search(service, "", 5, NOW).note()).contains("LOKI_BASE_URL");
    assertThatThrownBy(() -> new LiveSettings.Service("shop", "", "app.log", "{app=\"shop\"}", "", null)).hasMessageContaining("只能填一个");
    assertThatThrownBy(() -> new LiveSettings.Service("shop", "", "", "rate({app=\"shop\"}[5m])", "", null)).hasMessageContaining("标签选择器");
  }
}
