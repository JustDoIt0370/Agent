id: LIVE-HTTPPOOL-001
cause: DOWNSTREAM_FAILURE
title: HTTP 客户端的连接池用完，等不到连接
match: ConnectionPoolTimeoutException, ConnectionRequestTimeoutException, Timeout waiting for connection from pool

调用下游时没有发出请求，而是一直在等本地的 HTTP 连接。下游变慢后，连接迟迟不归还，同一个客户端的其他请求也跟着排队；响应没有关闭也会造成同样的结果。

## 排查
1. 核对客户端的连接数上限。Apache HttpClient 默认每个域名只有 5 个连接（4.x 版本是 2 个），并发稍高就不够用。
2. 看下游的耗时是否同时升高：升高说明连接是被慢请求占住的，没有升高再查响应有没有关闭。
3. 核对建立连接、等待响应、从池里取连接这三个超时是否都设置了。

## 处理建议
- 按“每秒请求数 × 平均耗时（秒）”估算需要的连接数，再留一倍余量。
- 不同的下游用不同的客户端，一个变慢不影响其他。
- 响应用 try-with-resources 关闭，或使用会自动关闭的高层客户端。
