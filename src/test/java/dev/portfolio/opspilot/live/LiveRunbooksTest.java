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
    var books = new LiveRunbooks(LiveFixture.settings(), LiveFixture.keywordsOnly());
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
  void errorTextLeadsDirectlyToItsRunbook() {
    var books = new LiveRunbooks(LiveFixture.settings(), LiveFixture.keywordsOnly());
    String chain = "java.lang.IllegalStateException: 下单失败 ⏎ Caused by: java.net.UnknownHostException: inventory.internal";
    // 异常链里最后的才是根因。
    assertThat(books.search(chain)).extracting(LiveRunbooks.Hit::id).startsWith("LIVE-DNS-001", "LIVE-APP-001");
    // 下游没有接入指标时只能看到应用报错，报错比分类更具体。
    assertThat(books.forError(LiveCause.APPLICATION_ERROR, chain).orElseThrow().id()).isEqualTo("LIVE-DNS-001");
    // 信号已经指向数据库时，不会因为顺带的报错换成别的分类。
    assertThat(books.forError(LiveCause.SLOW_DATABASE, chain)).isEmpty();
    assertThat(books.forError(LiveCause.SLOW_DATABASE, "lock wait timeout exceeded").orElseThrow().id()).isEqualTo("LIVE-LOCKWAIT-001");
  }

  @Test
  void teamRunbookOverridesBuiltinAndBadFilesFailFast() throws Exception {
    Files.writeString(dir.resolve("db.md"), "id: LIVE-DB-001\ncause: SLOW_DATABASE\ntitle: 团队数据库手册\n\n先联系值班 DBA。");
    var settings = new LiveSettings(List.of(), dir.toString(), "", "", null, null, "", "", null);
    var books = new LiveRunbooks(settings, LiveFixture.keywordsOnly());
    assertThat(books.find("LIVE-DB-001").orElseThrow().title()).isEqualTo("团队数据库手册");
    assertThat(books.all()).hasSameSizeAs(new LiveRunbooks(LiveFixture.settings(), LiveFixture.keywordsOnly()).all());
    // 同一分类有多本时，选与描述最接近的一本。
    Files.writeString(dir.resolve("lock.md"), "id: TEAM-LOCK\ncause: SLOW_DATABASE\ntitle: 死锁和行锁冲突\n\n查看锁等待图。");
    assertThat(new LiveRunbooks(settings, LiveFixture.keywordsOnly()).forCause(LiveCause.SLOW_DATABASE, "大量行锁冲突").orElseThrow().id()).isEqualTo("TEAM-LOCK");
    Files.writeString(dir.resolve("bad.md"), "没有头信息");
    assertThatThrownBy(() -> new LiveRunbooks(settings, LiveFixture.keywordsOnly())).hasMessageContaining("bad.md");
  }
}
