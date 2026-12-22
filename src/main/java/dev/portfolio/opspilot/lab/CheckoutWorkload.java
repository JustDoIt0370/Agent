package dev.portfolio.opspilot.lab;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.*;
import dev.portfolio.opspilot.lab.LabService.Span;
import dev.portfolio.opspilot.lab.LabService.Trace;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

/** Real JDBC checkout requests and their loopback-only HTTP dependency. */
final class CheckoutWorkload implements AutoCloseable {

  private final HikariDataSource pool;
  private final AtomicInteger orderSequence = new AtomicInteger();
  private final ExecutorService partnerWorkers = new ThreadPoolExecutor(
    8,
    8,
    0L,
    TimeUnit.SECONDS,
    new ArrayBlockingQueue<>(32),
    ResourceShutdown.threads("inventory"),
    new ThreadPoolExecutor.AbortPolicy()
  );
  private final HttpServer partner;
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
  private final URI partnerUri;

  CheckoutWorkload(IntSupplier partnerDelay, IntSupplier partnerStatus) throws Exception {
    var config = new HikariConfig();
    config.setJdbcUrl("jdbc:h2:mem:checkout_" + UUID.randomUUID());
    config.setUsername("sa");
    config.setPassword("");
    config.setMaximumPoolSize(4);
    config.setMinimumIdle(4);
    config.setConnectionTimeout(600);
    config.setPoolName("checkout-lab");
    pool = new HikariDataSource(config);
    try (var connection = pool.getConnection(); var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount DECIMAL(12,2))");
      statement.execute("INSERT INTO orders SELECT X, 129.00 FROM SYSTEM_RANGE(1, 32)");
      statement.execute("CREATE ALIAS LAB_DELAY FOR 'dev.portfolio.opspilot.lab.LabDelay.pause'");
    }
    partner = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
    partner.setExecutor(partnerWorkers);
    partner.createContext("/inventory", exchange -> {
      try {
        Thread.sleep(partnerDelay.getAsInt() > 0 ? partnerDelay.getAsInt() : 12);
        byte[] body = "{\"available\":true}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(partnerStatus.getAsInt(), body.length);
        exchange.getResponseBody().write(body);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (java.io.IOException ignored) {
        /* Client timeout intentionally closes the socket. */
      } finally {
        exchange.close();
      }
    });
    partner.start();
    partnerUri = URI.create("http://127.0.0.1:" + partner.getAddress().getPort() + "/inventory");
  }

  HikariDataSource pool() {
    return pool;
  }

  Trace request(IntSupplier sqlDelay) {
    Instant started = Instant.now();
    long start = System.nanoTime(),
      stage = start;
    List<Span> spans = new ArrayList<>();
    String outcome = "OK";
    boolean acquired = false;
    try {
      try (Connection connection = pool.getConnection()) {
        acquired = true;
        spans.add(new Span("pool.acquire", elapsed(stage), "OK"));
        stage = System.nanoTime();
        int delay = sqlDelay.getAsInt();
        if (delay > 0) {
          try (var statement = connection.prepareStatement("CALL LAB_DELAY(?)")) {
            statement.setInt(1, delay);
            statement.execute();
          }
        }
        try (var statement = connection.prepareStatement("SELECT amount FROM orders WHERE id = ?")) {
          statement.setInt(1, Math.floorMod(orderSequence.getAndIncrement(), 32) + 1);
          try (var rows = statement.executeQuery()) {
            if (!rows.next()) throw new SQLException("fixture missing");
          }
        }
        spans.add(new Span("jdbc.query", elapsed(stage), "OK"));
      }
      stage = System.nanoTime();
      var response = client.send(
        HttpRequest.newBuilder(partnerUri).timeout(Duration.ofMillis(300)).GET().build(),
        HttpResponse.BodyHandlers.discarding()
      );
      if (response.statusCode() != 200) throw new java.io.IOException("partner status");
      spans.add(new Span("http.inventory", elapsed(stage), "OK"));
    } catch (SQLException e) {
      outcome = acquired ? "SQL_ERROR" : "POOL_ACQUIRE_TIMEOUT";
      spans.add(new Span(acquired ? "jdbc.query" : "pool.acquire", elapsed(stage), outcome));
    } catch (HttpTimeoutException e) {
      outcome = "DOWNSTREAM_TIMEOUT";
      spans.add(new Span("http.inventory", elapsed(stage), outcome));
    } catch (java.io.IOException e) {
      outcome = "DOWNSTREAM_ERROR";
      spans.add(new Span("http.inventory", elapsed(stage), outcome));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (RuntimeException e) {
      outcome = "INTERNAL_ERROR";
    }
    return new Trace(
      UUID.randomUUID().toString().substring(0, 12),
      started,
      elapsed(start),
      outcome,
      List.copyOf(spans)
    );
  }

  private static long elapsed(long start) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
  }

  @Override
  public void close() {
    // Cancel outstanding exchanges before waiting: HttpClient.close() can wait indefinitely.
    ResourceShutdown.stop(client);
    partner.stop(0);
    ResourceShutdown.stop(partnerWorkers);
    pool.close();
  }
}
