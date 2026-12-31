id: LIVE-REDIS-001
cause: APPLICATION_ERROR
title: Redis 响应超时或连不上
match: RedisCommandTimeoutException, RedisConnectionFailureException, RedisConnectionException, JedisConnectionException

访问 Redis 超时或连接失败，依赖缓存的接口报错或变慢，数据库和下游都正常。Redis 用一个线程执行命令，一条慢命令会让后面的请求全部排队。常见原因是大 key、KEYS 或 HGETALL 这类命令、内存用满，或主从切换。

## 排查
1. 在 Redis 上执行 SLOWLOG GET 20，看最近的慢命令和它访问的 key。
2. 用 redis-cli --bigkeys 找出特别大的 key；执行时会增加负载，尽量在从库上做。
3. 看 INFO：used_memory 是否接近 maxmemory，connected_clients 是否突然增多，latest_fork_usec 是否很大。
4. 只有个别应用实例超时时，先查这台机器的网络和 GC 停顿，问题可能不在 Redis。

## 处理建议
- 客户端设置几百毫秒的超时；允许没有缓存的接口可以降级为直接查库，但要限流，避免压垮数据库。
- 大 key 拆小，删除时用 UNLINK；KEYS 换成 SCAN。
- 主从切换期间的短暂报错会自己恢复，确认客户端支持自动重连。
