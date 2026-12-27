package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.telemetry.LokiClient;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import org.springframework.stereotype.Component;

/**
 * 读取服务最近的日志，来自配置中指定的本机文件或 Loki，返回错误汇总和少量样例。支持 Spring Boot 默认格式，以及每行一个 JSON
 * 的结构化日志。
 *
 * <p>日志正文离开本机（发给模型）之前先脱敏；最多读最后 16 MiB，避免大文件拖慢诊断。
 */
@Component
public class LogReader {

  /** 先读一小段，不够 15 分钟再加大。每次报错都打印完整堆栈时，1 MiB 往往只有十来秒。 */
  private static final int FIRST_BYTES = 1024 * 1024;
  static final int TAIL_BYTES = 16 * 1024 * 1024;
  static final Duration WINDOW = Duration.ofMinutes(15);
  /** 与 {@link SignalReader#WINDOW} 一致，用来区分“正在发生”和“之前发生过”的错误。 */
  static final Duration RECENT = Duration.ofMinutes(2);
  /** 一条日志都没有时要说清楚，否则模型会换着关键词反复查。 */
  static final String SILENT = "最近 15 分钟一条日志都没有，换关键词也查不到";
  static final String UNMATCHED = "没有匹配的日志；不代表服务没有错误";

  /** location 是堆栈里第一处业务代码，没有堆栈时为 null。 */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Line(Instant timestamp, String level, String message, String location) {}

  /**
   * 一类错误。
   *
   * @param location 抛出异常的业务代码位置，没有堆栈时为 null；堆栈被 JVM 省略时取更早的同类异常，并注明
   * @param recent 最近 2 分钟的次数，为 0 说明这类错误已经停止；日志没有时间时无法区分，等于 count
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record TopError(String message, String location, int count, int recent, Instant firstSeen, Instant lastSeen) {}

  /**
   * @param timeFiltered 为 false 表示日志没有可识别的时间，结果可能包含较早的内容
   * @param coveredFrom 从什么时间开始的日志读全了；日志量很大时晚于 15 分钟前，没有可识别的时间时为 null
   */
  public record Result(
    boolean configured,
    String note,
    boolean timeFiltered,
    Instant coveredFrom,
    int scannedLines,
    Map<String, Integer> levels,
    List<TopError> topErrors,
    List<Line> samples
  ) {}

