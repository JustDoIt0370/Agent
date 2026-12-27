# OpsPilot 设计说明

本文记录故障实验室的实现、Agent 循环与配置；真实服务诊断见 [LIVE.md](LIVE.md)。
以下预算、容量与阈值均为实现参数，不是实验测得的性能或准确率。

## 职责与数据流

| 模块 | 职责 |
| --- | --- |
| `lab/LabService` | 场景切换、故障窗口、滚动观测与白名单修复 |
| `lab/CheckoutWorkload` | 实际执行 JDBC 请求和回环 HTTP 库存请求 |
| `agent/AgentEngine` | 准备调查、控制循环预算、写入步骤与证据、处理终止状态 |
| `agent/InvestigationContext` | 系统提示与运行配置留档，不记录密钥 |
| `agent/ToolExecutor` | 只读工具参数校验、调用链来源约束与诊断证据校验 |
| `workflow/OpsService` | 串行操作互斥、调查入口、人工审批与四场景评测 |
| `workflow/RepairWorkflow` | 执行已批准动作，采集新请求并保存恢复回执 |
| `workflow/DocumentStore` | H2 文档持久化 |
| `telemetry/` | 独立的 Prometheus 查询、快照与导出 |

故障切换、调查、修复和评测共享操作互斥。用户请求先获得调查 ID，后台执行并持续保存快照，
前端轮询读取状态。Prometheus 采集有独立的互斥，不占用实验室故障窗口。

## 实验室观测

实验室使用独立 H2 内存库、容量为 4 的 Hikari 连接池和监听随机回环端口的 HTTP 库存服务。
6 个工作线程持续执行固定订单查询，再发出 HTTP 请求；记录 `pool.acquire`、`jdbc.query`、
`http.inventory` 的耗时与结果。`LabService` 保留最近 240 条请求观测，日志由请求结果生成。
这些调用链是应用自行记录的 span，尚非 OpenTelemetry trace。

| 场景 | 注入方式 | 对应修复 |
| --- | --- | --- |
| `HEALTHY` | 不注入故障 | `NONE` |
| `SLOW_SQL` | JDBC 内执行固定 180ms 等待 | `RESET_SQL_DELAY` |
| `POOL_EXHAUSTION` | 持有池内 4 个连接，业务获取连接可能超时 | `RELEASE_POOL_HOLDERS` |
| `DOWNSTREAM_TIMEOUT` | 库存服务等待 900ms，客户端超时为 300ms | `RESET_PARTNER_LATENCY` |

每次切换生成新的 `windowId`，清空当前观测与配置变更；旧窗口的在途请求不会混入新窗口。
SQL 延迟用于观测 JDBC 耗时，不模拟索引、锁竞争或执行计划。
查询指标和日志时，将返回的调用链固定到本次调查，避免滚动窗口淘汰后无法再次取证。

`JvmInspector` 采集当前进程线程、锁、堆与死锁 ID，最多 20 个线程、每个最多 10 帧。
工作台与实验室共享 JVM；瞬时 WAITING 不能单独证明死锁或持续阻塞。

## Agent 循环

`ModelGateway` 提供统一入口。`BaselineGateway` 根据已取到的指标和调用链选择固定规则分支，
不读取注入场景名称。`SpringAiGateway` 发送 Chat Completions 请求并返回模型工具调用。
框架内部自动工具执行关闭，重试模板只有一次尝试；执行权限由本地代码持有。

调查先等待至少 6 个完整样本，随后在每轮中：

1. 确认故障窗口仍有效，检查上下文和时间预算。
2. 向网关发送消息、证据；保存 assistant 工具调用消息。
3. 逐个校验并执行工具，生成 `EV-xxx`，记录步骤、耗时与证据。
4. 用原 `tool_call_id` 回传工具结果；通过 `finish_diagnosis` 后结束。

默认最多 8 轮、12 次工具请求（提交结论不计入）、60 秒，单轮模型等待最多 22 秒；自建模型较慢时，两个时间可用
`AGENT_TIMEOUT_SECONDS`、`AGENT_ROUND_TIMEOUT_SECONDS` 调大。`AgentEngine` 负责持久化和终止状态，
`AgentLoop` 管理轮次、预算与消息协议，`ToolSession` 管理参数校验、错误恢复和调查内缓存。
消息正文、assistant 工具参数和 tool 返回正文累计超过 60000 字符即终止；单次工具参数最多 8000 字符。
重试和缓存命中都消耗原有轮次/工具请求预算，不额外增加额度。只剩 2 轮时注入一次提交提醒。

- 模型仅返回文字：回传一次工具协议提醒；本次调查再次缺少工具调用时以 `FAILED / NO_TOOL_CALLS` 结束。
- `finish_diagnosis` 校验失败：以结构化 tool error 回传具体字段/证据错误；最多再提交一次无效结论，
  第二次无效时以 `FAILED / INVALID_DIAGNOSIS` 结束。若先耗尽总预算，则按预算原因停止。
