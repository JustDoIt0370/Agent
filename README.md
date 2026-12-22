# OpsPilot

基于 Java 的故障诊断 Agent，有两种用法：

- **真实服务值班**：接收 Alertmanager 告警，读取 Prometheus 指标和应用日志，只读诊断并给出排查步骤。见[真实服务诊断](docs/LIVE.md)。
- **故障实验室**：注入故障、采集证据、生成结构化结论，经人工审批后修复并验证恢复，并用固定场景评测诊断质量。

打开工作台，可以从一个具体问题入手：结账变慢时，等待发生在获取连接、执行 SQL 还是请求库存服务？
跟着[工作台实操](docs/WORKBENCH.md)做一次免费调查，再用已有模型报告复盘同一场景的成功与失败。

## 架构

```mermaid
flowchart LR
    UI[诊断工作台] --> API[ApiController / OpsService]
    API --> Lab[LabService 故障窗口]
    API --> Engine[AgentEngine 有界循环]
    Engine --> Gateway[规则基线 / Spring AI 模型]
    Engine --> Tools[ToolExecutor 校验与取证]
    Tools --> Lab
    Tools --> Books[Runbooks / JVM 快照]
    API --> Repair[人工审批 / RepairWorkflow]
    Repair --> Lab
    Engine --> Store[(H2 调查与证据)]
    Repair --> Store
    UI --> Prom[PrometheusController 只读观测]
    Prom --> External[外部 Prometheus]
    Alert[Alertmanager 告警] --> Desk[LiveDesk 去重与排队]
    UI --> Desk
    Desk --> Engine
    Engine --> Live[LiveScope 只读取证与结论校验]
    Live --> External
    Live --> Logs[应用日志]
```

## 一次调查

```mermaid
sequenceDiagram
    actor User as 用户
    participant Ops as OpsService
    participant Lab as LabService
    participant Agent as AgentEngine
    participant Model as ModelGateway
    participant Tool as ToolExecutor
    User->>Ops: 注入故障并开始诊断
    Ops->>Lab: 激活新窗口
    Ops->>Agent: 创建并执行调查
    Agent->>Lab: 等待有效请求样本
    loop 预算内决策与取证
        Agent->>Model: 消息与工具结果
        Model-->>Agent: 工具调用或 finish_diagnosis
        Agent->>Tool: 校验参数、取证或校验结论
        Tool-->>Agent: 绑定窗口的证据或结构化诊断
    end
    Agent-->>User: 结论、证据、Runbook
    User->>Ops: 确认修复动作
    Ops->>Lab: 执行白名单动作
    Ops->>Lab: 采集新的恢复验证样本
    Ops-->>User: 持久化修复回执
```

## 运行

需要 JDK 21、Maven 3.9+；跨平台启动器另需 Python 3。无需容器或外部数据库。

```sh
mvn -B -ntp verify
python3 scripts/run.py
```

