package demo;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.h2.tools.Server;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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

  /**
   * 注入的故障，可以同时生效；没有填写的项恢复正常。
   *
   * @param queryMs 查询时占用连接的时间
   * @param stockMs 库存接口耗时
   * @param stockStatus 库存接口状态码
   * @param databaseDown 数据库停止服务
   * @param leakedConnections 借出后没有归还的连接数
   * @param bug 部分订单触发空指针
   * @param busyThreads 一直占用 CPU 的线程数
   * @param retainedMb 一直没有释放的堆内存
   * @param crash 进程立即退出，需要重新启动
   */
  public record Fault(
    int queryMs,
    int stockMs,
    int stockStatus,
    boolean databaseDown,
    int leakedConnections,
    boolean bug,
    int busyThreads,
    int retainedMb,
    boolean crash
  ) {
    static final Fault NONE = new Fault(0, 0, 0, false, 0, false, 0, 0, false);

    public Fault {
      if (stockStatus == 0) stockStatus = 200;
    }
  }

  private final DataSource pool;
  private final JdbcTemplate jdbc;
  private final RestClient http;
  private final RestClient self;
  private final int databasePort;
  private final ExecutorService load = Executors.newFixedThreadPool(12);
  private final Deque<Connection> leaked = new ArrayDeque<>();
  private List<Thread> busy = List.of();
  private List<byte[]> retained = List.of();
  private Server database;
  private volatile Fault fault = Fault.NONE;

  public OrderService(
    DataSource pool,
    JdbcTemplate jdbc,
    RestClient.Builder builder,
    @Value("${server.port}") int port,
    @Value("${demo.database-port}") int databasePort
  ) throws SQLException {
    this.pool = pool;
    this.jdbc = jdbc;
    this.databasePort = databasePort;
    var timeouts = ClientHttpRequestFactorySettings.defaults()
      .withConnectTimeout(Duration.ofMillis(500))
      .withReadTimeout(Duration.ofMillis(800));
    String address = "http://127.0.0.1:" + port;
    this.http = builder.baseUrl(address).requestFactory(ClientHttpRequestFactoryBuilder.jdk().build(timeouts)).build();
    // 压测客户端不参与指标统计，否则会混入“下游调用”。
    this.self = RestClient.create(address);
    this.database = startDatabase();
    jdbc.execute("CREATE TABLE orders (id INT PRIMARY KEY, amount INT)");
    jdbc.execute("INSERT INTO orders SELECT X, 100 FROM SYSTEM_RANGE(1, 100)");
    jdbc.execute("CREATE ALIAS PAUSE FOR 'demo.OrderService.pause'");
  }

  public static void main(String[] args) {
    // 连接断开时 H2 的错误码 Hikari 不认识。每次借出都检查，坏连接才会像 MySQL 那样被剔除。
    System.setProperty("com.zaxxer.hikari.aliveBypassWindowMs", "0");
    SpringApplication.run(OrderService.class, args);
  }

  @GetMapping("/orders/{id}")
  public Map<String, Object> order(@PathVariable int id) {
    int delay = fault.queryMs();
    Integer amount = delay > 0
      ? jdbc.queryForObject("SELECT amount FROM orders WHERE id = ? AND PAUSE(?) = 0", Integer.class, id, delay)
      : jdbc.queryForObject("SELECT amount FROM orders WHERE id = ?", Integer.class, id);
    http.get().uri("/stock/{id}", id).retrieve().toBodilessEntity();
    return Map.of("id", id, "amount", amount - discount(id));
  }

  /** 注入代码缺陷后，部分订单没有优惠记录，拆箱时触发空指针。 */
  private int discount(int id) {
    Integer discount = fault.bug() && id % 4 == 0 ? null : 0;
    return discount;
  }

  @GetMapping("/stock/{id}")
  public ResponseEntity<Void> stock(@PathVariable int id) {
    pause(fault.stockMs());
    return ResponseEntity.status(fault.stockStatus()).build();
  }

  @PostMapping("/fault")
  public synchronized Fault inject(@RequestBody Fault next) throws SQLException {
    if (next.crash()) Runtime.getRuntime().halt(1);
    if (!next.databaseDown() && !database.isRunning(false)) database = startDatabase();
    while (leaked.size() > next.leakedConnections()) leaked.pop().close();
    while (leaked.size() < next.leakedConnections()) leaked.push(pool.getConnection());
    busy.forEach(Thread::interrupt);
    busy = IntStream.range(0, next.busyThreads()).mapToObj(i -> Thread.ofPlatform().daemon().name("busy-" + i).start(OrderService::spin)).toList();
    // 用小数组占内存：超过堆区域一半的大对象会额外浪费空间，占用量不好控制。
    retained = Stream.generate(() -> new byte[100 * 1024]).limit(next.retainedMb() * 10L).toList();
    if (next.databaseDown()) database.stop();
    fault = next;
    return next;
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String, String>> failed(Exception e) {
    log.error("Order request failed", e);
    return ResponseEntity.internalServerError().body(Map.of("error", "failed"));
  }

  @Scheduled(fixedRate = 100)
  void traffic() {
    int id = (int) (System.nanoTime() % 100) + 1;
    load.submit(() -> self.get().uri("/orders/{id}", id).retrieve().onStatus(s -> true, (q, r) -> {}).toBodilessEntity());
  }

  /** 数据库单独监听一个端口，停掉它就能模拟数据库连不上；数据留在内存里，恢复后可以继续使用。 */
  private Server startDatabase() throws SQLException {
    System.setProperty("h2.bindAddress", "127.0.0.1");
    return Server.createTcpServer("-tcpPort", String.valueOf(databasePort), "-ifNotExists").start();
  }

  private static void spin() {
    while (!Thread.currentThread().isInterrupted()) Thread.onSpinWait();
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
