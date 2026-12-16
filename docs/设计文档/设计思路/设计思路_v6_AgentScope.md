# 🚀 v6：基于 AgentScope HarnessAgent 的引擎升级版

---

## 🎯 阶段目标
在 `v3`（Spring AI Alibaba StateGraph）与 `v4`~`v5.4`（可观测链路、三层身份隔离、行程清单闭环）跑通之后，`v6` 不再自己手搓双层 `StateGraph` 跳转规则和 `ThreadLocal` 日志埋点，而是引入阿里开源的 **AgentScope Java（`2.0.5`）**，用 **`HarnessAgent` + `ObservabilityHook`** 重新搭一套更清爽、好扩展的新引擎，并与 `/chat/stream/v3` 并行对照运行。

---

## 🏗️ 顶层架构核心设计思路

### 1. 不再手搓“状态机 + JsonSchema 路由表”
* **以前 `v3` 怎么玩**：自己写 `OrchestratorGraph` 和一堆 `Edge` 条件边，每次逼大模型吐一个带 `action` 字段的 JSON，再用 Java 的 `if-else` 决定去 `planner`、`clarify`、`subAgent` 还是 `finish`。一旦 JSON 少个括号就解析炸裂，而且一轮只能串行派一个专家。
* **现在 `v6` 怎么玩**：请一个官方封装好的大管家 **`HarnessAgent`**，把「调哪个工具、什么时候继续想、什么时候总结回答」完全交给大模型原生的 **Tool Calling（函数调用）** 机制去自动循环：
  * 还要查资料/改行程 → 模型主动发起工具调用，框架执行完把结果喂回大脑进入下一轮；
  * 信息够了/要向用户反问 → 模型不再调工具，直接输出文本，循环自动结束。

### 2. 一套监控探头收口全部可观测能力（告别 `ThreadLocal` 脏埋点）
`v1~v3` 时期到处散落 `AgentMDC.setXxx()`，既容易漏设，又在异步线程池切换时容易丢失。`v6` 直接利用 AgentScope 的全局事件机制（`Hook`）：只要管家开始思考、调工具、结束或报错，全部统一回调到 **`ObservabilityHook`**，一次性收口 **Jaeger 链路标签、耗时/Token 统计、以及前端 SSE 进度吐字**。

### 3. 三层身份模型保持完全对齐
沿用 `v5.4` 确定下来的三层隔离规范，并放进 AgentScope 每次请求随身携带的 `RuntimeContext`（不再依赖 `ThreadLocal`）：
* **用户层 `user_id`**：Controller 从登录态取出，隔离不同用户记忆与数据库 RLS 权限；
* **窗口层 `session_id`**：默认 `session_001`，隔离左栏不同对话窗口的上下文与行程单；
* **轮次层 `chat_id`**：每次提问先往 `user_chat_history` 开一轮拿自增主键，绑定这一轮产出的待定行程方案。

### 4. 全链路运行时拓扑（从上至下）
```text
前端请求 GET /api/aiagent/chat/stream/v6
  ➔ 1. TravelAgentController（入口保安 & 急停登记）
        取登录 userId + 窗口 sessionId，把后端流订阅与 SSE 水龙头放进 AgentSessionRegistry（支持 /chat/stop 随停）
  ➔ 2. HarnessTravelEngine（v6 总入口）
        在 user_chat_history 开一轮拿 chatId；把 (userId, sessionId, chatId, traceId) 塞进请求随身背包 RuntimeContext
  ➔ 3. 交给阿里管家 HarnessAgent 自动跑循环（支持持久化记忆与多专家协同）：
        ├── 大脑思考（AgentScopeModelFactory 提供的 DeepSeek 流式主模型 + 非流式压缩/子专家模型）
        ├── 持久化记忆与上下文压缩（MemoryConfig + CompactionConfig + JsonFileAgentStateStore 落盘至工作区目录，不污染 C 盘）
        ├── 按需委派 6 大专家（TravelSubagentCatalog via agent_spawn/agent_send）：
        │     ├── WeatherAgent / FoodAgent / HotelAgent / RouteAgent / EntertainmentAgent（复用 SpringAiToolBridge + TravelRagTool）
        │     └── UserTravelTaskAgent（复用 TravelTaskToolAdapter，按 injected current_chat_id + RLS 读写行程库）
        └── 全程旁观（ObservabilityHook 通过 activeSubagentSpans 栈追踪父子链路，过滤子专家正文，向前端吐 🧠/🛠️/📋/✅ 进度行）
  ➔ 4. 本轮收尾：
        若发现行程清单被修改成功，末尾追加 __EVENT__:TASKS_UPDATED 通知前端自动弹窗刷新，并更新 user_chat_history 结束轮次
```

