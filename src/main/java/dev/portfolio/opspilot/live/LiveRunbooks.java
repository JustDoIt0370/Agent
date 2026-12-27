package dev.portfolio.opspilot.live;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * 真实服务的排查手册：内置 live-runbooks/*.md，可用 live.runbook-dir 指向团队自己的目录；编号相同时以团队手册为准。
 *
 * <p>检索见 {@link TextSearch}。
 */
@Component
public class LiveRunbooks {

  public record Runbook(String id, String cause, String title, String body) {}

  public record Hit(String id, String cause, String title, double score, String content) {}

  private final List<Runbook> books;
  private final TextSearch<Runbook> index;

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
    this.books = List.copyOf(books.values());
    // 标题与分类重复一次，相当于提高权重。
    index = new TextSearch<>(this.books, b -> b.title() + " " + b.cause() + " " + b.title() + " " + b.body());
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

  /** 最多返回 3 本；没有任何词命中时返回空列表。 */
  public List<Hit> search(String query) {
    return index
      .search(query, 3)
      .stream()
      .map(h -> new Hit(h.item().id(), h.item().cause(), h.item().title(), h.score(), h.item().body()))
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
