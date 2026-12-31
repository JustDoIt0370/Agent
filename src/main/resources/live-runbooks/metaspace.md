id: LIVE-METASPACE-001
cause: JVM_MEMORY_PRESSURE
title: 元空间用完，加载的类太多
match: OutOfMemoryError: Metaspace

堆内存还有空余，却报 OutOfMemoryError: Metaspace。元空间存放类的信息，类的数量一直增长说明有代码在不停生成新的类，常见于动态代理、脚本引擎、表达式编译没有复用，或反复热部署。

## 排查
1. 看已加载类的数量（jvm_classes_loaded_classes）是否一直上涨，正常服务启动后应该基本不变。
2. 执行 jcmd <pid> VM.classloader_stats，看哪个类加载器的类最多；或用 -Xlog:class+load 观察新加载的类名。
3. 类名带有 $$、Script 这类字样时，搜索代码里每次请求都新建脚本引擎或代理工厂的地方。

## 处理建议
- 编译好的脚本、表达式和代理类要缓存复用。
- 设置 -XX:MaxMetaspaceSize，避免一直增长到占满整台机器。
- 重启可以临时恢复。
