# 测试 JVM 退出阻塞

上次 Surefire 留下的线程转储显示，主线程在等待 JVM 关闭钩子，
`SpringApplicationShutdownHook` 停在以下调用链：

```text
HttpClientImpl.awaitTermination
HttpClient.close
CheckoutWorkload.close
LabService.close
```

直接原因是 `HttpClient.close()` 等待尚未终止的 HTTP 交换，而非仅有闲置非守护线程。
原有清理已经调用 `HttpServer.stop(0)` 和 `partnerWorkers.shutdownNow()`，
但在 HTTP client 等待处无法继续完成整个 Spring 容器的销毁。

修复先停止请求生产线程，再取消 HTTP client 的在途请求，有界等待终止，
停止库存 HttpServer、等待库存线程池，最后关闭连接池。
OpsService、AgentEngine 和 ModelConnection 的线程池也执行取消与有界等待。
线程有明确名称并设为守护线程作为兜底；超时会记录警告，不以守护线程替代资源清理。
Spring AI 与 Prometheus 持有的 HTTP client 同样纳入所属 Bean 的销毁流程。

`LifecycleTest` 在下游超时请求运行期间关闭 Spring 容器，检查关闭期限及库存/请求线程和
HTTP dispatcher 是否退出。Maven 验收还需确认整个测试进程不再被 Surefire 强制终止。
