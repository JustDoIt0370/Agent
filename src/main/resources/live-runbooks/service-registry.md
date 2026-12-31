id: LIVE-REGISTRY-001
cause: DOWNSTREAM_FAILURE
title: 注册中心里没有可用的下游实例
match: No instances available for, Load balancer does not contain an instance, No provider available

调用下游时报“没有可用实例”，而下游的进程明明在运行。两边没有在注册中心里对上：命名空间、分组或版本不一致，下游的心跳超时被摘除，或者正在发布，实例全部下线。

## 排查
1. 在 Nacos、Eureka 等控制台里查看下游的健康实例数，以及它注册的命名空间和分组。
2. 对照本服务的配置，服务名的大小写和横线也要一致。
3. 实例时有时无时，检查下游有没有长时间 GC 停顿或网络抖动，导致心跳中断。

## 处理建议
- 配置不一致时改正后重启调用方。
- 发布时分批进行，始终保留健康的实例。
- 客户端保留上一次拿到的实例列表，注册中心短暂不可用时还能继续调用。
