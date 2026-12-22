id: LIVE-HTTP-001
cause: DOWNSTREAM_FAILURE
title: 下游接口变慢或失败

本服务调用外部 HTTP 接口的耗时或失败比例升高，自身数据库与 JVM 正常。

## 排查
1. 按 uri、client_name 标签拆分 http_client_requests，确定是哪个下游。
2. 查看日志中的超时、连接被拒绝和 5xx 响应。
3. 联系下游负责人核对同一时段的状态。

## 处理建议
- 确认设置了合理的连接与读取超时，避免线程被长期占用。
- 可降级的功能启用降级或熔断；只对幂等请求做有限重试。