---

## 🛠️ 基于主流程，从下至上的组件与类设计（共 9 个核心类）

实现思路按照 **“先备工具、RAG 与背包 → 再配模型 → 再装监控探头与 6 大专家目录 → 最后总装进引擎”** 的顺序从下往上写：

### 🧩 第一步：先造「随身背包」和「两套工具适配器」
1. **随身身份卡 —— `TravelRunScope`（`com.travel.aiagent.v6.tool`）**
   * 一个轻量 `record`，只装 4 个值：`userId`、`sessionId`、`chatId`、`traceId`。
   * **用来干嘛**：替代以前脆弱的 `ThreadLocal AgentMDC`。它被塞进 `RuntimeContext` 跟着请求与 `agent_spawn` 子专家一起跑，不管异步切到哪个线程，工具和监控都能安全取出当前是谁、在哪个窗口、第几轮。
2. **行程工具翻译官 —— `TravelTaskToolAdapter`（`com.travel.aiagent.v6.tool`）**
   * 以前 `TravelTaskTools` 用的是 Spring AI 的 `@Tool`，AgentScope 不认识。
   * **用来干嘛**：给查清单（`queryTravelTasks`）、整稿替换待办（`replacePendingTasks`）、改状态（`updateTravelTaskStatus`）、删行程（`deleteTravelTask`）换上 AgentScope 认识的 `@Tool` 注解，底层**原封不动复用**原来的 `TravelTaskReadExecutor`（JSqlParser 校验 + 只读视图）和 `TravelTaskRepository`（RLS 写库）。
3. **既有工具万能桥接器 —— `SpringAiToolBridge` & 本地知识库桥接 —— `TravelRagTool`（`com.travel.aiagent.v6.tool`）**
   * **用来干嘛**：`SpringAiToolBridge` 直接通过反射把 `hub-tools` 里现成的天气、餐厅、酒店、路线、机票、高德 POI、景点娱乐、Tavily 搜索工具的 `@Tool` / `@ToolParam` 零复制翻译成 AgentScope `AgentTool`（需保留 `-parameters` 编译期参数名）；`TravelRagTool` 则按 `searchTravelKnowledge` `@Tool` 对外暴露本地 `PdfRagChannel` 向量检索能力（无数据库或未配置时降级返回空提示，不阻断主流程）。

### 🔌 第二步：再接好大模型电源
4. **模型接线盒 —— `AgentScopeModelFactory`（`com.travel.aiagent.v6.config`）**
   * **用来干嘛**：读取现有 `application-dev.yml` 里的模型池（优先读 `agent-model.v6`，没有就兜底读 `agent-model.planner`），组装并缓存 AgentScope 用的流式主控模型与阻塞压缩/子专家模型；遇到 DeepSeek 自动切 `DeepSeekFormatter` 并关掉不支持的原生结构化输出开关。

### 📡 第三步：装上小账本、全局监控探头与 6 大专家目录
5. **单次请求小账本 —— `ObservabilityRunState`（`com.travel.aiagent.v6.hook`）**
   * **用来干嘛**：每次请求新建一个，除了记录思考轮次、累计主从 Token、调用过的工具与 `tasksMutated` 标记，还用 `activeSubagentSpans` 堆栈维护父子嵌套周期，确保子专家结束时**不会**误关掉父级 `rootSpan` 与前端进度流。