  private static final Pattern HEAD = Pattern.compile(
    "^\\[?(\\d{4}-\\d\\d-\\d\\d)[T ](\\d\\d:\\d\\d:\\d\\d)(?:[.,](\\d{1,9}))?(Z|[+-]\\d\\d:?\\d\\d)?]?\\s+(.*)$"
  );
  private static final Pattern LEVEL = Pattern.compile("\\b(TRACE|DEBUG|INFO|WARN|ERROR|FATAL)\\b");
  /** Spring Boot 默认格式中的级别、进程号和线程名；去掉后同一错误才能归为一组。 */
  private static final Pattern BOOT_PREFIX = Pattern.compile("^[A-Z]+\\s+\\d+\\s+---\\s+(?:\\[[^\\]]*]\\s*)+([\\w.$\\[\\]/-]+)\\s+:\\s");
  /** 同一处代码反复抛出这些异常时，JVM 会省略堆栈和说明，只剩一个类名。 */
  private static final Pattern STACK_OMITTED = Pattern.compile(
    "java\\.lang\\.(?:NullPointer|Arithmetic|ArrayIndexOutOfBounds|ClassCast|ArrayStore|NegativeArraySize)Exception$"
  );
  private static final Pattern TYPE = Pattern.compile("java\\.lang\\.\\w+Exception");
  /** 异常类名的结尾和后面的说明；内部类也算，例如 HttpServerErrorException$ServiceUnavailable: 503。 */
  private static final String THROWABLE = "(?:Exception|Error)(?:\\$\\w+)*(?::.*)?$";
  private static final Pattern EXCEPTION = Pattern.compile("^(?:Caused by: .+|[\\w.$]+" + THROWABLE + ")");
  /** 正文没有时间时，靠缩进和带包名的异常类名认出堆栈。 */
  private static final Pattern STACK = Pattern.compile("^(?:\\s+(?:at |\\.\\.\\. \\d).*|Caused by: .+|[\\w$]+\\.[\\w.$]*" + THROWABLE + ")");
  /**
   * 堆栈中的一帧，例如 at com.shop.OrderService.pay(OrderService.java:88)，方法名也可能是 &lt;init&gt;。动态代理生成的帧没有源文件，不匹配。
   */
  private static final Pattern FRAME = Pattern.compile("^\\s+at (?:[^\\s(]*/)?([\\w.$<>]+\\([\\w$]+\\.\\w+:\\d+\\)).*$");
  /** JDK、框架和驱动的包；第一处不属于它们的代码就是业务代码。 */
  private static final String LIBRARIES =
    "(?:javax?|jakarta|jdk|sun|kotlin|scala|reactor|feign|okhttp3|okio|redis|io\\.(?:netty|lettuce|micrometer|undertow|grpc)|" +
    "com\\.(?:sun|zaxxer|mysql|fasterxml|google|alibaba|baomidou|github|microsoft|netflix)|oracle|" +
    "org\\.(?:springframework|apache|hibernate|mybatis|postgresql|mariadb|h2|eclipse|redisson|slf4j|aspectj|jboss|mongodb|elasticsearch))\\.";
  private static final Pattern LIBRARY = Pattern.compile("^" + LIBRARIES + ".*");
  /** 堆栈的每一行单独成为一条日志时，框架的帧占九成以上又用不到，让 Loki 先去掉，才能往前多读一段时间。 */
  private static final String WITHOUT_LIBRARY_FRAMES = " !~ `^\\s+at (?:[^\\s(]*/)?" + LIBRARIES + "`";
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

  /** 正在读取的一条日志。堆栈等续行没有时间，跟随上一条；只保留异常类型和业务代码位置，不展开整个堆栈。 */
  private static final class Entry {

    private final Instant timestamp;
    private final String level;
    private final String message;
    private final List<String> exceptions = new ArrayList<>();
    private String location;
    private boolean located;

    Entry(Instant timestamp, String level, String message) {
      this.timestamp = timestamp;
      this.level = level;
      this.message = message;
    }

    void follow(String text) {
      if (EXCEPTION.matcher(text).matches()) {
        exceptions.add(redact(text));
        // 越靠后的 Caused by 越接近根因，它有业务代码时替换前面的位置。
        located = false;
        return;
      }
      var frame = located ? null : FRAME.matcher(text);
      if (frame == null || !frame.matches() || LIBRARY.matcher(frame.group(1)).matches()) return;
      location = frame.group(1);
      located = true;
    }

    /** 异常链很长时只留第一个和最后一个，最后一个是根因。 */
    Line line() {
      var parts = new ArrayList<>(List.of(message));
      if (!exceptions.isEmpty()) parts.add(exceptions.getFirst());
      if (exceptions.size() > 2) parts.add("…");
      if (exceptions.size() > 1) parts.add(exceptions.getLast());
      return new Line(timestamp, level, String.join(" ⏎ ", parts), location);
    }
  }

  private record Recent(List<Line> lines, boolean truncated) {}

  private record Tail(List<LokiClient.Line> lines, boolean truncated) {}

  private final ObjectMapper json;
  private final LokiClient loki;

  public LogReader(ObjectMapper json, LokiClient loki) {
    this.json = json;
    this.loki = loki;
  }

