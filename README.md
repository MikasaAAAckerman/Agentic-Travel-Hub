# Agentic-Travel-Hub

> 从一个手写的 `while` 循环，到两层 `StateGraph`，再到 AgentScope `HarnessAgent`。用同一个旅行规划场景，记录 Java 多 Agent 系统的架构演进。

[![Java](https://img.shields.io/badge/Java-21-orange)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5-green)](https://spring.io/projects/spring-boot)
[![Spring AI](https://img.shields.io/badge/Spring_AI-1.1.3-blue)](https://spring.io/projects/spring-ai)
[![Spring AI Alibaba](https://img.shields.io/badge/Spring_AI_Alibaba-1.1.2.2-purple)](https://github.com/alibaba/spring-ai-alibaba)
[![AgentScope Java](https://img.shields.io/badge/AgentScope_Java-2.0.5-0ea5e9)](https://github.com/agentscope-ai/agentscope-java)

[效果演示](#效果演示) · [架构演进](#架构演进) · [行程校验](#行程校验) · [链路追踪](#链路追踪) · [快速开始](#快速开始) · [设计文档](#设计文档)

## 项目概述

Agentic-Travel-Hub 是一个基于 Java 和 Spring AI 生态构建的多 Agent 旅行规划系统。你可以用自然语言规划行程、查询路线和天气、检索自己上传的旅行攻略，也可以在同一对话里修改要求，把选定的方案保存为行程清单。

```text
我：4 月 1 日至 5 日去广州，两个人总预算 5000 元。带妈妈一起，她不能久站。
我：第二天想去广东省博物馆，帮我看一下附近住哪里合适。
我：预算改成 6000 元，日期不变。把选好的行程保存下来。
```

这三句话分别交给不同的专家处理，问题就来了：查酒店的专家能不能看到最新的预算？选定的住处离景点有多远？如果最后一天被排到了 4 月 6 日，系统会在什么时候发现？

这个项目保留了从单 Agent 到多 Agent 的几代实现。**同一个问题，可以切换引擎，观察任务如何拆分、上下文如何传递、工具如何调用，以及一次错误如何被发现和修正。**

## 效果演示

![旅行规划控制台：输入需求、查看专家执行过程和流式回答](docs/demo_1080.gif)

控制台提供 `v0`、`v1`、`v2`、`v3`、`v6` 五个对话入口。`v4` 和 `v5.x` 是可观测性、检索、记忆与行程管理等能力的迭代版本，不单独占用一个对话入口。

## 架构演进

```text
v0  手写 ReAct 循环             规划与执行分离
 ↓
v1  手写 State / Node / Edge    把流程控制从业务逻辑中拆出来
 ↓
v2  编排者 + 领域专家           按任务边界拆分工具和提示词
 ↓
v3  两层 StateGraph             主图负责调度，子图独立推理
 ↓
v4  全链路观测                  将一次请求追踪到具体模型和工具调用
 ↓
v5  检索、记忆与行程管理        让回答有来源，让多轮决策可以保存和修改
 ↓
v6  AgentScope Harness          原生委派与 ReAct，业务规则守住执行边界
```

### v0 → v2：从一个循环到多个专家

最早的版本由 DeepSeek 规划、Qwen 执行。模型决定下一步动作，Java 负责调用工具，再把结果放回 `while` 循环。随着重试、终止和任务切换逻辑增多，v1 将流程拆成状态、节点和条件边。

接下来要解决的是**工具变多以后，每一次推理究竟需要看到多少信息**。问「广州明天会下雨吗」，模型不需要同时阅读航班舱位、酒店退订和餐厅筛选的参数说明。

v2 将工具按领域交给不同的专家，主控根据专家职责派发任务。如今 [hub-tools](hub-tools/src/main/java/com/travel/hubtools) 中有 **129 个 Spring AI `@Tool` 方法**，覆盖出行、餐饮、住宿、景点娱乐和天气穿搭。这是工具方法数，不是外部服务数，也不是一次请求挂载的工具数。

### v3：主图负责调度，子图独立推理

![v3 编排者与领域专家的两层 Graph 架构](docs/v3_整体架构图.jpg)

v3 使用 Spring AI Alibaba `StateGraph` 表达两层控制流。主图决定下一步交给谁，子图负责选工具、执行、判断是否需要补查。子图将结论交还主图，内部多轮工具往返不逐条写入主控的长期对话历史。

以酒店查询为例，专家可以先查候选，再查周边交通。下一轮用户追问「第二家离地铁多远」时，主控需要知道第二家是哪家，却不必重新携带上轮每一次搜索的完整响应。这也是项目中控制上下文开销的主要思路：**先划清信息边界，再压缩仍需保留的内容。**

### v4：一次请求到底慢在哪里？

![日志、指标、链路追踪与告警架构](docs/v4_监控设计.jpg)

如果规划一趟旅行花了 30 秒，只看接口总耗时，很难判断是模型响应慢、外部接口慢，还是某个专家一直在重试。v4 引入了四种互补的观测手段，后续版本继续沿用。

| 想知道什么 | 从哪里看 |
|---|---|
| 哪个环节返回了错误，实际执行了哪条规则？ | Logback 结构化日志 → Logstash → Elasticsearch → Kibana |
| 最近请求量、耗时和错误率如何变化？ | Micrometer → Actuator → Prometheus → Grafana |
| 哪些专家并行执行，哪次工具调用占用了主要时间？ | Micrometer Tracing → OTLP → Jaeger |
| 错误率或重试率异常时如何发现？ | Prometheus Rules / Grafana Alerting |

### v5.x：让旅行计划可以跨轮修改

**检索旅行资料。** 攻略里可能写着「周一例行休馆」，用户问的却是「下周一能进去吗」。项目用 pgvector 做语义召回，用 Elasticsearch BM25 补充场馆名、站名等关键词匹配，再对候选去重、重排并截取 Top-K。工具知识库和 PDF 知识库复用[混合检索流程](hub-aiagent/src/main/java/com/travel/aiagent/common/core/rag/HybridRagRetriever.java)，分别配置检索范围。PDF 问答支持文本与页面图像召回，保留文档名和页码，方便回到原文核对。

**记住对话，而不是反复发送全部历史。** PostgreSQL 保存原始轮次和压缩摘要。较早的对话分批生成摘要，近期对话保留原文；摘要积累后再合并。压缩改变的是下一次送入模型的内容，不删除原始聊天记录。这样既能控制长对话的输入规模，也能在预算变更时回查用户究竟说了什么。

**把计划变成可操作的清单。** 用户可以问「这次旅行还有哪些地方没去？」。行程专家生成查询，服务端通过 JSqlParser 检查 SQL 结构、限制可访问的视图，并使用专用数据库角色和 PostgreSQL 行级安全策略。写入走独立的业务方法：重新规划时只替换当前窗口的 `PENDING` 草案，保留已经接受、拒绝和去过的记录。

### v6：用 AgentScope 接管调度，保留业务边界

v6 与 v3 共用旅行工具、业务历史和行程数据。变化最大的是模型决定调用工具之后，谁来推进下一轮执行。

```mermaid
flowchart TD
    UI[旅行规划控制台] -->|SSE 请求| Root[HarnessAgent 主控]
    History[(PostgreSQL 原始轮次与摘要)] --> Root
    History --> C[约束抽取与原文核验]
    C -->|生效约束| Root
    Root -->|agent_spawn| Experts[天气 / 餐饮 / 住宿 / 路线 / 娱乐]
    Experts -->|参数检查| Tools[Spring AI 工具 / 旅行知识库]
    Tools -->|工具结果和证据编号| Experts
    Experts -->|候选与依据| Root
    Root -->|全稿费用预检| Budget[checkPlanBudget]
    Budget --> Root
    Root -->|agent_spawn| Task[行程清单专家]
    Task -->|替换草案| Guard{日期和预算写前校验}
    C --> Guard
    Guard -->|拒绝并返回原因| Task
    Guard -->|放行| DB[(行程清单)]
    DB -->|执行回执| Task
    Task --> Root
    Root -->|执行进度与回答| UI
```

| | v3 · Spring AI Alibaba | v6 · AgentScope Java |
|---|---|---|
| 调度方式 | 主图和子图显式定义节点、状态和跳转条件 | `HarnessAgent` 通过 `agent_spawn` 委派任务，专家执行原生 ReAct 循环 |
| 工具组织 | 在子图中选择并执行工具 | 按专家配置 Toolkit，通过适配器复用 Spring AI 工具，行程读写使用原生工具 |
| 上下文 | 主图维护全局状态，子图保留局部执行过程 | 主控加载业务历史，专家接收委派任务；身份、约束和证据通过 `RuntimeContext` 共享 |
| 约束治理 | 根据约束回执检查遗漏、版本与引用 | 直接检查工具参数、待写入清单和引用依据 |
| 可观测性 | 围绕 Agent 和图节点埋点 | 在推理、工具执行和专家退出等生命周期接入 Hook |

v6 的主控可以并行派发相互独立的任务。遇到缺少必要信息的情况，专家返回 `CLARIFY`，主控先查已有上下文，能补全就重新派发，仍有歧义再询问用户。每次执行使用独立的框架会话，跨轮记忆由业务数据库提供。

## 行程校验

**用户要求了什么、工具查到了什么、最后实际选了什么，是三份不同的数据。** 比如查了三家酒店，预算里只能算最终选中的那家；搜索摘要里写着「420 元起」，也不能据此承诺指定日期一定能以 420 元入住。

| 数据 | 来源 | 用途 |
|---|---|---|
| 约束快照 | 当前输入与同一用户、同一窗口最近 24 条有效历史原话 | 按轮次重放新增、修改、撤销与新行程重置，回查引用片段，复算日期和预算 |
| 工具证据 | 本次请求的工具返回、行程查询结果和成功写入回执 | 分配 `[F1]` 等请求内编号，检查引用是否存在、正文是否与依据一致 |
| 行程草案 | 各专家候选中被选入完整方案的项目 | 按实际提交的日期、费用、币种和费用编号进行整批检查 |

### 日期越界：在替换旧草案之前纠错

用户要求「只安排 4 月 1 日至 4 月 5 日的旅行」。即使主控委派时只说了「保存大阪行程」，写入工具也能从本轮约束快照中取得允许范围。

```text
第一次提交   plannedDate = 4月6日
写前检查     DATE_OUT_OF_RANGE：第 1 项超出 4月1日 至 4月5日（含首尾）
执行结果     整批拒绝，保留旧草案；工具错误返回给行程专家

修正后提交   plannedDate = 4月5日
写前检查     日期通过，继续检查其他适用规则
执行结果     仓库替换成功后签发回执，并通知前端刷新清单
```

程序负责阻止错误写入，模型负责根据反馈修正。无法确定日期时，可以请求澄清，不需要为了重试而重新执行天气、餐饮等无关查询。

### 总预算：单项都合适，合起来却超支

酒店 2,000 元、交通 2,200 元、餐饮 1,200 元、门票 500 元。每一项都低于 5,000 元，但整趟旅行的估算已经达到 **5,900 元，超出 900 元**。

主控可以调用 `checkPlanBudget` 比较不同组合。保存时，写入工具对实际收到的清单再次独立核算，不依赖主控是否做过预检。存在预算上限却缺少费用明细、费用编号重复、币种不符，都会阻止替换。核算结果针对申报的人民币估算，不代表实时成交价。

### 引用复核：编号存在，不等于结论成立

工具返回「不含早餐」，回答却写成「含早餐 [F1]」。只检查 `[F1]` 是否存在，发现不了这个错误。v6 将带引用的断言与对应工具原文逐项比对，再检查复核模型给出的引文能否在原文中找到。

这一步发生在正文流出之后，记录**支持、矛盾、未核实**三类结果，不撤回已发送的文字。与之相对，工具参数检查和行程写入校验发生在执行之前，可以直接拦截。两者的执行位置决定了它们能提供什么保证。

## 链路追踪

一轮对话使用同一个 `traceId` 关联执行日志与调用链。以 v6 的酒店查询为例，在 Jaeger 中可以沿四层调用关系定位到具体的推理轮次和工具：

```text
Agent.travel-harness-v6
└── Tool.agent_spawn:HotelAgent
    └── Subagent.HotelAgent
        ├── Reasoning.HotelAgent#1
        ├── Tool.hotelAvailabilityQueryTool
        └── Reasoning.HotelAgent#2
```

要查一次预算超支为什么没有写入，可以按 `traceId` 搜索 `[V6-Guard]`。主控预检和写前复算分别记录，不会把「规则放行」误当成「保存成功」。

```text
[V6-Guard] 主控预检 | BUDGET_EXCEEDED 拦截 | 估算=5900 > 上限=5000 CNY | 超出=900
[V6-Guard] replacePendingTasks 写前复算 | BUDGET_EXCEEDED 拦截 | 估算=5900 > 上限=5000 CNY | 超出=900
[V6-Guard] 幻觉治理流程结束 | signal=onComplete | 行程实际变更=false
```

`llm_call_log` 记录主控和专家的模型调用明细。比较不同引擎的 Token 开销时，除了主控输入，还需要计算专家调用、重试和治理开销。v6 的约束抽取通常增加一次模型调用，有可复核引用时再做一次批量语义检查。

本地排查时可设置 `V6_GROUNDING_DETAIL_LEVEL=DEBUG`，在控制台查看模型生成的约束 JSON、最终生效值和引用对照片段。明细可能包含用户原话，默认关闭。

## 项目结构

```text
Agentic-Travel-Hub/
├── hub-starter/      Spring Boot 入口、认证、对话与行程接口
├── hub-aiagent/      v0 / v1 / v2 / v3 / v6 引擎、检索、记忆与行程服务
├── hub-tools/        领域工具、高德地图与 Tavily 等外部服务适配
├── hub-common/       公共模型、枚举与异常
├── frontend/         旅行规划控制台与 PDF 问答页面
├── sql/              数据库初始化与版本迁移脚本
├── docker/           PostgreSQL、日志、指标与链路追踪环境
├── scripts/          构建与部署脚本
└── docs/             架构图与各版本设计记录
```

## 快速开始

### 1. 先跑一条不依赖外部服务的用例

准备 JDK 21 和 Maven，在仓库根目录执行。以下测试使用脚本模型驱动真实的 AgentScope 主控与子专家，行程仓库使用 Mock，不需要模型密钥或 PostgreSQL。

```bash
mvn -B -Pci -pl hub-aiagent -am test "-Dtest=HarnessConversationMemoryTest#correctsDateBeforeWrite" "-Dsurefire.failIfNoSpecifiedTests=false"
```

在输出中搜索 `DATE_OUT_OF_RANGE`，可以看到第一次提交被拒绝、第二次提交通过的过程。运行完整 CI 测试集：

```bash
mvn -B test -Pci
```

### 2. 启动本地数据库

```bash
docker compose -f docker/docker-compose.yml up -d postgres
```

默认数据库为 `localhost:5432/travel_hub`。等待 PostgreSQL 就绪后，在**全新的本地演示库**中用具备建扩展、建角色权限的账号按顺序执行以下脚本。已有数据库请先备份并审阅迁移内容，勿直接重跑建表脚本。

| 顺序 | 目录 | 执行顺序 |
|---|---|---|
| 1 | [sql](sql) | `init_pgvector.sql` → `init_llm_call_log.sql` → `init_feedback.sql` → `init_pdf_rag.sql` |
| 2 | [sql/v5.2](sql/v5.2) | `01_user_chat_history.sql` → `02_alter_llm_call_log.sql` |
| 3 | [sql/v5.4](sql/v5.4) | `01_alter_llm_call_log.sql` → `02_user_account.sql` → `03_user_travel_task.sql` |

### 3. 配置模型和外部工具

基础配置见 [application.yml](hub-starter/src/main/resources/application.yml)。默认启用 `dev`，在同目录创建本地 `application-dev.yml`。下面以一个兼容 OpenAI Chat Completions、支持工具调用的模型复用多个角色为例，实际密钥通过环境变量传入。

```yaml
agent-model:
  planner: chat.models.main
  worker: chat.models.main
  assistant: chat.models.main
  v6: chat.models.main

chat:
  endpoint: ${CHAT_BASE_URL}
  api-key: ${CHAT_API_KEY}
  models:
    main: ${CHAT_MODEL}

qwen:
  endpoint: https://dashscope.aliyuncs.com/compatible-mode
  api-key: ${DASHSCOPE_API_KEY}
  models:
    rerank: ${RERANK_MODEL}
tool-rerank:
  model: qwen.models.rerank

spring:
  ai:
    dashscope:
      api-key: ${DASHSCOPE_API_KEY}
    mcp:
      client:
        stdio:
          connections:
            amap-maps-server:
              env:
                AMAP_MAPS_API_KEY: ${AMAP_MAPS_API_KEY}

tavily-api-secret: ${TAVILY_API_KEY}
```

- `CHAT_BASE_URL` 填写模型服务基址，不要包含 `/chat/completions`。`CHAT_MODEL` 和 `RERANK_MODEL` 分别填写账号可用的对话和重排模型 ID。
- 默认高德 MCP 连接使用 `npx.cmd`，需要 Node.js。macOS / Linux 请将该连接的 `command` 改为 `npx`。
- 修改数据库地址或账号时，同步检查 `spring.datasource`、`travel-task.reader` 和 `travel-task.writer`。演示账号与默认数据库口令仅用于本地开发。
- 使用 BM25 检索及完整监控环境时，参考 [Docker 部署说明](docker/README.md) 启动相应服务。

### 4. 启动应用

```bash
mvn -B -pl hub-starter -am install -DskipTests
mvn -pl hub-starter spring-boot:run
```

用浏览器打开 [frontend/index.html](frontend/index.html)，使用[初始化脚本中的演示账号](sql/v5.4/02_user_account.sql)登录，选择 **v6 · AgentScope Harness**。页面默认连接 `http://localhost:8080`。上传攻略和文档问答使用 [frontend/pdf-rag.html](frontend/pdf-rag.html)。

<details>
<summary>对话与控制接口</summary>

| 方法 | 路径 | 参数 |
|---|---|---|
| `GET` | `/api/aiagent/chat/stream/v6` | `prompt`、`sessionId`、可选 `traceId`，返回 SSE |
| `GET` | `/api/aiagent/chat/stream/v3` | 同上，使用双层 Graph 引擎 |
| `POST` | `/api/aiagent/chat/stop` | `traceId`，协作式停止指定请求 |
| `GET` | `/api/aiagent/memory/view` | `sessionId`，查看当前用户在该窗口的会话记忆 |

完整请求处理逻辑见 [TravelAgentController](hub-starter/src/main/java/com/travel/starter/controller/TravelAgentController.java)。

</details>

## 设计文档

- [v0 · 用 while 循环实现 ReAct](docs/设计文档/设计思路/设计思路_v0_ReAct.md)
- [v1 · 手写状态机](docs/设计文档/设计思路/设计思路_v1_Graph形式ReAct.md)
- [v2 · 编排者与多 Agent 协作](docs/设计文档/设计思路/设计思路_v2_多AgentReAct.md)
- [v3 · 两层 Graph 嵌套](docs/设计文档/设计思路/设计思路_v3_Graph形式多AgentReAct.md)
- [v6 · AgentScope 架构设计](docs/设计文档/设计思路/设计思路_v6_AgentScope.md)

从代码开始阅读：[引擎入口](hub-aiagent/src/main/java/com/travel/aiagent/v6/HarnessTravelEngine.java) → [专家与工具注册](hub-aiagent/src/main/java/com/travel/aiagent/v6/agent/TravelSubagentCatalog.java) → [约束与证据](hub-aiagent/src/main/java/com/travel/aiagent/v6/grounding) → [行程写入](hub-aiagent/src/main/java/com/travel/aiagent/v6/tool/TravelTaskToolAdapter.java) → [框架集成用例](hub-aiagent/src/test/java/com/travel/aiagent/v6/HarnessConversationMemoryTest.java)。

## License

MIT
