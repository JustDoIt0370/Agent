package demo;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

/**
 * 被诊断的示例订单服务：查数据库，再调用库存接口。自带压测流量，可通过 /fault 注入故障。
 *
 * <p>它与 OpsPilot 没有代码依赖，只通过标准的 /actuator/prometheus 和日志文件暴露状态，和真实业务服务一样。
 */
@SpringBootApplication
@EnableScheduling
@RestController
public class OrderService {

  private static final Logger log = LoggerFactory.getLogger(OrderService.class);

  /** queryMs：查询时占用连接的时间；stockMs：库存接口耗时；stockStatus：库存接口状态码。 */
  public record Fault(int queryMs, int stockMs, int stockStatus) {}

  private final JdbcTemplate jdbc;
  private final RestClient http;
  private final RestClient self;
  private final ExecutorService load = Executors.newFixedThreadPool(12);
  private volatile Fault fault = new Fault(0, 0, 200);

  public OrderService(JdbcTemplate jdbc, RestClient.Builder builder) {
    this.jdbc = jdbc;
    var timeouts = ClientHttpRequestFactorySettings.defaults()
      .withConnectTimeout(Duration.ofMillis(500))
      .withReadTimeout(Duration.ofMillis(800));
    this.http = builder.baseUrl("http://127.0.0.1:8090").requestFactory(ClientHttpRequestFactoryBuilder.jdk().build(timeouts)).build();
    // 压测客户端不参与指标统计，否则会混入“下游调用”。
    this.self = RestClient.create("http://127.0.0.1:8090");
    jdbc.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT)");
    jdbc.execute("INSERT INTO orders SELECT X, 100 FROM SYSTEM_RANGE(1, 100)");
    jdbc.execute("CREATE ALIAS PAUSE FOR 'demo.OrderService.pause'");
  }

  public static void main(String[] args) {
    SpringApplication.run(OrderService.class, args);
  }

  @GetMapping("/orders/{id}")
  public Map<String, Object> order(@PathVariable int id) {
    int delay = fault.queryMs();
    Integer amount = delay > 0
      ? jdbc.queryForObject("SELECT amount FROM orders WHERE id = ? AND PAUSE(?) = 0", Integer.class, id, delay)
      : jdbc.queryForObject("SELECT amount FROM orders WHERE id = ?", Integer.class, id);
    http.get().uri("/stock/{id}", id).retrieve().toBodilessEntity();
    return Map.of("id", id, "amount", amount);
  }

  @GetMapping("/stock/{id}")
  public ResponseEntity<Void> stock(@PathVariable int id) {
    pause(fault.stockMs());
    return ResponseEntity.status(fault.stockStatus()).build();
  }

  @PostMapping("/fault")
  public Fault inject(@RequestBody Fault next) {
    log.info("Fault switched to {}", next);
    fault = next;
    return next;
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String, String>> failed(Exception e) {
    log.error("Order request failed: {}", e.getMessage());
    return ResponseEntity.internalServerError().body(Map.of("error", "failed"));
  }

  @Scheduled(fixedRate = 100)
  void traffic() {
    int id = (int) (System.nanoTime() % 100) + 1;
    load.submit(() -> self.get().uri("/orders/{id}", id).retrieve().onStatus(s -> true, (q, r) -> {}).toBodilessEntity());
  }

  /** 供 H2 调用，模拟慢查询。 */
  public static int pause(int millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return 0;
  }
}
