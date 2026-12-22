# checkout-service 诊断 SLO（baseline-slo-v1）

这是本地实验室的服务诊断标准，不是生产 SLA。阈值全部取自原有 `BaselineGateway.classify`，
本次只提取为 `ServiceSlo` 常量供基线和 `get_metrics.serviceSlo` 共用，没有调整数值或比较符号。
以下数值是代码配置，不是本次测量结果。耗时单位均为 ms，均值针对当前窗口完整请求。

| 分类 | 原有判定条件（同一行全部成立） |
| --- | --- |
| POOL_EXHAUSTION | 已查询 trace 的 outcome 为 POOL_ACQUIRE_TIMEOUT，meanPoolWaitMs ≥ 500 |
| DOWNSTREAM_TIMEOUT | 已查询 trace 的 outcome 为 DOWNSTREAM_TIMEOUT，meanDownstreamMs ≥ 250 |
| SLOW_SQL | meanSqlMs ≥ 120 |
| HEALTHY | 前述分支均未命中；errors = 0、meanPoolWaitMs < 100、meanDownstreamMs < 220 |
| UNKNOWN | 前述分支均未命中 |

基线按表格顺序返回首个命中分类。因此 HEALTHY 还隐含 meanSqlMs < 120，工具输出显式列出这一条件。
基线使用查询到的最高耗时 trace；不能只看均值就省略超时 outcome 条件。
100/500 与 220/250 之间的区间并非笔误：正常条件与已知超时条件之间允许 UNKNOWN。
平均 SQL 达到 120 即偏离此服务标准，即使请求零错误也不能判 HEALTHY。这里没有 P95 诊断阈值，
不要把恢复验收使用的 P95 条件当作分类规则。结论提交仍要求至少 6 个请求样本与调用链/日志交叉验证。

`prompt v2` 要求模型按该 SLO 判断，另明确多独立异常的标注策略：单一分类和单一修复无法覆盖时，
选择 UNKNOWN/NONE，分别描述证据，并区分根因与次生排队。该策略不改变原有基线的优先匹配行为；
基线在混合场景上的已知限制仍保留。这次没有引入场景 ID、参考答案或期望动作给模型。

系统提示版本、SHA-256、SLO 版本保存于调查 context；SLO 随指标证据归档。
与旧模型报告比较时，循环恢复、回传截断、缓存和 prompt v2 都发生了变化，整体分数差异不能单独归因于提示。
若需区分影响，需固定其他条件，只改变一项后手动运行相同配置；不复用调查缓存。
