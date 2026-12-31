id: LIVE-RESET-001
cause: APPLICATION_ERROR
title: 连接被重置，或对方提前断开
match: Connection reset, Broken pipe, ClientAbortException, Connection prematurely closed

偶尔出现 Connection reset 或 Broken pipe，重试就能成功。两种情况要分开：写响应时断开，是调用方等不及先走了；调用下游时断开，多半是复用了一条对方已经关闭的空闲连接。

## 排查
1. 看堆栈是在返回响应，还是在请求下游。
2. 返回响应时断开，去查这个接口为什么慢，调用方的超时是多少。
3. 请求下游时断开，对比双方的空闲超时：客户端保留连接的时间比服务端或负载均衡更长时，就会用到已经关闭的连接。

## 处理建议
- 客户端的空闲时间设得比服务端短，例如服务端 60 秒、客户端 30 秒。
- 幂等的请求允许重试一次。
- 调用方主动断开不算服务故障，不要计入错误率告警。