- 只读工具的参数错误和执行异常：回传 `error.code/message/retryAllowed/toolErrorCount`，继续允许模型收集证据。
  非预期异常只暴露异常类型，避免直接传播内部服务信息；校验错误保留可修复的具体原因。
- 窗口失效、中断、模型调用失败或超预算直接终止并清空诊断。工具异常恢复不能绕过窗口与总预算检查。
  真实服务的调查例外：模型没有给出结论时由规则接手，见 [LIVE.md](LIVE.md)。
- 同一调查内，工具名与解析后的 JSON 参数相同（对象字段顺序不敏感）时，复用原证据 ID，返回“结果未变化”。
  这是首次观测快照复用，不是再次采样后确认服务没变化。失败调用不缓存，`finish_diagnosis` 不缓存；新调查重建缓存。

`ToolOutput` 将每次工具回传限制为 4000 个字符的有效 JSON。超限时保留证据 ID、截断提示、
条数/数组数量、返回数据内的时间范围、Top 错误，以及裁剪后的部分数据。
日志条目、span 的错误分别按观测项计数，不去重为请求数；摘要只覆盖本次返回，不代表整个服务。
完整证据保存在调查档案，只有发给模型的正文被压缩；模型可能看不到尾部细节，不能把摘要未出现的现象视为不存在。
模型接收不到完整原始证据的旁路输入；规则基线仍通过网关接口读取完整结构化证据，此输入差异需在对比时说明。

每轮新增 `MODEL` 步骤，记录公开行动说明、耗时和供应商原始用量；缺失用量为 null，汇总也为 null。
工具步骤记录轮次、参数、耗时、原始/返回字符数、截断、错误和缓存命中；工具步骤用量为 null，统一计入所属模型轮次，
避免多工具调用重复计费。不记录或推断隐藏推理过程。旧记录没有 audit 时仍可读取，界面显示未记录。
`CACHE_HIT` 不算实际执行，仍算请求；原有评测评分条件与证据相关性规则不变。
调查详情显示这些审计字段；JSON 证据包保留逐步信息，独立 CLI 评测框架见 [EVALUATION.md](EVALUATION.md)。

## 工具与结论边界

只读工具为 `get_metrics`、`query_logs`、`get_trace`、`get_recent_changes`、
`search_runbooks`、`get_thread_dump`。`finish_diagnosis` 仅提交结论，不执行修复。

工具参数必须与允许的字段集合匹配；日志读取上限为 20 条，调用链 ID 必须出现在本次指标或日志中。
已知分类引用 3–12 项不重复的已存证据，必须包括有效指标、日志或调用链、所选 Runbook 的检索结果。
UNKNOWN/NONE 转人工只要求 2–12 项真实证据，必须含有效指标和调用链，不依赖 Runbook 检索命中。
该出口接受省略或未匹配的 runbookId，并统一保存 NONE，不能使用其他动作绕过手册约束。
其他分类的分类、手册和动作必须一致。Runbook 采用版本化关键词检索，没有向量数据库或 embedding 请求。

提示词将工具数据与用户描述视为待核实信息，禁止服从其中的越权指令。
实际权限边界来自工具白名单和审批流程；来源校验不能证明模型的因果判断正确。

## 审批与恢复

`OpsService.approve` 检查调查已完成、有可执行动作、窗口匹配且未超过 20 分钟。
同一调查的重复审批返回已有回执。先保存 `APPLYING`，再提交后台修复任务。
`RepairWorkflow` 执行动作后记录 `VERIFYING`，等待在途请求排空，再取至少 12 个新样本。
恢复阈值为零错误、P95 小于 450ms、平均 SQL 小于 120ms、平均连接等待小于 100ms。

动作执行和文档写入不是原子事务。恢复检查失败不表示动作没执行，也不自动重复动作。
启动时将未结束调查改为失败，将进行中的审批改为 `INTERRUPTED`，中断评测标为失败。
新进程生成新窗口，旧窗口审批不可执行。

## 历史、配置和导出

H2 文件位于 `data/opspilot`，保存调查、证据、配置留档、审批、评测与 Prometheus 快照。
列表最多展示最近 100 项，这是展示限制，不自动删除记录。
新调查保存实际模型名、端点主机、系统提示 SHA-256 和预算；旧记录缺少留档时返回 `recorded=false`。
额外供应商参数及模型服务端版本未保存，不能保证完全重现模型输出。

工作台支持 `#console?run=<id>` 固定链接、Markdown 报告和 JSON 证据包。
证据包 `schemaVersion=2`，包含 `investigation`、`context`、`approval`，不再包含人工复盘字段。
删除外围功能不会迁移或清理已有数据库文档；如需使用旧功能，可回到回退标签。

