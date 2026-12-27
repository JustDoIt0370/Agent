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
    // 模型常用英文关键词，下划线连接的分类名也要能匹配。
    assertThat(books.search("database slow query").getFirst().cause()).isEqualTo("SLOW_DATABASE");
    assertThat(books.search("今天天气")).isEmpty();
    assertThat(books.search("数据库连接被拒绝 Connection refused").getFirst().cause()).isEqualTo("DATABASE_UNREACHABLE");
    assertThat(books.search("空指针 NullPointerException").getFirst().cause()).isEqualTo("APPLICATION_ERROR");
    // 规则诊断直接用分类名检索，必须能命中同类手册。
    for (var cause : LiveCause.values()) {
      if (!cause.signals().isEmpty()) assertThat(books.search(cause.name()).getFirst().cause()).isEqualTo(cause.name());
    }
  }

  @Test
  void teamRunbookOverridesBuiltinAndBadFilesFailFast() throws Exception {
    Files.writeString(dir.resolve("db.md"), "id: LIVE-DB-001\ncause: SLOW_DATABASE\ntitle: 团队数据库手册\n\n先联系值班 DBA。");
    var settings = new LiveSettings(List.of(), dir.toString(), "", "", null, null, "", "", null);
    var books = new LiveRunbooks(settings);
    assertThat(books.find("LIVE-DB-001").orElseThrow().title()).isEqualTo("团队数据库手册");
    assertThat(books.all()).hasSize(8);
    // 同一分类有多本时，选与描述最接近的一本。
    Files.writeString(dir.resolve("lock.md"), "id: TEAM-LOCK\ncause: SLOW_DATABASE\ntitle: 死锁和行锁冲突\n\n查看锁等待图。");
    assertThat(new LiveRunbooks(settings).forCause(LiveCause.SLOW_DATABASE, "大量行锁冲突").orElseThrow().id()).isEqualTo("TEAM-LOCK");
    Files.writeString(dir.resolve("bad.md"), "没有头信息");
    assertThatThrownBy(() -> new LiveRunbooks(settings)).hasMessageContaining("bad.md");
  }
}
