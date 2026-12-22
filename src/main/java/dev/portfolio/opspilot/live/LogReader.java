package dev.portfolio.opspilot.live;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 读取配置中指定的日志文件尾部，返回错误汇总和少量样例。
 *
 * <p>日志正文离开本机（发给模型）之前先脱敏；只读最近 2 MiB，避免大文件拖慢诊断。
 */
@Component
public class LogReader {

  static final int TAIL_BYTES = 2 * 1024 * 1024;
  static final Duration WINDOW = Duration.ofMinutes(15);

  public record Line(Instant timestamp, String level, String message) {}

  public record TopError(String message, int count, Instant lastSeen) {}

  /** timeFiltered 为 false 表示日志没有可识别的时间，结果可能包含较早的内容。 */
  public record Result(
    boolean configured,
    String note,
    boolean timeFiltered,
    int scannedLines,
    Map<String, Integer> levels,
    List<TopError> topErrors,
    List<Line> samples
  ) {}

  private static final Pattern HEAD = Pattern.compile(
    "^(\\d{4}-\\d\\d-\\d\\d)[T ](\\d\\d:\\d\\d:\\d\\d)(?:[.,](\\d{1,9}))?(Z|[+-]\\d\\d:?\\d\\d)?\\s+(.*)$"
  );
  private static final Pattern LEVEL = Pattern.compile("\\b(TRACE|DEBUG|INFO|WARN|ERROR|FATAL)\\b");
  /** Spring Boot 默认格式中的级别、进程号和线程名；去掉后同一错误才能归为一组。 */
  private static final Pattern BOOT_PREFIX = Pattern.compile("^[A-Z]+\\s+\\d+\\s+---\\s+(?:\\[[^\\]]*]\\s*)+([\\w.$\\[\\]/-]+)\\s+:\\s");
  private static final List<Map.Entry<Pattern, String>> SECRETS = List.of(
    Map.entry(Pattern.compile("(?i)(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}"), "$1 [已脱敏]"),
    Map.entry(
      Pattern.compile("(?i)([\\w-]*(?:password|passwd|secret|token|api[_-]?key))([\"']?\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;&}]+)"),
      "$1$2[已脱敏]"
    ),
    Map.entry(Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.]+"), "[邮箱]"),
    Map.entry(Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?![\\dXx])"), "[证件号]"),
    Map.entry(Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)"), "[手机号]")
  );

  public Result search(LiveSettings.Service service, String keyword, int limit, Instant now) {
    if (service.logFile().isEmpty()) return empty(false, "该服务没有配置日志文件");
    List<String> raw;
    try {
      raw = tail(Path.of(service.logFile()));
    } catch (IOException | InvalidPathException e) {
      return empty(true, "日志文件无法读取，请检查 log-file 配置和文件权限");
    }
    var lines = new ArrayList<Line>();
    boolean dated = false;
    for (String text : raw) {
      var head = HEAD.matcher(text);
      if (head.matches()) {
        dated = true;
        var level = LEVEL.matcher(head.group(5));
        lines.add(new Line(time(head), level.find() ? level.group(1) : "", redact(BOOT_PREFIX.matcher(head.group(5)).replaceFirst("$1: "))));
      } else if (dated && !lines.isEmpty()) {
        // 堆栈等续行没有时间，跟随上一条；只保留异常类型与 Caused by，不展开整个堆栈。
        if (text.startsWith("Caused by:") || text.matches("^[\\w.$]+(Exception|Error)(:.*)?$")) {
          var last = lines.removeLast();
          if (last.message().length() < 1000) last = new Line(last.timestamp(), last.level(), last.message() + " ⏎ " + redact(text));
          lines.add(last);
        }
      } else if (!text.isBlank()) {
        var level = LEVEL.matcher(text);
        lines.add(new Line(null, level.find() ? level.group(1) : "", redact(text)));
      }
    }
    if (dated) lines.removeIf(l -> l.timestamp() == null || l.timestamp().isBefore(now.minus(WINDOW)));
    String needle = keyword.toLowerCase(Locale.ROOT);
    if (!needle.isBlank()) lines.removeIf(l -> !l.message().toLowerCase(Locale.ROOT).contains(needle));
    return summarize(lines, dated, limit);
  }

  private static Result summarize(List<Line> lines, boolean dated, int limit) {
    var levels = new TreeMap<String, Integer>();
    var groups = new LinkedHashMap<String, TopError>();
    for (var line : lines) {
      if (!line.level().isEmpty()) levels.merge(line.level(), 1, Integer::sum);
      if (!isError(line)) continue;
      groups.merge(
        template(line.message()),
        new TopError(shorten(line.message()), 1, line.timestamp()),
        (old, item) -> new TopError(old.message(), old.count() + 1, item.lastSeen())
      );
    }
    var top = groups
      .values()
      .stream()
      .sorted(Comparator.comparingInt(TopError::count).reversed())
      .limit(5)
      .toList();
    var important = lines.stream().filter(l -> isError(l) || l.level().equals("WARN")).toList();
    var source = important.isEmpty() ? lines : important;
    var samples = source
      .subList(Math.max(0, source.size() - limit), source.size())
      .stream()
      .map(l -> new Line(l.timestamp(), l.level(), shorten(l.message())))
      .toList();
    String note = lines.isEmpty() ? "没有匹配的日志；不代表服务没有错误" : dated ? "最近 15 分钟的日志" : "日志没有可识别的时间，未按时间过滤";
    return new Result(true, note, dated, lines.size(), levels, top, samples);
  }

  private static List<String> tail(Path path) throws IOException {
    if (!Files.isRegularFile(path)) throw new NoSuchFileException("log");
    try (var file = new RandomAccessFile(path.toFile(), "r")) {
      long start = Math.max(0, file.length() - TAIL_BYTES);
      file.seek(start);
      byte[] bytes = new byte[(int) (file.length() - start)];
      file.readFully(bytes);
      var lines = new String(bytes, StandardCharsets.UTF_8).lines().toList();
      // 从中间截断时，第一行可能不完整。
      return start == 0 || lines.isEmpty() ? lines : lines.subList(1, lines.size());
    }
  }

  private static Instant time(java.util.regex.Matcher head) {
    try {
      String fraction = head.group(3) == null ? "" : "." + head.group(3);
      var local = LocalDateTime.parse(head.group(1) + "T" + head.group(2) + fraction);
      return head.group(4) == null
        ? local.atZone(ZoneId.systemDefault()).toInstant()
        : local.toInstant(ZoneOffset.of(head.group(4)));
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static boolean isError(Line line) {
    return line.level().equals("ERROR") || line.level().equals("FATAL");
  }

  /** 去掉编号、数字等变化部分，让同一种错误归为一组。 */
  private static String template(String message) {
    return message.replaceAll("[0-9a-fA-F]{8,}(-[0-9a-fA-F]{4,})*", "#").replaceAll("\\d+", "#");
  }

  static String redact(String text) {
    for (var rule : SECRETS) text = rule.getKey().matcher(text).replaceAll(rule.getValue());
    return text;
  }

  private static String shorten(String text) {
    return text.length() <= 400 ? text : text.substring(0, 400) + "…";
  }

  private static Result empty(boolean configured, String note) {
    return new Result(configured, note, false, 0, Map.of(), List.of(), List.of());
  }
}
