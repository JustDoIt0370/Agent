id: LIVE-THREADPOOL-001
cause: APPLICATION_ERROR
title: 线程池满，任务被拒绝
match: RejectedExecutionException, TaskRejectedException

线程都在忙，队列也排满了，新任务被直接拒绝。多数时候不是线程太少，而是任务变慢了，例如里面的接口调用没有设置超时。

## 排查
1. 看异常信息里的 pool size、active threads 和 queued tasks，确认是哪个线程池、线程和队列是否都满了。
2. 用 jstack 查看这个线程池的线程停在哪一行；大多停在同一处，就是拖慢任务的原因。
3. 对比提交任务的速度和 1 小时前的水平，排除流量突增。

## 处理建议
- 先解决任务变慢的原因，给外部调用加超时，再考虑调整线程数。
- 重要和不重要的任务用不同的线程池，避免互相拖累。
- 使用有界队列，并明确拒绝之后怎么办：丢弃、落库稍后重试，还是由提交的线程自己执行。
