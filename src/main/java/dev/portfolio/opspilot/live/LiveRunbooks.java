package dev.portfolio.opspilot.live;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * 真实服务的排查手册：内置 live-runbooks/*.md，可用 live.runbook-dir 指向团队自己的目录；编号相同时以团队手册为准。
 *
 * <p>检索使用 BM25。英文按单词、中文按相邻两字切分，不依赖分词库，也不调用 embedding 服务。
 */
@Component
public class LiveRunbooks {

  public record Runbook(String id, String cause, String title, String body) {}

  public record Hit(String id, String cause, String title, double score, String content) {}

  private record Indexed(Runbook book, Map<String, Integer> terms, int length) {}

  private static final double K1 = 1.2;
  private static final double B = 0.75;
  private static final Pattern WORD = Pattern.compile("[a-z0-9_]+|[\\u4e00-\\u9fff]+");

  private final List<Indexed> index;
  private final double averageLength;

  public LiveRunbooks(LiveSettings settings) {
    var books = new TreeMap<String, Runbook>();
    try {
      for (var file : new PathMatchingResourcePatternResolver().getResources("classpath:live-runbooks/*.md")) {
        var book = parse(file.getFilename(), file.getContentAsString(StandardCharsets.UTF_8));
        books.put(book.id(), book);
      }
      if (!settings.runbookDir().isEmpty()) {
        try (var files = Files.newDirectoryStream(Path.of(settings.runbookDir()), "*.md")) {
          for (var file : files) {
            var book = parse(file.getFileName().toString(), Files.readString(file));
            books.put(book.id(), book);
          }
        }
      }
    } catch (IOException e) {
      throw new IllegalArgumentException("无法读取排查手册目录，请检查 live.runbook-dir", e);
    }
    index = books.values().stream().map(LiveRunbooks::index).toList();
    averageLength = index.stream().mapToInt(Indexed::length).average().orElse(1);
  }

  public List<Runbook> all() {
    return index.stream().map(Indexed::book).toList();
  }

  public Optional<Runbook> find(String id) {
    return all()
      .stream()
      .filter(b -> b.id().equals(id))
      .findFirst();
  }

  /** 最多返回 3 本；没有任何词命中时返回空列表，不用无关手册凑数。 */
  public List<Hit> search(String query) {
    var terms = new LinkedHashSet<>(tokens(query));
    return index
      .stream()
      .map(d -> new Hit(d.book().id(), d.book().cause(), d.book().title(), score(d, terms), d.book().body()))
      .filter(h -> h.score() > 0)
      .sorted(Comparator.comparingDouble(Hit::score).reversed())
      .limit(3)
      .toList();
  }

  private double score(Indexed doc, Set<String> query) {
    double total = 0;
    for (String term : query) {
      int frequency = doc.terms().getOrDefault(term, 0);
      if (frequency == 0) continue;
      long containing = index.stream().filter(d -> d.terms().containsKey(term)).count();
      double idf = Math.log(1 + (index.size() - containing + 0.5) / (containing + 0.5));
      total += (idf * frequency * (K1 + 1)) / (frequency + K1 * (1 - B + (B * doc.length()) / averageLength));
    }
    return Math.round(total * 1000) / 1000.0;
  }

  private static Indexed index(Runbook book) {
    var terms = new HashMap<String, Integer>();
    // 标题与分类重复一次，相当于提高权重。
    var tokens = tokens(book.title() + " " + book.cause() + " " + book.title() + " " + book.body());
    tokens.forEach(t -> terms.merge(t, 1, Integer::sum));
    return new Indexed(book, terms, tokens.size());
  }

  static List<String> tokens(String text) {
    var result = new ArrayList<String>();
    var matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
    while (matcher.find()) {
      String word = matcher.group();
      if (word.charAt(0) < 0x4e00 || word.length() == 1) result.add(word);
      else for (int i = 0; i + 1 < word.length(); i++) result.add(word.substring(i, i + 2));
    }
    return result;
  }

  /** 文件以三行头信息开始：id、cause、title；空行之后是正文。 */
  static Runbook parse(String name, String text) {
    var parts = text.replace("\r\n", "\n").split("\n\n", 2);
    var head = new HashMap<String, String>();
    for (String line : parts[0].split("\n")) {
      int colon = line.indexOf(':');
      if (colon > 0) head.put(line.substring(0, colon).strip(), line.substring(colon + 1).strip());
    }
    String id = head.getOrDefault("id", "");
    String cause = head.getOrDefault("cause", "");
    String title = head.getOrDefault("title", "");
    if (
      !id.matches("[A-Z0-9][A-Z0-9-]{1,63}") ||
      LiveCause.parse(cause).isEmpty() ||
      title.isBlank() ||
      parts.length < 2 ||
      parts[1].isBlank() ||
      text.length() > 20000
    ) throw new IllegalArgumentException("手册格式无效：" + name + "，需要 id、cause、title 三行头信息、空行和正文");
    return new Runbook(id, cause, title, parts[1].strip());
  }
}
