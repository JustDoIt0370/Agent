package dev.portfolio.opspilot.runtime;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;

/** Cancellation plus bounded joins; daemon threads are a fallback, not a substitute for cleanup. */
public final class ResourceShutdown {

  private ResourceShutdown() {}

  public static ThreadFactory threads(String prefix) {
    return Thread.ofPlatform()
      .daemon(true)
      .name("opspilot-" + prefix + "-", 0)
      .factory();
  }

  public static void stop(ExecutorService executor) {
    executor.shutdownNow();
    try {
      if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
        LoggerFactory.getLogger(ResourceShutdown.class).warn("Executor did not terminate within shutdown budget");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public static void stop(HttpClient client) {
    if (client == null) return;
    client.shutdownNow();
    try {
      if (!client.awaitTermination(Duration.ofSeconds(3))) {
        LoggerFactory.getLogger(ResourceShutdown.class).warn("HTTP client did not terminate within shutdown budget");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
