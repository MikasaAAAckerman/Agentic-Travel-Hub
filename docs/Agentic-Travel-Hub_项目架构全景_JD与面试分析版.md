# Agentic-Travel-Hub 项目架构全景说明（JD 匹配 & 面试分析专用）

> **用途说明**：本文档整理自 `Agentic-Travel-Hub` 当前代码库（主干 `v0`～`v5.4` + 实验分支 `exp/agentscope-poc` 中的 `v6` 升级），供 AI 助手在无法直接抓取 GitHub 仓库时，快速吃透本项目**技术栈、架构演进主线、核心工程难题与真实取舍边界**。  
> **基准技术栈**：`Java 21` · `Spring Boot 3.5.14` · `Spring AI Alibaba 1.1.2.2` · `Spring AI MCP WebFlux 1.1.3` · `PGVector 1.1.5` · `AgentScope Java 2.0.5`（`exp/agentscope-poc`） · `Resilience4j 3.3.2`

---

## 1. 一句话定位与核心叙事

这是一个围绕**企业级 AI Agent 工程化落地**从零演进的旅行与多智能体规划系统，核心价值不仅在于业务功能（接入高德地图 / 携程 / Tavily 等真实 API，提供 **`129` 个 `@Tool` 方法**），更在于**完整走通了 7 个阶段（`v0` → `v6`）的架构升级**：

- **`v0` → `v3`（编排引擎演进）**：从手写 `while + if-else` → 手写 `State/Node/Edge` → 多 Agent 动态组装 → `Spring AI Alibaba StateGraph` 两层嵌套父子图。
- **`v4`（可观测性全栈）**：AOP 无侵入日志/指标/链路三层联动（ELK + Prometheus + Grafana + Jaeger）。
- **`v5.x`（RAG、约束治理与受控 Text-to-SQL 闭环）**：多路混合 RAG（PGVector + ES BM25 + 多模态 PDF）、行程约束校验器、登录与三层身份隔离（`user_id / session_id / chat_id`）、基于 JSqlParser 的安全只读 Text-to-SQL。
- **`v6`（`exp/agentscope-poc` 框架级重构探索）**：引入阿里 `AgentScope 2.0.5`（`HarnessAgent` + 全局 `Hook` + `RuntimeContext` + 原生 Subagent 并发委派与记忆压缩），与 `v3` 并行对照。

---

## 2. 多模块工程结构

```text
Agentic-Travel-Hub/
├── hub-common/             # 公共枚举、异常、领域模型（LlmCallLog 等）
├── hub-tools/              # 129 个 Spring AI @Tool 方法 + 外部 API 客户端（高德/Tavily/携程）+ Resilience4j 容错 + MCP Client
├── hub-aiagent/            # 核心 Agent 引擎与基础设施
│   ├── v0/                 # v0: DualCoreReactEngine（手写 while-if-else + 双模型分离）
│   ├── v1/                 # v1: GraphReactEngine（手写 State / Node / Edge）
│   ├── v2/                 # v2: OrchestratorAgent（多 Agent 编排 + 5 领域专家）
│   ├── v3/                 # v3: OrchestratorGraphAgent + SubAgentGraph（Ali StateGraph 两层图嵌套 + 6 子专家）
│   ├── v6/                 # v6: HarnessTravelEngine（AgentScope HarnessAgent + 6 Subagents + ObservabilityHook + ToolBridge）
│   ├── task/               # 受控行程清单工具 & JSqlParser SQL 安全守卫（SqlSecurityGuard / TravelTaskReadExecutor）
│   ├── auth/               # 登录鉴权与 UserContext
│   └── common/             # RAG 检索重排 / PDF 解析索引 / 约束审计 / 两段式记忆压缩 / MDC&Metrics&Tracing 切面
├── hub-starter/            # Spring Boot 启动入口、REST/SSE 控制器（Auth / Chat / Task / Pdf / Health）
├── hub-agentscope-poc/     # AgentScope 2.0.5 兼容性隔离探针（验证与 Spring AI/MCP/PGVector 共存）
├── sql/                    # PostgreSQL / PGVector 建表脚本（含 v5.2 chat_history 与 v5.4 account/task 隔离）
└── frontend/index.html     # 单页控制台（支持 v0 / v1 / v2 / v3 / v6 一键切换、SSE 进度渲染、/chat/stop 急停、行程弹窗）
```

