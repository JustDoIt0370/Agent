id: LIVE-DBDOWN-001
cause: DATABASE_UNREACHABLE
title: 数据库连不上，连接池建不起连接

连接池里一个连接都没有，请求全部在等待后超时。常见原因是数据库停止或主备切换、网络不通、账号密码变更，或数据库的连接数已满。

## 排查
1. 看日志里最后一个 Caused by：Connection refused 是端口不通，Access denied 是账号问题，Too many connections 是数据库连接数已满。
2. 在应用所在机器上用 telnet 或 nc 测试数据库端口。
3. 联系 DBA 核对同一时段是否有重启、主备切换或网络变更。

## 处理建议
- 数据库恢复后连接池会自动重连，通常不需要重启应用。
- 连接数已满时，先找出占用连接最多的服务，不要让所有应用同时重启。
