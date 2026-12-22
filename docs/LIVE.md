# 真实服务诊断

除了自带的故障实验室，OpsPilot 可以对真实的 Spring Boot 服务做**只读**诊断：读取 Prometheus 指标和应用日志，给出结论与排查步骤。它不会重启、修改或回滚任何服务。

## 用示例服务跑一遍

需要 JDK 21、Maven，以及 [Prometheus](https://prometheus.io/download/) 和 [Alertmanager](https://prometheus.io/download/#alertmanager)（macOS 可用 `brew install prometheus alertmanager`）。以下命令都在仓库根目录执行，每条常驻命令各开一个终端。

1. 构建并启动示例订单服务，它会自己产生流量：
   ```sh
   mvn -f examples/order-service/pom.xml -DskipTests package
   (cd examples/order-service && java -jar target/order-service-1.0.0.jar)
   ```
2. 启动监控。先把 `alertmanager.yml` 里的 `change-me` 换成自己的随机字符串：
   ```sh
   prometheus --config.file=examples/monitoring/prometheus.yml --web.listen-address=127.0.0.1:9090 --storage.tsdb.path=data/prometheus
   alertmanager --config.file=examples/monitoring/alertmanager.yml --web.listen-address=127.0.0.1:9093 --storage.path=data/alertmanager
   ```
3. 配置并启动 OpsPilot：`cp live-services.example.yml live-services.yml`，在 `.env.local` 中填写：
   ```dotenv
   PROMETHEUS_BASE_URL=http://127.0.0.1:9090
   ALERT_WEBHOOK_TOKEN=与 alertmanager.yml 相同的字符串
   ```
   然后执行 `mvn -DskipTests package && python3 scripts/run.py`。
4. 注入一个故障，等待约 1 分钟，在“服务值班”页面查看告警和自动生成的调查：
   ```sh
   curl -X POST http://127.0.0.1:8090/fault -H 'Content-Type: application/json' -d '{"queryMs":450,"stockMs":0,"stockStatus":200}'
   ```

| 故障参数 | 含义 | 预期结论 |
| --- | --- | --- |
| `queryMs:450` | 查询时长时间占用连接 | 数据库慢；连接池排队是次生现象 |
| `stockStatus:503` | 库存接口返回 503 | 下游异常 |
| 停掉示例服务 | 进程退出 | 实例不可达 |

切换故障后等 2 分钟再诊断，否则统计窗口里会混有上一个故障，结论可能是转人工。恢复正常时传入 `{"queryMs":0,"stockMs":0,"stockStatus":200}`。

## 接入自己的服务

1. 服务引入 `spring-boot-starter-actuator` 和 `micrometer-registry-prometheus`，并暴露 `prometheus` 端点。
2. 让 Prometheus 抓取该服务。
3. 在 `live-services.yml` 中加入服务名、job、日志文件和阈值，重启 OpsPilot。

阈值务必按服务平时的水平调整，默认值只适合一般的接口服务。日志文件需要 OpsPilot 所在机器能直接读取。

## 工作方式

`InvestigationScope` 定义一次调查能用哪些工具、怎样取证、什么结论算合格；`AgentLoop` 只管轮次、预算和消息协议。实验室和真实服务各实现一份，循环代码共用。

| 类 | 职责 |
| --- | --- |
| `LiveController` | 页面接口；校验告警凭证，把 Alertmanager 通知转换为告警 |
| `LiveDesk` | 告警去重、冷却、排队调查，关联告警与调查 |
| `LiveScope` | 工具清单、提示词，以及结论与证据的一致性检查 |
| `SignalReader` | 13 个固定指标查询，与阈值比较 |
| `LogReader` | 读取日志尾部、脱敏、归并同类错误 |
| `LiveRunbooks` | 加载 Markdown 手册，BM25 检索 |
| `LiveRules` | 不调用模型的规则诊断 |

**结论要与证据一致。** 实验室只检查证据是否存在；这里还检查内容。例如判断“数据库慢”，引用的快照里必须有连接占用时间越界；有任何信号越界就不能判健康；关键指标没有数据时只能转人工。不一致的结论会带着原因退回给模型修正一次。这能挡住明显矛盾的结论，不能证明因果关系。

**告警去重。** 同一条告警重复通知只累加次数。冷却时间内，同一批到达的告警和抖动的同名告警共用一次调查；调查之后才出现的不同告警会重新调查。

**手册。** 内置 5 本，位于 `src/main/resources/live-runbooks/`。用 `LIVE_RUNBOOK_DIR` 指向团队自己的目录，编号相同时覆盖内置手册。格式是 `id`、`cause`、`title` 三行，空一行后写正文。

## 安全边界

- 工具全部只读，结论的动作固定为 `NONE`，审批接口也会拒绝。
- 模型、页面和告警都不能传入查询语句或文件路径，只能引用已配置的服务名。
- 日志在返回之前脱敏，覆盖常见的密码、Token、手机号、身份证号和邮箱。规则不可能覆盖所有格式，把日志交给外部模型前请先确认公司规定。
- 告警入口默认关闭，设置 `ALERT_WEBHOOK_TOKEN` 后启用；服务只监听本机，Alertmanager 需要在同一台机器。
- 告警默认使用规则诊断。设为 `LIVE_ALERT_MODE=MODEL` 后，每次新调查都会产生模型费用。

## 已知局限

- 已用真实的 Prometheus 3.0、Alertmanager 0.28 和示例服务验证，未接入生产系统。
- 真实服务的模型诊断还没有用真实模型测过，也没有准确率数据；自动测试只覆盖协议和校验。
- 指标按服务汇总，不能指出是哪个实例或哪个接口出错。
- 没有调用链；数据库慢只能由连接占用时间推断，事务内的外部调用也会造成同样的现象。
- 统计窗口为 2 分钟，抓取间隔超过 30 秒时数据可能不足。
