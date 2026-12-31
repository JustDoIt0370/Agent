package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Investigation;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;

/** 用本机 HTTP 服务代替群机器人，检查签名、消息格式和失败处理。 */
class NotifierTest {

  private RobotFixture robot;

  @BeforeEach
  void start() throws Exception {
    robot = new RobotFixture();
  }

  @AfterEach
  void stop() {
    robot.close();
  }

  private Notifier notifier(LiveSettings.Channel channel) {
    var settings = new LiveSettings(
      List.of(), "", "", "", null, null, "", "http://127.0.0.1:8080/", new LiveSettings.Notification(channel, robot.url(), "SECtest")
    );
    return new Notifier(settings, new LiveRunbooks(settings, LiveFixture.keywordsOnly()), new ObjectMapper());
  }

  private static Investigation run(String summary, String error) {
    var diagnosis = new Investigation.Diagnosis("SLOW_DATABASE", summary, 0.8, List.of("EV-001"), "LIVE-DB-001", "NONE");
    return new Investigation("run-1", "live:shop", Instant.now(), "MODEL", "告警", "COMPLETED", List.of(), List.of(), diagnosis, error, 1, 1, 1);
  }

  private static List<LiveDesk.Incident> alert(String summary) {
    var now = Instant.now();
    return List.of(new LiveDesk.Incident("i1", "shop", "HighLatency", "critical", summary, "FIRING", now, now, null, 1, "run-1"));
  }

  /** 期望值由 Python hmac 模块独立算出。 */
  @Test
  void signaturesMatchTheOfficialAlgorithms() {
    assertThat(Notifier.sign("SECtest", "1700000000000\nSECtest")).isEqualTo("aZLLrriXgn05YbwaGR7knYsLeJADjr9NwLaNNKpxh4g=");
    assertThat(Notifier.sign("1700000000\nSECtest", "")).isEqualTo("G7XpBpG8NgG02fJOAhX6FRAObIljmFoxVReo8I62pEk=");
  }

  @Test
  void eachChannelUsesItsOwnFormatAndSignature() throws Exception {
    notifier(LiveSettings.Channel.DINGTALK).test();
    var ding = robot.next();
    String time = ding.parameters().get("timestamp");
    assertThat(time).hasSize(13);
    assertThat(ding.parameters().get("sign")).isEqualTo(Notifier.sign("SECtest", time + "\nSECtest"));
    assertThat(ding.body().at("/markdown/text").asText()).contains("测试消息");

    notifier(LiveSettings.Channel.FEISHU).test();
    var feishu = robot.next();
    time = feishu.body().path("timestamp").asText();
    assertThat(time).hasSize(10);
    assertThat(feishu.body().path("sign").asText()).isEqualTo(Notifier.sign(time + "\nSECtest", ""));
    assertThat(feishu.body().at("/card/header/title/content").asText()).contains("测试消息");

    notifier(LiveSettings.Channel.WECOM).test();
    var wecom = robot.next();
    assertThat(wecom.parameters()).doesNotContainKey("sign");
    assertThat(wecom.body().at("/markdown/content").asText()).contains("测试消息");
  }

  @Test
  void rejectionIsReportedAndOnlyServerErrorsAreRetried() throws Exception {
    var notifier = notifier(LiveSettings.Channel.DINGTALK);
    robot.reply = "{\"errcode\":310000,\"errmsg\":\"sign not match\"}";
    var rejected = notifier.test();
    assertThat(rejected.ok()).isFalse();
    assertThat(rejected.message()).contains("310000", "sign not match").doesNotContain("robot-key");
    assertThat(robot.received).hasSize(1);
    robot.received.clear();
    robot.reply = "{\"errcode\":0}";
    robot.statuses.add(502);
    assertThat(notifier.test().ok()).isTrue();
    assertThat(robot.received).hasSize(2);
    assertThat(notifier.status().toString()).doesNotContain("robot-key");
  }

  @Test
  void alertTextCannotCreateLinksOrMentionEveryone() throws Exception {
    notifier(LiveSettings.Channel.WECOM).diagnosed("shop", alert("<@all> [点我](http://evil.example)"), run("现象\n依据", null));
    String text = robot.next().body().at("/markdown/content").asText();
    assertThat(text).doesNotContain("<@all>", "[点我]");
    assertThat(text).contains("[shop] 数据库慢", "**模型诊断**", "LIVE-DB-001", "http://127.0.0.1:8080/#console?run=run-1").doesNotContain("已恢复");
  }

  @Test
  void manyAlertsAreShortenedInsteadOfHidingTheConclusion() throws Exception {
    notifier(LiveSettings.Channel.WECOM).diagnosed("shop", Collections.nCopies(30, alert("慢").getFirst()), run("现象", null));
    String text = robot.next().body().at("/markdown/content").asText();
    assertThat(text.split("HighLatency", -1)).hasSize(6);
    assertThat(text).contains("共 30 条", "现象");
  }

  @Test
  void longMessagesStayWithinTheChannelLimitAndKeepTheLink() throws Exception {
    notifier(LiveSettings.Channel.WECOM).diagnosed("shop", alert("慢"), run("很长的结论".repeat(400), null));
    String text = robot.next().body().at("/markdown/content").asText();
    assertThat(text.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(4096);
    assertThat(text).contains("#console?run=run-1");
  }

  @Test
  void inspectionListsProblemsFirstAndMergesHealthyServices() throws Exception {
    var finding = new LiveInspector.Finding(LiveInspector.Level.WATCH, "GC 后堆占用持续上涨");
    var services = List.of(
      new LiveInspector.ServiceReport("shop", "订单组", LiveInspector.Level.WATCH, List.of(finding)),
      new LiveInspector.ServiceReport("pay", "", LiveInspector.Level.GOOD, List.of()),
      new LiveInspector.ServiceReport("cart", "", LiveInspector.Level.GOOD, List.of())
    );
    var notifier = notifier(LiveSettings.Channel.DINGTALK);
    notifier.inspected(new LiveInspector.Report("r", Instant.now(), services, 2));
    assertThat(robot.next().body().at("/markdown/text").asText()).isEqualTo(
      "### [每日巡检] 1 个服务需要关注\n\n**shop**（订单组）\n\n- GC 后堆占用持续上涨\n\n其余正常：pay、cart\n\n" +
      "还有 2 次诊断没有确认实际原因，确认后同类故障会引用。\n\n[打开服务值班](http://127.0.0.1:8080/#live)"
    );
    notifier.inspected(new LiveInspector.Report("r", Instant.now(), services.subList(1, 3), 0));
    assertThat(robot.next().body().at("/markdown/text").asText()).contains("2 个服务都正常", "过去 24 小时都正常：pay、cart").doesNotContain("没有确认");
  }

  @Test
  void conclusionTakenOverByRulesSaysSo() throws Exception {
    notifier(LiveSettings.Channel.DINGTALK).diagnosed("shop", alert("慢"), run("现象", "模型没有完成诊断：超时。以下结论由规则给出。"));
    assertThat(robot.next().body().at("/markdown/text").asText()).contains("模型没有完成诊断", "**规则诊断**");
  }

  @Test
  void robotAddressMustBeEncrypted() {
    for (String url : List.of("http://oapi.example.com/send", "not a url")) {
      assertThatThrownBy(() -> new LiveSettings.Notification(LiveSettings.Channel.DINGTALK, url, "")).hasMessageContaining("https");
    }
  }
}