---

## 3. 架构演进详述（`v0` → `v6`）

### 阶段一：编排内核演进（`v0` → `v3`）

| 版本 | 核心引擎 | 解决的关键问题 | 暴露出的局限（驱动下一代演进） |
| :--- | :--- | :--- | :--- |
| **`v0`** | `DualCoreReactEngine` | 跑通 **DeepSeek Planner + Qwen Worker** 双模型分工，手写 `while` ReAct 循环，接入初版工具检索。 | `if-else` 控制流死板；工具和消息线性堆叠导致上下文爆炸。 |
| **`v1`** | `GraphReactEngine` | 手搓 `State / Node / Edge` 有向图概念，将状态跳转与节点执行拆开。 | 本质仍套在手写循环里，缺少原生异步流调度和持久化上下文管理。 |
| **`v2`** | `OrchestratorAgent` | 将 **100+ 工具拆给 5 个领域专家**（路线/美食/酒店/景点娱乐/天气），实现 `Prompt` 动态注册，主控 Token 大幅下降。 | 子专家间仍属硬编码调度，单轮工具扩展与局部失败恢复笨重。 |
| **`v3`** | `OrchestratorGraphAgent`<br>+ `SubAgentGraph` | 基于 **Spring AI Alibaba `StateGraph`** 实现两层图嵌套：父图做意图规划、澄清或派发；子图独立执行领域 ReAct；子图内部繁琐试错不污染主图记忆，接入 `JsonRepair` 容错、`SSE` 流与 `/chat/stop` 中断控制。 | ① 每次靠 JsonSchema 强迫模型输出 `action` 字段决定图跳转，格式残缺易解析炸裂；<br>② 子专家间串行执行导致复杂场景耗时高；<br>③ 依赖 `ThreadLocal AgentMDC`，异步线程切换时易丢链路上下文。 |

### 阶段二：全栈可观测体系（`v4`）

通过 `AgentMDCAspect`、`FeedbackTracingAspect`、`AgentMetrics`、`LlmCallMetrics`、`AgentTracing` 建立三层关联监控（以 `traceId` 串联）：
1. **结构化日志**：Logback JSON → Logstash → Elasticsearch → Kibana，同时将每次 Agent/Tool 耗时与模型调用写入 `llm_call_log` 表。
2. **指标采集**：Micrometer → `/actuator/prometheus` → Prometheus → Grafana（覆盖请求耗时、错误率、Token 统计等）。
3. **分布式链路追踪**：Micrometer Tracing → OTLP → Jaeger（可视还原 Controller → Orchestrator → Planner/Worker/SubAgent → Tool 瀑布图）。

### 阶段三：工程与数据安全闭环（`v5.x`）

1. **混合 RAG 与多模态知识库（`common.core.rag` & `common.core.pdf`）**
   - **Tool RAG 解决百级工具挂载难题**：不在一次请求塞入全量 129 个工具定义，支持百炼云端通道（`BailianToolRagChannel`）与本地 PGVector 通道（`LocalToolRagChannel`），结合 `RrfFusion`（倒数排序融合）与可选 `ToolReranker` 精准召回所需工具。
   - **PDF 多模态文档检索**：`PdfController` 上传后，经 `CoordinateAwareTextStripper`（提取坐标分块）+ `PdfPageRenderer`（页面渲染）+ `VisionEmbeddingModel` 图像向量 + `PdfEsIndexer`（BM25），通过 `HybridRagRetriever` 与 `PdfRagChannel` 供规划时查资料。
