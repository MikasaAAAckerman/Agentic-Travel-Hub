package com.travel.aiagent.v3.agents;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.fastjson2.JSON;
import com.travel.aiagent.common.constant.GraphStateKey;
import com.travel.aiagent.common.domain.SubAgentOutput;
import com.travel.aiagent.common.domain.constraint.ConstraintSet;
import com.travel.aiagent.common.domain.constraint.ConstraintVerdictBuffer;
import com.travel.aiagent.common.domain.constraint.Receipt;
import com.travel.aiagent.common.memory.ShortTermMemory;
import com.travel.aiagent.common.memory.SubAgentReActContextVO;
import com.travel.aiagent.v3.ITravelGraphAgent;
import com.travel.aiagent.v3.graph.SubAgentGraph;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 子 Agent 基类。
 *
 * <p>约束治理在这里只做两件事：把<b>只读快照</b>塞进 GraphState（全量，不筛选），
 * 以及把上一轮的回执捞出来交给 Orchestrator。
 * 它<b>不解释约束内容</b>，也不知道约束是什么领域。
 */
@Slf4j
public abstract class BaseTravelGraphAgent implements ITravelGraphAgent {

    private final CompiledGraph subGraph;

    @Resource
    private ShortTermMemory shortTermMemory;

    public BaseTravelGraphAgent(SubAgentGraph subAgentGraph) {
        this.subGraph = subAgentGraph.buildGraph();
    }

    @Override
    public abstract String name();

    @Override
    public abstract String description();

    /**
     * 本领域的静态执行规则 —— 纯 Prompt 文本，<b>不是约束数据</b>。
     *
     * <p>它由代码声明，不参与对账，也不进真源：它说的是"我自己该怎么干活"，
     * 而不是"用户要求了什么"。各垂直 Agent 按需 override。
     */
    protected String domainInstruction() {
        return "";
    }

    /** 子 Agent 自定义 Planner 系统提示词；返回 null/空则使用默认通用子 Planner 提示词 */
    protected String customPlannerSystemPrompt() {
        return null;
    }

    /** 子 Agent 自定义 Worker 系统提示词；返回 null/空则使用默认 TRAVEL_WORKER_SYSTEM_PROMPT */
    protected String customWorkerSystemPrompt() {
        return null;
    }

    /** 专属固定工具组名称；非空时 WorkerService 跳过全局 RAG 检索并仅使用该组工具 */
    protected String fixedToolGroup() {
        return null;
    }

    @Override
    public SubAgentOutput execute(String task, ConstraintSet constraints,
                                  String userId, String sessionId, Long chatId, String traceId, Consumer<String> progress) {

        ConstraintSet snapshot = (!requiresConstraintGovernance() || constraints == null)
                ? ConstraintSet.empty()
                : constraints;
        String instruction = domainInstruction() == null ? "" : domainInstruction().trim();

        Map<String, Object> init = new HashMap<>();
        init.put(GraphStateKey.USER_ID.getKey(), userId);
        init.put(GraphStateKey.SESSION_ID.getKey(), sessionId);
        init.put(GraphStateKey.CHAT_ID.getKey(), chatId != null ? chatId : 0L);
        init.put(GraphStateKey.LOOP_TIMES.getKey(), 0);
        init.put(GraphStateKey.SUB_AGENT_NAME.getKey(), name());
        init.put(GraphStateKey.ORCHESTRATOR_AGENT_PLAN_DETAIL.getKey(), task);
        init.put(GraphStateKey.TRACE_ID.getKey(), traceId);
        // 初始化子 Agent 的 ReAct 记忆：JSON 字符串进 GraphState，防多轮检查点克隆丢 TurnVO 类型
        init.put(GraphStateKey.SUB_AGENT_REACT_MEMORY.getKey(), SubAgentReActContextVO.builder()
                .orchestratorPlan(task)
                .turns(new ArrayList<>())
                .build()
                .toJson());
        // 下行：全量只读约束快照 + 本领域静态规则（同样 JSON 字符串化防 LinkedHashMap 退化）
        init.put(GraphStateKey.GLOBAL_CONSTRAINTS.getKey(), snapshot.toJson());
        init.put(GraphStateKey.DOMAIN_INSTRUCTION.getKey(), instruction);
        init.put(GraphStateKey.AUDIT_ERR.getKey(), "");
        init.put(GraphStateKey.CONSTRAINT_VERDICTS.getKey(), new ConstraintVerdictBuffer());
        if (customPlannerSystemPrompt() != null && !customPlannerSystemPrompt().isBlank()) {
            init.put(GraphStateKey.CUSTOM_PLANNER_PROMPT.getKey(), customPlannerSystemPrompt());
        }
        if (customWorkerSystemPrompt() != null && !customWorkerSystemPrompt().isBlank()) {
            init.put(GraphStateKey.CUSTOM_WORKER_PROMPT.getKey(), customWorkerSystemPrompt());
        }
        if (fixedToolGroup() != null && !fixedToolGroup().isBlank()) {
            init.put(GraphStateKey.FIXED_TOOL_GROUP.getKey(), fixedToolGroup());
        }

        log.info("[V3-Sub] {} 开始执行上游task {} | 约束 revision={} digest={} 条数={}",
                name(), task, snapshot.revision(), snapshot.digest(), snapshot.items().size());

        RunnableConfig runConfig = RunnableConfig.builder()
                .threadId("sub-" + name() + "-" + UUID.randomUUID())
                .build();
        Optional<OverAllState> result = subGraph.invoke(init, runConfig);
        String conclusion = result
                .map(s -> s.value(GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), ""))
                .orElse("");

        if (conclusion.isBlank()) {
            log.info("出现预料之外的场景，记录一下案发现场");
            log.info(" subAgentName -> {}", name());
            log.info(" all data -> {} ", JSON.toJSONString(result));
            conclusion = "当前agent无法获取到相关信息，请尝试重新调用，或跳过此步骤吧";
        }

        // 回执跨子图边界以 JSON 字符串传递（框架会隐式序列化对象，嵌套泛型会丢类型）
        String receiptJson = result
                .map(s -> s.value(GraphStateKey.CONSTRAINT_RECEIPT.getKey(), ""))
                .orElse("");
        Receipt receipt = Receipt.parse(receiptJson);

        return new SubAgentOutput(conclusion, receipt);
    }
}
