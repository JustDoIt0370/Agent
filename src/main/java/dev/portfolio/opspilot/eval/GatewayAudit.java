package dev.portfolio.opspilot.eval;

import dev.portfolio.opspilot.agent.*;
import java.util.*;
import org.springframework.ai.chat.messages.Message;

/** Observes actual gateway attempts, including failures and requests rejected by ToolExecutor. */
public final class GatewayAudit implements ModelGateway {

  public record Call(String name, String arguments) {}

  public record Round(
    int number,
    List<String> observedEvidenceIds,
    boolean returned,
    Integer inputTokens,
    Integer outputTokens,
    List<Call> calls
  ) {}

  private final ModelGateway delegate;
  private final List<Round> rounds = new ArrayList<>();

  public GatewayAudit(ModelGateway delegate) {
    this.delegate = delegate;
  }

  @Override
  public Turn next(List<Message> messages, List<Investigation.Evidence> evidence) {
    int index;
    var observed = evidence.stream().map(Investigation.Evidence::id).toList();
    synchronized (rounds) {
      index = rounds.size();
      rounds.add(new Round(index + 1, observed, false, null, null, List.of()));
    }
    Turn turn = delegate.next(messages, evidence);
    var calls = turn
      .message()
      .getToolCalls()
      .stream()
      .map(c -> new Call(c.name(), c.arguments()))
      .toList();
    synchronized (rounds) {
      rounds.set(
        index,
        new Round(
          index + 1,
          observed,
          true,
          turn.usageKnown() ? turn.inputTokens() : null,
          turn.usageKnown() ? turn.outputTokens() : null,
          calls
        )
      );
    }
    return turn;
  }

  public List<Round> snapshot() {
    synchronized (rounds) {
      return List.copyOf(rounds);
    }
  }
}
