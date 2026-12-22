package dev.portfolio.opspilot.workflow;

import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.lab.LabService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.nio.charset.StandardCharsets;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/investigations")
public class FollowupController {

  public record Request(@NotNull UUID requestId, @NotNull UUID windowId) {}

  private final OpsService ops;
  private final LabService lab;

  public FollowupController(OpsService ops, LabService lab) {
    this.ops = ops;
    this.lab = lab;
  }

  @PostMapping("/{id}/followups")
  public Investigation followup(@PathVariable String id, @Valid @RequestBody Request request) {
    // Window changes and investigation submission share the same workbench lock.
    synchronized (ops) {
      var source = ops.investigation(id);
      if (!Set.of("COMPLETED", "FAILED").contains(source.status())) throw new IllegalStateException("请先等待来源调查结束");
      if (source.windowId().startsWith("live:")) throw new IllegalStateException("真实服务的调查请在“服务值班”页面重新发起");
      String key = "opspilot:followup:" + id + ":" + request.windowId() + ":" + request.requestId();
      String child = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
      try {
        return ops.investigation(child);
      } catch (NoSuchElementException firstSubmission) {
        lab.requireWindow(request.windowId().toString());
        return ops.investigate("BASELINE", source.question(), child, source.id());
      }
    }
  }
}