6. **全局监控探头 —— `ObservabilityHook`（`com.travel.aiagent.v6.hook`）**
   * **用来干嘛**：同时挂在主控 `HarnessAgent` 和 6 个子专家身上的统一事件监听器：
     * 主控开启/闭合 Micrometer / Jaeger `rootSpan`；子专家启动/结束则嵌套记为 `Subagent.<name>` 子 Span，并向前端推送 `📋 委派专家: xxx`、`✅ 专家 xxx 处理完毕` 进度条（匹配前端 `PROGRESS_LINE_RE`）；
     * 向前端推 `🧠 第 X 轮思考中...`、`🛠️ 调用工具: xxx`、`✅ xxx 处理完毕`；
     * 一旦看到 `replacePendingTasks` / `updateTravelTaskStatus` / `deleteTravelTask` 成功执行，就去小账本把 `tasksMutated` 标为 `true`。
7. **垂直专家目录 —— `TravelSubagentCatalog`（`com.travel.aiagent.v6.agent`）**
   * **用来干嘛**：按 `WeatherAgent`、`FoodAgent`、`HotelAgent`、`RouteAgent`、`EntertainmentAgent`、`UserTravelTaskAgent` 六大专家拆出各自独立的 `Toolkit`（互不越权）与精简角色指令，并通过 `HarnessAgent.Builder.subagentFactory(...)` 挂载成可并发 `agent_spawn` / `agent_send` 的子 `ReActAgent`。

### 👑 第四步：总装成对外发动机
8. **v6 引擎总装厂 —— `HarnessTravelEngine`（`com.travel.aiagent.v6`）**
   * **用来干嘛**：替代 `v3` 的 `OrchestratorGraphAgent` + 一整套 Graph 组件。内部通过 `HarnessAgent.builder()` 把 **模型 + 上述 6 大专家 + `ObservabilityHook` + 上下文压缩（`CompactionConfig`）+ 持久化记忆（`MemoryConfig` + `JsonFileAgentStateStore` 写入 `${user.dir}/temp/v6-workspace/state`）** 拧成一台发动机，关闭本地文件/Shell/Web 工具防误操作，并在每轮用户消息前缀注入 `current_chat_id` 方便排查历史轮次，同时过滤子专家流式正文增量只把主控正文透传给前端；对外暴露 `executeStream(...)` 供 `TravelAgentController` 的 `/chat/stream/v6` 调用。

### 🖥️ 第五步：接入前端同台对比
9. **前端版本切换 —— `frontend/index.html`**
   * **用来干嘛**：在版本选择器中新增 **`v6 · AgentScope`**（对应 `/api/aiagent/chat/stream/v6`），并与 `v3` 共用同一套 `/chat/stop` 中断按钮与 `__EVENT__:TASKS_UPDATED` 行程清单弹窗，支持一键同台对比响应链路与速度。

---

## 🚨 当前实现进度与后续演进

### Step 0 + Step 1 + Step 2 已全部落地
1. **依赖兼容性与参数名编译期保障**：在同一套 Spring Boot `3.5.14` 容器里，AgentScope `2.0.5` 与现有 `v3`（Spring AI Alibaba / MCP / PGVector）及 Jaeger OTel 导出共存无冲突；根 POM 与 `hub-tools` 已显式启用 `<parameters>true</parameters>` 保障 `@ToolParam` 参数反射不退化为 `arg0`。
2. **原生记忆与多专家全链路打通**：主控 `HarnessAgent` 通过 `JsonFileAgentStateStore` 在工程目录（`temp/v6-workspace/state`）按 `userId + sessionId` 持久化会话与长期记忆（不写 C 盘），配合 `SpringAiToolBridge` / `TravelRagTool` / `TravelSubagentCatalog` / `ObservabilityHook` 实现父子嵌套链路观测、`current_chat_id` 透传、前端 `v6` 卡片切换与 `/chat/stop` 中断，`v0~v3` 历史代码完整保留未受污染。

### 后续按需扩展项（Phase 3 可选增强）
1. **结构化落库日志 `LlmCallLogService` 对接**：按需在 `ObservabilityHook.onPostCall` 把每次主/从推理耗时与 Token 明细异步写入 `llm_call_log` 表，补齐运营台账。
2. **结构化行程草案 `StructuredOutput`**：视深测稳定性，考虑将子专家/终稿约束校验与 AgentScope 原生结构化输出对齐。
