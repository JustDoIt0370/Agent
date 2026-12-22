id: LIVE-POOL-001
cause: POOL_EXHAUSTION
title: 数据库连接池耗尽

线程在等待连接或获取连接超时，但单次占用时间正常。常见原因是连接泄漏、池容量过小，或突发流量。

## 排查
1. 查看日志中的 Connection is not available, request timed out。
2. 活跃连接长期等于上限且请求量不高时，怀疑连接泄漏，可临时开启 Hikari leakDetectionThreshold。
3. 对比请求速率，判断是否为突发流量。

## 处理建议
- 泄漏需要修复代码，确保连接用 try-with-resources 或由框架事务归还。
- 确认数据库还有余量后，再评估调整 maximum-pool-size。
