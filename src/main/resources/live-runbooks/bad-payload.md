id: LIVE-PAYLOAD-001
cause: APPLICATION_ERROR
title: 上下游字段对不上，报文解析失败
match: HttpMessageNotReadableException, MismatchedInputException, InvalidFormatException, UnrecognizedPropertyException, JsonParseException

解析请求或响应时报错，通常发生在某一方发布之后。可能是字段改名、类型从数字变成字符串、枚举多了新值、日期格式不同，或者对方返回的是 HTML 错误页，不是 JSON。

## 排查
1. 看异常里的字段路径，例如 through reference chain: Order["payTime"]，直接定位是哪个字段。
2. 找一条失败的原始报文，和接口文档、上一个版本对比。
3. 报文以 < 开头时，对方返回的是网页，多半是网关报错或登录失效，先查对方。

## 处理建议
- 让最近发布的一方先回滚。
- 新增字段保持可选；接收方忽略不认识的字段，枚举留一个“未知”兜底。
- 接口变更用契约测试提前发现。