2. **语义压缩与两段式会话台账（`sql/v5.2/01_user_chat_history.sql`）**
   - `ChatHistoryRepository` 采用“两段式”写入：用户请求进入即 `openRound`（以 `trace_id` 作幂等键）取回自增 `chat_id`；结束时带 `final_reply IS NULL` 守卫完成 `closeRound`。
   - `ChatCompactionService` + `user_chat_history_compact`：将早期多轮压成摘要并标注原行 `compacted_by`，原文永不物理删除，可审计且可回滚。
3. **三层身份隔离 + 受控 Text-to-SQL 行程清单（`sql/v5.4/` & `task/`）**
   - **三层隔离模型**：`user_id`（`user_account` 登录态鉴权，`UserContext` 管理）→ `session_id`（左侧不同对话窗口）→ `chat_id`（同一窗口内每一轮 `user_chat_history.id`）。
   - **行程清单闭环（`UserTravelTaskAgent` + `TravelTaskTools`）**：
     - 写操作收口为结构化受控工具：`replacePendingTasks`（仅替换当前窗口待定草案）、`updateTravelTaskStatus`、`deleteTravelTask`，写入成功由引擎发射 `__EVENT__:TASKS_UPDATED` 通知前端自动弹出待办清单；
     - 读操作支持大模型动态生成查询 SQL（`queryTravelTasks`），但强制经 **`SqlSecurityGuard`（基于 JSqlParser AST 解析）**：仅允许单条只读 `SELECT` 查询白名单视图 **`v_travel_task_detail_safe`**，拦截 `SELECT *`、非白名单表/跨 schema 访问及 `pg_sleep`/`pg_read_file`/`dblink` 等危险函数并强制 `LIMIT <= 50`，同时在 SQL AST 层（含子查询、CTE 与 `UNION` 分支）自动向 `WHERE` 槽位注入 `user_id` 与 `session_id` 实现租户级隔离，配合本轮传入的 `current_chat_id` 支持 `WHERE chat_id < 当前chatId` 精准回溯历史草案。
4. **约束提取与审计闭环（`common.core.constraint`）**
   - `ConstraintNormalizer` / `ConstraintStore` / `PlanConstraintChecker` / `ConstraintAuditor` / `ConstraintRenderer`：提取用户硬约束（预算、无障碍通行、饮食禁忌、必去/避开点位）并在规划后做一致性和漏项核查。

### 阶段四：AgentScope 引擎升级探针（`v6`，当前 `exp/agentscope-poc` 分支）

1. **先探针后合流（`hub-agentscope-poc`）**：
   - 独立模块先验证 `AgentScope 2.0.5` 在 `JDK 21 + Spring Boot 3.5.14` 下与 `Spring AI Alibaba`、`Spring MCP WebFlux 1.1.3`（McpSchema 统一调解至 `0.17.2`）、`PGVector`、Micrometer/OTel 的依赖树共存与自动装配兼容性，排除冲突后在 `hub-aiagent` 开辟 `com.travel.aiagent.v6`。
2. **核心重构设计（彻底清理 `v0~v3` 历史包袱）**：
   - **`HarnessTravelEngine` + `HarnessAgent`**：用官方 `HarnessAgent` 原生 Tool Calling 循环、原生 `MemoryConfig` + `CompactionConfig` + `JsonFileAgentStateStore`（落盘至工程目录 `${user.dir}/temp/v6-workspace/state`）替代手搓状态机；禁用默认本地文件系统/Shell/Web 危险工具。
   - **零 `ThreadLocal` 上下文透传（`TravelRunScope`）**：基于 AgentScope `RuntimeContext`（Reactor 上下文传递）携带 `(userId, sessionId, chatId, traceId)`，解决异步线程池切换丢 MDC 问题。
   - **统一 `ObservabilityHook`**：单点监听 `Pre/PostCall`、`Pre/PostReasoning`、`Pre/PostActing`、`Error` 事件，用 `activeSubagentSpans` 堆栈维护父子嵌套周期（防止子专家提前关闭父 Span），统一打 Micrometer/Jaeger 标签、累加 Token 并发射前端兼容的进度事件（`🧠` / `🛠️` / `📋` / `✅`）。
   - **零复制工具桥接与 6 大垂直 Subagents**：
     - `SpringAiToolBridge` 反射适配既有 `hub-tools` 的 `@Tool`/`@ToolParam` Bean（在 POM 开启 `<parameters>true</parameters>` 保留参数名）；`TravelRagTool` 桥接本地 `PdfRagChannel`；
     - `TravelSubagentCatalog` 注册 6 个域隔离的子 `ReActAgent`（`WeatherAgent`、`FoodAgent`、`HotelAgent`、`RouteAgent`、`EntertainmentAgent`、`UserTravelTaskAgent`），主控通过 `agent_spawn`/`agent_send` 按需并行或协同调度，并支持 `/chat/stream/v6` 与 `/chat/stop` 协作中断。
