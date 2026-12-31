id: LIVE-BIGQUERY-001
cause: JVM_MEMORY_PRESSURE
title: 一次查出太多数据，把堆占满
match: Java heap space, GC overhead limit exceeded

平时内存平稳，某个时刻突然上涨，伴随长时间 GC 停顿，严重时报 Java heap space。常见原因是不带条件或不分页的查询、导出大文件，或接口允许客户端传很大的每页条数。

## 排查
1. 看堆占用的趋势：突然升高，过后又降下来，更像大对象；持续上涨才像泄漏。
2. 有堆转储时，看最大的对象是不是一个很长的 ArrayList 或 byte[]，再看引用它的线程正在执行哪个接口。没有转储时，加上 -XX:+HeapDumpOnOutOfMemoryError，等下一次。
3. 在访问日志里找同一时刻耗时最长、响应最大的请求。

## 处理建议
- 限制每页条数和导出范围，由服务端校验。
- 导出改成分批读取、边读边写，或放到后台任务里生成文件。
- 查询条件为空时直接拒绝，不要查全表。