  public Result search(LiveSettings.Service service, String keyword, int limit, Instant now) {
    if (!service.hasLogs()) return empty(false, "该服务没有配置日志");
    Recent recent;
    try {
      recent = service.logQuery().isEmpty() ? readFile(service, now) : readLoki(service, now);
    } catch (IOException e) {
      return empty(true, e.getMessage());
    }
    var lines = new ArrayList<>(recent.lines());
    boolean dated = lines.stream().anyMatch(l -> l.timestamp() != null);
    var from = dated ? now.minus(WINDOW) : null;
    if (dated) lines.removeIf(l -> l.timestamp() == null || l.timestamp().isBefore(now.minus(WINDOW)));
    String note = dated ? "最近 15 分钟的日志" : "日志没有可识别的时间，未按时间过滤";
    if (dated && recent.truncated() && !lines.isEmpty()) {
      // 截断后的第一条如果仍在 15 分钟以内，更早的日志没有读到。
      var first = lines.getFirst().timestamp();
      if (Duration.between(from, first).compareTo(Duration.ofMinutes(1)) > 0) {
        from = first;
        note = "日志量较大，只读取了最近约 " + (Duration.between(first, now).toMinutes() + 1) + " 分钟";
      }
    }
    // 级别也参与匹配：按 error 搜索时，正文里没有 error 字样的 ERROR 日志同样要返回。
    long errors = lines.stream().filter(LogReader::isError).count();
    String needle = keyword.strip().toLowerCase(Locale.ROOT);
    boolean silent = lines.isEmpty();
    lines.removeIf(l -> !(l.level() + " " + l.message()).toLowerCase(Locale.ROOT).contains(needle));
    if (lines.isEmpty()) {
      note = needle.isEmpty()
        ? "最近 15 分钟没有日志，请确认 " + (service.logQuery().isEmpty() ? "log-file 是服务正在写入的文件" : "log-query 能查到这个服务的日志")
        : silent ? SILENT : UNMATCHED;
      if (errors > 0) note = "没有包含该关键词的日志，但同一时段有 " + errors + " 条 ERROR；keyword 传空字符串可查看";
    }
    return summarize(lines, dated, from, note, limit, now);
  }

  private Recent readFile(LiveSettings.Service service, Instant now) throws IOException {
    try {
      var tail = tail(Path.of(service.logFile()), now.minus(WINDOW));
      return new Recent(parse(tail.lines()), tail.truncated());
    } catch (IOException | InvalidPathException e) {
      throw new IOException("日志文件无法读取，请检查 log-file 配置和文件权限");
    }
  }

  /** 每条日志流单独解析，再按时间合并，不同实例的堆栈才不会混在一起。 */
  private Recent readLoki(LiveSettings.Service service, Instant now) throws IOException {
    var logs = loki.read(service.logQuery() + WITHOUT_LIBRARY_FRAMES, now.minus(WINDOW), now);
    var lines = logs
      .streams()
      .stream()
      .map(stream -> stream.stream().flatMap(l -> l.text().lines().map(text -> new LokiClient.Line(l.timestamp(), text))).toList())
      .flatMap(stream -> parse(stream).stream())
      .sorted(Comparator.comparing(Line::timestamp))
      .toList();
    return new Recent(lines, logs.truncated());
  }

  /** Loki 记录了每条日志的时间，以它为准：正文里的时间可能没有写时区。读文件时只能从正文里认。 */
  private List<Line> parse(List<LokiClient.Line> raw) {
    var lines = new ArrayList<Entry>();
    boolean dated = false;
    for (var item : raw) {
      String text = item.text();
      var structured = text.startsWith("{") ? structured(item) : null;
      if (structured != null) {
        lines.add(structured);
        continue;
      }
      var head = HEAD.matcher(text);
      if (head.matches()) {
        dated = true;
        var level = LEVEL.matcher(head.group(5));
        var time = item.timestamp() == null ? time(head) : item.timestamp();
        lines.add(new Entry(time, level.find() ? level.group(1) : "", redact(BOOT_PREFIX.matcher(head.group(5)).replaceFirst("$1: "))));
      } else if (!lines.isEmpty() && (dated || STACK.matcher(text).matches())) {
        lines.getLast().follow(text);
      } else if (!text.isBlank()) {
        var level = LEVEL.matcher(text);
        lines.add(new Entry(item.timestamp(), level.find() ? level.group(1) : "", redact(text)));
      }
    }
    return lines.stream().map(Entry::line).collect(Collectors.toCollection(ArrayList::new));
  }

