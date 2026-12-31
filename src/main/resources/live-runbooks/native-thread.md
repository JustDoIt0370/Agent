id: LIVE-THREADS-001
cause: APPLICATION_ERROR
title: 线程太多，创建不出新线程
match: unable to create native thread, unable to create new native thread

报 OutOfMemoryError: unable to create native thread，但堆内存是够的。进程的线程数达到了系统或容器的上限，常见原因是每次请求都新建线程池却没有关闭，或使用了不限数量的缓存线程池。

## 排查
1. 看 jvm_threads_live_threads 的趋势，是否一直上涨。
2. 执行 jstack <pid>，按线程名分组计数，数量最多的一组就是泄漏的来源。线程池没有起名字时，看它们停在哪一行。
3. 核对上限：ulimit -u、容器的 pids 限制。

## 处理建议
- 线程池做成单例复用，并给线程起有意义的名字。
- 不用 Executors.newCachedThreadPool 处理外部请求，改用有上限的线程池。
- 重启可以临时恢复，重启前保存线程栈。
