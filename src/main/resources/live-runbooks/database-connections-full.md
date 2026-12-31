id: LIVE-DBCONN-001
cause: DATABASE_UNREACHABLE
title: 数据库连接数已满，新连接被拒绝
match: Too many connections, remaining connection slots are reserved

数据库本身正常，但连接数达到了上限，新的连接建不起来。各个应用的实例数乘以连接池大小，加起来超过了数据库的 max_connections，往往发生在扩容、发布，或某个服务的连接没有释放之后。

## 排查
1. 查看 max_connections 和 Threads_connected，确认已经用满。
2. 按来源机器和账号统计 SHOW PROCESSLIST，找出占用最多的服务。
3. 大量连接处于 Sleep 状态时，检查这个服务的连接池上限和空闲回收设置。

## 处理建议
- 先让占用最多的服务减少实例或调小连接池。不要让所有应用同时重启，重启时集中建连会再次打满。
- 按“所有服务的实例数 × 连接池上限”核算总数，留出余量。
- 发布时新旧实例会同时存在，核算时要算两份。
