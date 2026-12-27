package dev.portfolio.opspilot.agent;

import static org.assertj.core.api.Assertions.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

class LocalTimestampTest {

  /** 规则会把证据里的时间解析回来；整分钟的时间曾经因为省略了秒而解析失败，整次诊断随之失败。 */
  @Test
  void keepsSecondsOnTheExactMinute() {
    var time = Instant.parse("2026-12-23T11:01:00.482Z");
    assertThat(Instant.parse(LocalTimestamp.of(time))).isEqualTo(time.truncatedTo(ChronoUnit.SECONDS));
  }
}
