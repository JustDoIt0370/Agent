id: LIVE-LEAK-001
cause: POOL_EXHAUSTION
title: 连接泄漏：借出的连接没有归还
match: Connection leak detection triggered, Apparent connection leak detected

活跃连接只增不减，请求量不高也会把连接池占满，重启后恢复，过一段时间又出现。常见原因是手工获取连接后，在异常分支里没有关闭，流式查询没有读完就返回，或事务卡在外部调用上。

## 排查
1. 看“长时间没有归还的连接”是否接近连接池上限，并随时间上涨。
2. 临时设置 spring.datasource.hikari.leak-detection-threshold=20000，超过 20 秒没有归还时，日志会打印借出连接的代码位置。
3. 对照这些位置，检查 getConnection、流式查询和手工管理的事务。

## 处理建议
- 获取连接一律用 try-with-resources，或者交给 @Transactional 管理。
- 调大连接池只能推迟发作，不能解决泄漏。
- 重启可以临时恢复，重启前先用 jstack 保存现场。
