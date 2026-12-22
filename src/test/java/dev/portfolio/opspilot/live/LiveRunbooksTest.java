package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LiveRunbooksTest {

  @TempDir
  Path dir;

  @Test
  void ranksChineseAndEnglishQueries() {
    var books = new LiveRunbooks(LiveFixture.settings());
    assertThat(books.search("慢查询 锁等待").getFirst().cause()).isEqualTo("SLOW_DATABASE");
    assertThat(books.search("下游接口超时").getFirst().cause()).isEqualTo("DOWNSTREAM_FAILURE");
    assertThat(books.search("内存泄漏 heap_dump").getFirst().cause()).isEqualTo("JVM_MEMORY_PRESSURE");
    assertThat(books.search("今天天气")).isEmpty();
    // 规则诊断直接用分类名检索，必须能命中同类手册。
    for (var cause : LiveCause.values()) {
      if (!cause.signals().isEmpty()) assertThat(books.search(cause.name()).getFirst().cause()).isEqualTo(cause.name());
    }
  }

  @Test
  void teamRunbookOverridesBuiltinAndBadFilesFailFast() throws Exception {
    Files.writeString(dir.resolve("db.md"), "id: LIVE-DB-001\ncause: SLOW_DATABASE\ntitle: 团队数据库手册\n\n先联系值班 DBA。");
    var settings = new LiveSettings(List.of(), dir.toString(), "", "", null);
    var books = new LiveRunbooks(settings);
    assertThat(books.find("LIVE-DB-001").orElseThrow().title()).isEqualTo("团队数据库手册");
    assertThat(books.all()).hasSize(5);
    Files.writeString(dir.resolve("bad.md"), "没有头信息");
    assertThatThrownBy(() -> new LiveRunbooks(settings)).hasMessageContaining("bad.md");
  }
}