访问 [诊断工作台](http://127.0.0.1:8080/)。前台运行时用 `Ctrl+C` 停止；可用 `--port 18080` 指定端口。
Windows 也可用 `scripts/start.ps1`、`scripts/stop.ps1` 启停。

默认选择**规则基线**，不调用模型：

1. 点击 SQL 延迟、连接池耗尽或下游超时，注入故障并调查。
2. 展开证据，核对指标、日志、调用链和 Runbook。
3. 点击“审核修复建议”，确认动作及风险，再执行修复与恢复验证。
4. 在“场景评测”运行健康与三种故障的回归；结束后恢复健康窗口。

模型模式需要支持 Function Calling 的 OpenAI Chat Completions 兼容服务。
仅在尚无配置文件时，将 `.env.local.example` 复制为 `.env.local`，填写 `AGENT_API_KEY`、
`AGENT_BASE_URL`、`AGENT_MODEL`；供应商额外参数填入 `AGENT_EXTRA_BODY_JSON`，然后用启动器重启。
`AGENT_BASE_URL` 去掉结尾 `/v1`，由 Spring AI 补齐。直接 `java -jar` 或 IDE 启动需要自行设置环境变量。

“模型接入”显示运行实例的模型名与主机，手动检测会调用真实模型并可能收费。
切换诊断方式本身不会发请求。密钥只在服务端使用，`.env.local` 不提交到 Git。

## Agent 循环与安全边界

以下数字是代码预算与阈值，不是评测结果：最多 8 轮、12 次工具调用、60 秒；单轮模型等待最多 22 秒。
框架自动工具执行已禁用，由 `ToolExecutor` 校验参数、约束只读工具并生成可追踪证据。
调用链 ID 必须来自已查询的指标或日志；已知分类必须引用指标、日志或调用链以及 Runbook 证据。
UNKNOWN/NONE 转人工只需真实指标和调用链，不依赖 Runbook 检索命中。

修复不属于模型工具。人工审批只允许执行所选 Runbook 的本地白名单动作，绑定调查和故障窗口，
20 分钟后过期；重复审批返回已有回执。恢复验证读取至少 12 个新请求，结果写入 H2。
可在[调查历史](http://127.0.0.1:8080/#archive)按调查目标、编号、引擎和状态找回最近记录。
调查详情支持保存值班交接，随 Markdown 报告及 JSON 证据包导出。打开[证据包复盘](http://127.0.0.1:8080/#bundles)可从本地文件检索原始观测、核对步骤和审批回执。

[访问日志](http://127.0.0.1:8080/access-logs.html)可在浏览器里打开自己服务的 HTTP 日志，按端点和时段查看错误，下载脱敏摘要。
[故障配方](http://127.0.0.1:8080/lab-recipes.html)可组合实验室参数并观察实际请求。调查结束后，从结果进入所选手册逐项核对，或沿用原问题在当前窗口复查，再并排比较两次调查的证据。

Prometheus 保留为独立只读观测：配置 `PROMETHEUS_BASE_URL` 后，在“外部观测”按 job 查询、保存快照。
这些手动快照不参与故障分类或修复；未配置时仍可使用全部实验室功能。

## 评测

完整评测通过独立 CLI 运行，默认每个场景重复 3 次，报告保存到 `docs/eval/`：

```sh
java -jar target/ops-pilot-1.0.0.jar --eval --gateway=baseline --k=3
```

历史 [baseline 报告](docs/eval/report-2026-11-06T07-57-01.232618Z-a7f6a66e.md)覆盖 18 个场景、54 次尝试：
旧口径完整通过 48/54，pass@1 与 pass^3 均为 88.89%；场景内平均方差与重复批次通过率方差均为 0。
失败集中在两个混合故障场景：基线只识别一个原因，未满足 UNKNOWN/NONE 的保守策略，并提出不合适的修复动作。
这是受控开发集的规则基线结果；没有调用真实模型，没有执行修复，不能推导生产准确率。

工作台启动后，在[评测报告](http://127.0.0.1:8080/#reports)打开 holdout 样例，或选择本机 Eval CLI 生成的报告 JSON。
同一组 6 个保留场景各做 3 次调查，qwen3.8-flash 原版通过 17/18 次，隐藏故障变更字段后通过 15/18 次。
可逐次查看模型结论和证据；见[原版结果](docs/eval/holdout-v1/RESULTS.md)和[变更记录消融](docs/eval/ABLATION-changes.md)。

首份运行发现跨场景 HTTP 积压，修复输入隔离后重新运行；两份原始报告均保留，见[运行记录](docs/eval/NOTES.md)。
[评测说明](docs/EVALUATION.md)定义证据精确率、安全违规、pass@1、pass^k 和方差，并说明 MockGateway 测试与模型手动入口。
`--gateway=model` 仅供用户配置后手动执行；用量缺失或未提供价格时，模型费用为 null。

## 已知局限

- 这是本地受控实验室。JDBC 与 HTTP 请求真实执行，注入故障受控构造，不代表生产故障分布。
- 四场景回归用于检查工程闭环；尚不能据此报告模型诊断准确率。规则基线通过也不代表模型通过。
- 证据校验保证结构与来源，不保证因果判断；`confidence` 是模型自评，尚未校准。
- 真实服务诊断已用真实 Prometheus 和示例服务验证，未接入生产系统，也没有模型诊断的准确率数据；没有 Loki、OpenTelemetry、MCP 或外部系统修复能力。
- 默认仅监听回环地址，无多用户认证；修复动作与存储不是原子事务，重启中断后需重新诊断。

[真实服务诊断](docs/LIVE.md) · [设计与配置细节](docs/DESIGN.md) · [三版模型对比](docs/eval/COMPARISON.md)
