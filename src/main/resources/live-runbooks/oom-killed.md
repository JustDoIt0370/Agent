id: LIVE-OOMKILLED-001
cause: INSTANCE_DOWN
title: 容器内存超限，进程被系统杀掉

实例突然消失又自动重启，应用日志停在中间，没有任何异常，也没有正常退出的日志。容器用到的总内存超过了限制，被系统直接杀掉，退出码是 137。堆没有满也会发生，因为堆外还有元空间、线程栈和直接内存。

## 排查
1. 执行 kubectl describe pod，看 Last State 的 Reason 是不是 OOMKilled；不在 K8s 里时，用 dmesg 搜索 killed process。
2. 对比容器内存限制和 -Xmx：两者很接近时，堆外内存没有余量。
3. 堆外一直上涨时，加上 -XX:NativeMemoryTracking=summary，用 jcmd <pid> VM.native_memory 看是哪一部分。

## 处理建议
- 用 -XX:MaxRAMPercentage 让堆只占容器内存的 60% 到 75%，其余留给堆外。
- 限制直接内存和线程数；使用 Netty 时核对 MaxDirectMemorySize。
- 调大限制之前，先确认不是泄漏。
