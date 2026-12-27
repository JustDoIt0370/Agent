package dev.portfolio.opspilot.workflow;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InvestigationDirectory {

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Conclusion(String causeCode) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Entry(
    String id,
    Instant createdAt,
    String windowId,
    String question,
    String mode,
    String status,
    Conclusion diagnosis
  ) {}

  private final DocumentStore store;
  private long revision = -1;
  private List<Entry> entries = List.of();

  public InvestigationDirectory(DocumentStore store) {
    this.store = store;
  }

  @GetMapping(value = "/api/investigations", params = "view=summary")
  public synchronized List<Entry> recent() {
    long current = store.runRevision();
    if (current != revision) {
      entries = List.copyOf(store.list("run", Entry.class));
      revision = current;
    }
    return entries;
  }
}
