id: LIVE-JAR-001
cause: APPLICATION_ERROR
title: 依赖冲突，发布后找不到类或方法
match: NoSuchMethodError, NoClassDefFoundError, ClassNotFoundException, AbstractMethodError, NoSuchFieldError

本地和测试环境正常，发布后调用到某个功能就报 NoSuchMethodError 或 NoClassDefFoundError。编译时和运行时用的不是同一个版本的 jar，通常是新引入的依赖带进来一个旧版本。

## 排查
1. 从异常里找到类名，执行 mvn dependency:tree -Dincludes=组织名，看有几个版本、分别由谁引入。
2. 核对线上实际加载的是哪个 jar：查看打包后的 BOOT-INF/lib，或用 Arthas 的 sc -d 类名。
3. 报 NoClassDefFoundError 而 jar 里有这个类时，往前找第一次报错，可能是它的静态初始化失败了。

## 处理建议
- 先回滚，再用 dependencyManagement 锁定版本，或排除多余的传递依赖。
- 在构建里加上 maven-enforcer-plugin 的 dependencyConvergence 检查。
- 测试环境和线上使用同一个构建产物，不要分别打包。