3. **分布式演进预留（已调研明确路径）**：
   - 当前 `v6` 使用单机工作区持久化；若切向多机微服务无状态部署，可用框架原生 **`AgentStateStore`**（支持版本号 CAS 乐观锁 `saveIfVersion` + `ConflictPolicy`）+ **`DistributedStore`**（`BaseStore` + `SessionTurnGate` 分布式锁）映射到共享 PostgreSQL/Redis，替代本地磁盘。

---

## 4. 面试官可重点深挖的核心技术亮点（供 JD 匹配与压题）

1. **海量工具与上下文管理**：为什么从一次性挂载百余工具演进到 Tool RAG（PGVector + BM25 + RRF + Rerank），以及父子图/Subagent 隔离、摘要遮蔽（`compacted_by`）与 `CompactionConfig` 如何控制 Token 与防遗忘。
2. **Text-to-SQL 的可控性与安全边界**：大模型写 SQL 出现幻觉、跨租户越权或写库风险怎么兜底？（`JSqlParser` 语法树级校验 + 只读视图白名单 + 强制服务端租户条件改写 + 操作前确认）。
3. **Agent 状态流转演进对比（手搓 Graph vs 框架 Harness）**：`Spring AI Alibaba StateGraph`（JsonSchema 显式节点边）与 `AgentScope HarnessAgent`（原生 Tool Calling + `agent_spawn` 子专家工具化）在可控性、Token 成本、并行耗时与容错上的权衡。
4. **响应式流式 SSE + 工程级可观测性**：如何兼顾用户实时进度条/正文分流（`PROGRESS_LINE_RE`）、`/chat/stop` 协作取消、`final_reply IS NULL` 幂等落库，以及从 `ThreadLocal MDC` 迁移至 `RuntimeContext + Hook` 解决 Reactor 切线程丢失追踪的痛点。
5. **从单机记忆到分布式 Agent 集群的演进思考**：`v3` 自建业务台账 vs `v6` 状态快照（`AgentStateStore` CAS 乐观锁），为什么不需要为低频高延时的 LLM 会话强上“Redis 延迟双删”，而是可直接以 DB 行级乐观锁 + 网关/PubSub 解决跨机一致性与断流。

---

## 5. 当前实测与代码现状边界（诚实口径，避免面试被问穿）

- **`v0`～`v5.4` 主干**：设计思路图、PostgreSQL/PGVector 表结构、129 个工具、监控栈（ELK/Prometheus/Grafana/Jaeger）、约束闭环与安全 Text-to-SQL 均已在主干实现运行。
- **`v6`（`exp/agentscope-poc` 分支）**：已完成依赖兼容性验证、核心引擎/`Hook`/工具桥接/6 大 Subagents/前端 `v6` 卡片接入，并通过全仓 6 个模块合计 `123` 个自动化单元测试（其中模型调用采用桩 `Model` 验证编排、工具调度、记忆落盘与信号契约）；真实外部大模型 API 全链路实战联调正在推进中，`v6` 暂未合并回 `master`。
- **文档小提示**：仓库根目录原有 `README.md` 目前版本叙事仍停留在 `v4` 阶段，尚未合入 `v5.x` 与 `v6` 更新。