  /** 兼容 Logstash、ECS 等常见字段名；不是日志对象时返回 null，按普通文本处理。 */
  private Entry structured(LokiClient.Line line) {
    try {
      var node = json.readTree(line.text());
      String message = first(node, "/message", "/msg", "/short_message");
      if (message.isEmpty()) return null;
      var entry = new Entry(
        line.timestamp() == null ? instant(first(node, "/@timestamp", "/timestamp", "/time")) : line.timestamp(),
        first(node, "/level", "/log/level", "/log.level", "/severity").toUpperCase(Locale.ROOT),
        redact(first(node, "/logger_name", "/log/logger", "/log.logger", "/logger") + ": " + message)
      );
      String stack = first(node, "/stack_trace", "/error/stack_trace", "/error.stack_trace", "/exception/stacktrace", "/stackTrace");
      stack.lines().forEach(entry::follow);
      String error = first(node, "/error/type", "/error.type", "/exception");
      if (entry.exceptions.isEmpty() && !error.isEmpty()) entry.exceptions.add(redact(error));
      return entry;
    } catch (JsonProcessingException e) {
      return null;
    }
  }

  private static String first(JsonNode node, String... paths) {
    return Arrays.stream(paths)
      .map(path -> node.at(path).asText(""))
      .filter(value -> !value.isBlank())
      .findFirst()
      .orElse("");
  }

  private static Instant instant(String text) {
    var head = HEAD.matcher(text + " ");
    return head.matches() ? time(head) : null;
  }

  private static Result summarize(List<Line> lines, boolean dated, Instant from, String note, int limit, Instant now) {
    var levels = new TreeMap<String, Integer>();
    var groups = new LinkedHashMap<String, TopError>();
    var located = new HashMap<String, String>();
    for (var line : lines) {
      if (!line.level().isEmpty()) levels.merge(line.level(), 1, Integer::sum);
      if (!isError(line)) continue;
      String location = line.location();
      var omitted = STACK_OMITTED.matcher(line.message());
      if (location != null) {
        for (var type : TYPE.matcher(line.message()).results().toList()) located.put(type.group(), location);
      } else if (omitted.find()) {
        String earlier = located.get(omitted.group());
        location = earlier == null
          ? "JVM 省略了反复出现的堆栈，请往前翻日志，找这个异常第一次出现的位置"
          : earlier + "（JVM 省略了反复出现的堆栈，这是更早的同类异常的位置）";
      }
      groups.merge(
        template(line.message() + location),
        new TopError(shorten(line.message()), location, 1, recent(line, now) ? 1 : 0, line.timestamp(), line.timestamp()),
        (old, item) ->
          new TopError(old.message(), old.location(), old.count() + 1, old.recent() + item.recent(), old.firstSeen(), item.lastSeen())
      );
    }
    var top = groups
      .values()
      .stream()
      .sorted(Comparator.comparingInt(TopError::recent).thenComparingInt(TopError::count).reversed())
      .limit(5)
      .toList();
    var important = lines.stream().filter(l -> isError(l) || l.level().equals("WARN")).toList();
    var source = important.isEmpty() ? lines : important;
    var samples = source
      .subList(Math.max(0, source.size() - limit), source.size())
      .stream()
      .map(l -> new Line(l.timestamp(), l.level(), shorten(l.message()), l.location()))
      .toList();
    return new Result(true, note, dated, from, lines.size(), levels, top, samples);
  }

  private static boolean recent(Line line, Instant now) {
    return line.timestamp() == null || !line.timestamp().isBefore(now.minus(RECENT));
  }

  /**
   * 从文件末尾往前读，直到包含 since 之前的日志，或达到上限。报错很多时，文件几分钟就会写满并切割一次，
   * 读完当前文件还不够，就接着读切割出来的旧文件。
   */
  private Tail tail(Path path, Instant since) throws IOException {
    if (!Files.isRegularFile(path)) throw new NoSuchFileException("log");
    int size = FIRST_BYTES;
    var tail = tail(path, size);
    while (tail.truncated() && size < TAIL_BYTES && !startsBefore(tail.lines(), since)) tail = tail(path, size *= 4);
    if (tail.truncated()) return tail;
    // 配置的可能是链接，旧文件在它指向的目录里。
    for (var older : rotated(path.toRealPath(), since)) {
      // 刚切割完时，当前文件可能还是空的。
      if (tail.truncated() || (!tail.lines().isEmpty() && startsBefore(tail.lines(), since))) break;
      tail = prepend(older, tail);
    }
    return tail;
  }

