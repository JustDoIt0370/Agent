package dev.portfolio.opspilot.live;

import dev.portfolio.opspilot.agent.Embeddings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * 真实服务的排查手册：内置 live-runbooks/*.md，可用 live.runbook-dir 指向团队自己的目录；编号相同时以团队手册为准。
 *
 * <p>检索见 {@link HybridSearch}。
 */
@Component
public class LiveRunbooks {

  /** match 是能直接对应到这本手册的报错片段，例如 Lock wait timeout exceeded；没有固定报错的手册为空。 */
  public record Runbook(String id, String cause, String title, List<String> match, String body) {
    /** 第一段写现象和原因，后面的小节是排查命令和处理步骤。 */
    String symptom() {
      return title + "\n" + body.split("\n## ", 2)[0].strip();
    }

    /** 报错片段在文字中最后出现的位置，没有出现时为 -1。 */
    private int lastMatch(String text) {
      return match.stream().mapToInt(m -> text.lastIndexOf(m.toLowerCase(Locale.ROOT))).max().orElse(-1);
    }
  }

  /** source 说明这本手册是按关键词还是按语义找到的。 */
  public record Hit(String id, String cause, String title, HybridSearch.Source source, String content) {}

  private final List<Runbook> books;
  private final HybridSearch<Runbook> index;

  public LiveRunbooks(LiveSettings settings, Embeddings embeddings) {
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
    this.books = List.copyOf(books.values());
    // 标题重复一次，相当于提高权重。
    index = new HybridSearch<>(
      this.books,
      b -> String.join(" ", b.title(), b.cause(), b.title(), String.join(" ", b.match()), b.body()),
      Runbook::symptom,
      embeddings
    );
  }

  public List<Runbook> all() {
    return books;
  }

  public Optional<Runbook> find(String id) {
    return books
      .stream()
      .filter(b -> b.id().equals(id))
      .findFirst();
  }

  /** 最多返回 3 本，没有相关的手册时返回空列表。 */
  public List<Hit> search(String query) {
    // 规则诊断直接用分类编号查，只需要关键词。
    return search(query, 3, LiveCause.parse(query).isEmpty());
  }

  /** 粘贴的报错能直接对应到手册时，那一本排在最前。semantic 为 false 时只用关键词。 */
  List<Hit> search(String query, int limit, boolean semantic) {
    var found = new LinkedHashMap<Runbook, HybridSearch.Source>();
    matching(query).forEach(b -> found.put(b, HybridSearch.Source.KEYWORD));
    var ranked = semantic ? index.search(query, limit) : index.keywords(query, limit);
    ranked.forEach(h -> found.putIfAbsent(h.item(), h.source()));
    return found
      .entrySet()
      .stream()
      .limit(limit)
      .map(e -> new Hit(e.getKey().id(), e.getKey().cause(), e.getKey().title(), e.getValue(), e.getKey().body()))
      .toList();
  }

  /** 日志里的报错对应的手册。 */
  public Optional<Runbook> forError(LiveCause cause, String error) {
    return matching(error)
      .stream()
      // 应用自身报错时，报错比分类更具体：证书过期的手册属于下游故障，但下游没有接入指标时，只会看到应用报错。
      .filter(b -> cause == LiveCause.APPLICATION_ERROR || b.cause().equals(cause.name()))
      .findFirst();
  }

  /** 报错片段出现在文字里的手册。同时对应几本时，位置靠后的在前：异常链里越靠后，越接近根因。 */
  private List<Runbook> matching(String text) {
    String lower = text.toLowerCase(Locale.ROOT);
    return books
      .stream()
      .filter(b -> b.lastMatch(lower) >= 0)
      .sorted(Comparator.comparingInt((Runbook b) -> b.lastMatch(lower)).reversed())
      .toList();
  }

  /** 同一分类有多本手册时，选与描述最接近的一本。 */
  public Optional<Runbook> forCause(LiveCause cause, String description) {
    var candidates = books.stream().filter(b -> b.cause().equals(cause.name())).toList();
    return new TextSearch<>(candidates, b -> b.title() + " " + b.body())
      .search(description, 1)
      .stream()
      .map(TextSearch.Hit::item)
      .findFirst()
      .or(() -> candidates.stream().findFirst());
  }

  /** 文件开头是 id、cause、title 三行，可以再加一行 match；空行之后是正文。 */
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
    var match = Stream.of(head.getOrDefault("match", "").split(",")).map(String::strip).filter(m -> !m.isEmpty()).toList();
    return new Runbook(id, cause, title, match, parts[1].strip());
  }
}
