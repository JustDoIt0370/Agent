package dev.portfolio.opspilot.workflow;

import java.time.Instant;
import java.util.NoSuchElementException;
import org.springframework.stereotype.Service;

@Service
public class HandoffNotes {

  public record Note(int version, String text, Instant updatedAt) {}

  private final DocumentStore store;

  public HandoffNotes(DocumentStore store) {
    this.store = store;
  }

  public Note read(String runId) {
    try {
      return store.get("handoff", runId, Note.class);
    } catch (NoSuchElementException missing) {
      return new Note(0, "", null);
    }
  }

  // A local workspace uses one application process. Serialize the version check with its H2 write.
  public synchronized Note save(String runId, int baseVersion, String text) {
    var current = read(runId);
    if (baseVersion != current.version()) {
      throw new IllegalStateException("交接记录已有新版本，请核对最新记录后再保存");
    }
    var updated = new Note(baseVersion + 1, text.strip(), Instant.now());
    store.save("handoff", runId, updated);
    return updated;
  }
}