  /** 同一目录里切割出来的旧文件，新的在前。名字形如 app.log.1、app.log.2026-12-24.0.gz 或 app-2026-12-24.0.log。 */
  private static List<Path> rotated(Path path, Instant since) {
    String name = path.getFileName().toString();
    int dot = name.lastIndexOf('.');
    String extension = dot < 0 ? "" : name.substring(dot);
    String stem = name.substring(0, name.length() - extension.length());
    var pattern = Pattern.compile(
      "(?:" + Pattern.quote(name) + "[-._]\\d|" + Pattern.quote(stem) + "[-._]\\d{4}-?\\d\\d-?\\d\\d)[-._\\d]*(?:" +
        Pattern.quote(extension) + ")?(?:\\.gz)?"
    );
    var files = path
      .getParent()
      .toFile()
      .listFiles(f -> pattern.matcher(f.getName()).matches() && f.lastModified() >= since.toEpochMilli());
    if (files == null) return List.of();
    return Arrays.stream(files).sorted(Comparator.comparingLong(File::lastModified).reversed()).map(File::toPath).toList();
  }

  /** 把旧文件的内容接到前面。达到上限，或旧文件读不了（例如还在压缩），都算没有读全。 */
  private static Tail prepend(Path older, Tail tail) {
    int room = TAIL_BYTES - tail.lines().stream().mapToInt(l -> l.text().length()).sum();
    if (room < FIRST_BYTES) return new Tail(tail.lines(), true);
    try {
      var part = older.toString().endsWith(".gz") ? unzip(older, room) : tail(older, room);
      var lines = new ArrayList<>(part.lines());
      lines.addAll(tail.lines());
      return new Tail(lines, part.truncated());
    } catch (IOException e) {
      return new Tail(tail.lines(), true);
    }
  }

  /** 压缩文件只能从头解压，边读边丢掉超出上限的开头。 */
  private static Tail unzip(Path path, int size) throws IOException {
    if (Files.size(path) > TAIL_BYTES) throw new IOException("too large to unzip");
    var lines = new ArrayDeque<LokiClient.Line>();
    int length = 0;
    boolean truncated = false;
    try (
      var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(path), 65536), StandardCharsets.UTF_8))
    ) {
      for (String text; (text = in.readLine()) != null; ) {
        lines.add(new LokiClient.Line(null, text));
        for (length += text.length(); length > size; truncated = true) length -= lines.removeFirst().text().length();
      }
    }
    return new Tail(List.copyOf(lines), truncated);
  }

  private boolean startsBefore(List<LokiClient.Line> lines, Instant since) {
    return parse(lines.subList(0, Math.min(lines.size(), 1000)))
      .stream()
      .map(Line::timestamp)
      .filter(Objects::nonNull)
      .findFirst()
      // 认不出时间时，读再多也没有帮助。
      .map(first -> first.isBefore(since))
      .orElse(true);
  }

  private static Tail tail(Path path, int size) throws IOException {
    try (var file = new RandomAccessFile(path.toFile(), "r")) {
      long start = Math.max(0, file.length() - size);
      file.seek(start);
      byte[] bytes = new byte[(int) (file.length() - start)];
      file.readFully(bytes);
      var lines = new String(bytes, StandardCharsets.UTF_8).lines().map(text -> new LokiClient.Line(null, text)).toList();
      // 从中间截断时，第一行可能不完整。
      return start == 0 || lines.isEmpty() ? new Tail(lines, false) : new Tail(lines.subList(1, lines.size()), true);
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
    return new Result(configured, note, false, null, 0, Map.of(), List.of(), List.of());
  }
}