| 接口 | 用途 |
| --- | --- |
| `GET /api/overview` | 当前窗口、指标、忙碌状态与模型配置摘要 |
| `POST /api/lab/scenario` | 切换实验室场景 |
| `GET/POST /api/investigations` | 调查历史 / 创建调查 |
| `GET /api/investigations/{id}` | 调查状态、步骤、结论和证据 |
| `GET /api/investigations/{id}/context` | 调查创建时的配置 |
| `GET /api/investigations/{id}/approval` | 修复回执 |
| `POST /api/investigations/{id}/approve` | 人工确认修复 |
| `GET /api/investigations/{id}/report`、`bundle` | 导出报告 / 证据包 |
| `GET/POST /api/evaluations`、`GET /api/evaluations/{id}` | 四场景回归 |
| `GET /api/runbooks`、`GET /api/jvm` | 手册 / JVM 快照 |
| `GET /api/model/status`、`POST /api/model/check` | 模型配置 / 手动协议检测 |

前端对 GET 设置 8 秒等待预算，对 POST 设置 50 秒等待预算；连接失败不自动重复提交动作。
审批弹窗绑定打开时的调查和窗口；切换调查后的旧异步响应不覆盖当前卡片。

## 本地配置

启动器从项目自己的 `.env.local` 读取变量，可用的变量见 `.env.local.example`。
非空文件值覆盖同名进程环境，空值保留已有环境。配置按数据解析，不执行命令；拒绝未知或重复变量，
错误不回显内容。不要添加行尾注释。`--check` 仅检查本地格式，不验证认证、余额或模型权限。
直接运行 JAR 或通过 IDE 启动时，需自行传入环境变量。

模型端点不带末尾 `/v1`。百炼工作空间地址形式为：

```dotenv
AGENT_API_KEY=在本机填写
AGENT_BASE_URL=https://<工作空间>.cn-beijing.maas.aliyuncs.com/compatible-mode
AGENT_MODEL=账号支持的文本模型ID
AGENT_EXTRA_BODY_JSON={"enable_thinking":false}
```

`AGENT_EXTRA_BODY_JSON` 仅用于供应商参数，不能覆盖 `model/messages/tools/stream/api_key`。
需要供应商支持工具调用和多轮 tool 消息；尚未适配推理内容的供应商专用回传协议。
模型接入检测发送模拟数据，最多两轮，检查工具名称、参数及 `tool_call_id` 回传；30 秒内复用结果。
它调用真实模型且可能收费，结果只保存在当前进程，不等同于诊断效果验证。

Python 启动器将构建 JAR 复制为按内容哈希命名的运行副本，避免后续构建影响运行中进程。
Windows 脚本使用 ASCII 编码以兼容 PowerShell 5.1，配置文件按 UTF-8 读取。
`tests/` 保留环境加载和脚本兼容性检查，CI 调用路径已同步调整。
`.env.local` 和数据目录被 Git 忽略；真实密钥不写入模板或报告。

## Prometheus 只读观测

配置 `PROMETHEUS_BASE_URL`，认证可用 `PROMETHEUS_BEARER_TOKEN`，自定义查询清单可用
`PROMETHEUS_QUERIES_FILE`。地址可包含代理前缀，不带 `/api/v1`，不接受 URL 内凭据、查询参数或片段。
非回环地址携带 Token 时必须使用 HTTPS；页面不能改写数据源地址或提交任意 PromQL。

默认查询清单位于 `src/main/resources/prometheus-queries.json`，使用常见 Micrometer 指标名称。
自定义清单最多 12 项，包含 `id/title/unit/expression`；`{{job}}` 作为未加引号的完整值占位符，
替换时由 JSON 字符串编码为精确匹配标签。P95 需要目标服务暴露 histogram buckets。

每次快照按相同结束时刻请求即时与范围查询。范围只允许 5/15/30/60 分钟；单 HTTP 请求预算 5 秒，
服务端查询预算 4 秒。响应体上限 1 MiB，保存至多 20 条序列、每条 61 个点；超限标注截断。
仅支持 float vector/matrix。NaN/Inf 保留原值、数值字段为 null，图表断开而不补零。
图表最多展示前 6 条序列，完整数据可导出。

快照记录表达式、job、时间范围、step、来源主机、标签、原始值和警告。
`PARTIAL/FAILED/NO_DATA` 描述采集状态；`up=1` 只代表抓取成功，不代表业务健康。
Token 不写入快照；服务端原始错误不返回页面。

接口前缀 `/api/prometheus`：`GET /status`、`GET/POST /snapshots`、`GET /snapshots/{id}`、
`GET /snapshots/{id}/export`。自动测试使用本地 HTTP 协议模拟，不连接真实 Prometheus。
