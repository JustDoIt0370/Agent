package dev.portfolio.opspilot.agent;

import java.time.*;
import java.time.format.DateTimeFormatter;

/** 给模型看的时间：带时区的本地时间，精确到秒。模型会照抄看到的时间，给它 UTC，结论里的时间就会差几个小时。 */
public final class LocalTimestamp {

  /** 不能用 OffsetDateTime.toString：整分钟时它省略秒，之后 Instant.parse 会失败。 */
  private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

  private LocalTimestamp() {}

  public static String of(Instant time) {
    return FORMAT.format(time.atZone(ZoneId.systemDefault()));
  }
}
