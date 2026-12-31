id: LIVE-APP-001
cause: APPLICATION_ERROR
title: 应用自身报错，5xx 升高
match: NullPointerException, IllegalArgumentException, IllegalStateException, ClassCastException, IndexOutOfBoundsException, NumberFormatException, ArithmeticException

数据库、下游、CPU 和内存都正常，5xx 由应用抛出的异常造成。常见原因是新发布的代码缺陷（空指针、类型转换、数组越界等）、配置错误，或上游传来没有考虑到的数据。

## 排查
1. 打开结论中的代码位置，对照异常类型确认哪个变量或分支出了问题。JVM 省略了堆栈时，往前翻日志；需要每次都打印，可以加上启动参数 -XX:-OmitStackTraceInFastThrow。
2. 核对异常开始的时间是否与发布、配置变更吻合。
3. 用出错接口的一条真实请求在测试环境复现，确认只影响哪些数据。

## 处理建议
- 与发布时间吻合时优先回滚，再修复代码。
- 只影响少量数据时，可以先对这类请求返回明确的提示，避免持续 5xx。
- 修复后补上能复现这个问题的测试。
