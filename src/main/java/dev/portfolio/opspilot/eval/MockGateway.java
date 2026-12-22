package dev.portfolio.opspilot.eval;

import dev.portfolio.opspilot.agent.*;
import java.util.*;
import org.springframework.ai.chat.messages.Message;

/** Scripted protocol fixture; never registered as the production model bean. */
public final class MockGateway implements ModelGateway {

  @FunctionalInterface
  public interface Step {
    Turn respond(List<Message> messages, List<Investigation.Evidence> evidence);
  }

  private final Deque<Step> script;

  public MockGateway(List<Step> script) {
    this.script = new ArrayDeque<>(script);
  }

  @Override
  public synchronized Turn next(List<Message> messages, List<Investigation.Evidence> evidence) {
    if (script.isEmpty()) throw new IllegalStateException("MockGateway script exhausted");
    return script.removeFirst().respond(List.copyOf(messages), List.copyOf(evidence));
  }
}
