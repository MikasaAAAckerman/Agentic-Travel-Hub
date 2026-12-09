package com.travel.aiagent.v3.node;

import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.constant.GraphStateKey;
import com.travel.aiagent.common.constant.PlanActionEnum;
import com.travel.aiagent.common.core.constraint.AuditResult;
import com.travel.aiagent.common.core.constraint.ConstraintAuditor;
import com.travel.aiagent.common.core.constraint.ConstraintStore;
import com.travel.aiagent.common.core.planner.PlannerService;
import com.travel.aiagent.common.domain.PlanDetailVO;
import com.travel.aiagent.common.domain.SubAgentOutput;
import com.travel.aiagent.common.domain.constraint.ConstraintSet;
import com.travel.aiagent.common.domain.prompt.SystemPrompt;
import com.travel.aiagent.common.memory.PlannerContextVO;
import com.travel.aiagent.common.memory.RoundContextService;
import com.travel.aiagent.common.memory.RoundMemory;
import com.travel.aiagent.common.memory.RoundVO;
import com.travel.aiagent.common.memory.ShortTermMemory;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.common.utils.AgentMDC;
import com.travel.aiagent.v3.agents.BaseTravelGraphAgent;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Graph 模式 Node初始化类
 */
@Service
@Slf4j
public class OrchestratorGraphNode {

    @Resource
    private PlannerService plannerService;

    @Resource
    private Map<String, BaseTravelGraphAgent> subGraphAgentsMap;

    @Resource
    private ShortTermMemory shortTermMemory;

    @Resource
    private RoundMemory roundMemory;

    @Resource
    private RoundContextService roundContextService;

    @Resource
    private AgentSessionRegistry agentSessionRegistry;

    @Resource
    private ConstraintStore constraintStore;

    @Resource
    private ConstraintAuditor constraintAuditor;

    @Resource
    private AgentMetrics agentMetrics;

    /**
     * 调度者Agent视角中，将用户输入转为计划的node
     */
    public AsyncNodeAction plannerNode() {
        NodeAction action = state -> {
            String userInput = state.value(GraphStateKey.USER_INPUT.getKey(), "");
            String userId = state.value(GraphStateKey.USER_ID.getKey(), "");
            String sessionId = state.value(GraphStateKey.SESSION_ID.getKey(), "");
            Integer loopTimes = state.value(GraphStateKey.LOOP_TIMES.getKey(), 0);
            String traceId = state.value(GraphStateKey.TRACE_ID.getKey(), "");

            // 从 Graph State 恢复前端传入的 traceId，跨线程穿透，保证 LLM 调用日志能关联
            if (traceId != null && !traceId.isBlank()) {
                AgentMDC.setTraceId(traceId);
            }
            AgentMDC.setEventType(AgentEventType.ORCHESTRATOR_ROUND.getType());
            AgentMDC.setRound(loopTimes);

            // 停止检查点①：用户已点停止 → 不再调 LLM，直接 FINISH 优雅退出（dispose 兜底失效时的双保险）
            if (agentSessionRegistry.isCancelled(traceId)) {
                log.info("[V3] 会话已被用户停止，planner 直接退出 | traceId={}", traceId);
                Map<String, Object> cancelMap = new HashMap<>();
                cancelMap.put(GraphStateKey.ACTION.getKey(), PlanActionEnum.FINISH.getType());
                cancelMap.put(GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), "（用户已停止本次规划）");
                cancelMap.put(GraphStateKey.LOOP_TIMES.getKey(), loopTimes + 1);
                return cancelMap;
            }

            log.info("[V3] Orchestrator planner 节点 | 第{}轮调度", loopTimes);

            StringBuilder subAgentDescriptionBuilder = new StringBuilder();
            for (String key : subGraphAgentsMap.keySet()) {
                subAgentDescriptionBuilder.append(key + ": " + subGraphAgentsMap.get(key).description() + ";\n");
            }
            String systemPrompt = SystemPrompt.buildOrchestratorSystemPrompt(subAgentDescriptionBuilder.toString());

            // 第一套对话级记忆：摘要（越早的历史）+ 历史原文 + 本轮执行结果，三者各归其位
            RoundContextService.PlannerMemory memory = roundContextService.loadPlannerMemory(userId, sessionId);
            PlannerContextVO plannerContext = PlannerContextVO.builder()
                    // ① 跨会话稳定偏好：暂无生产者，先留空（null 不序列化）
                    .historySummary(memory.historySummary())          // ② 早期历史压缩摘要
                    .recentRounds(memory.recentRounds())              // ③ 近期历史原文（未压缩，不含本轮）
                    .userInput(userInput)                             // ④ 本轮输入
                    .currentSubAgentResults(memory.currentSubAgentResults())  // ⑤ 本轮已派发结果
                    .build();
            PlanDetailVO planDetailVO = plannerService.doOrchestratorAgentPlan(plannerContext, systemPrompt);

            // 一步抽取：约束随这次 Planner 调用一起返回，这里只做归一化 + 版本化（不再调模型）。
            // state 里以 JSON 字符串保存，防止 JacksonStateSerializer 检查点克隆时 List<GlobalConstraint> 退化成 LinkedHashMap。
            ConstraintSet constraints = ConstraintSet.fromState(state, GraphStateKey.GLOBAL_CONSTRAINTS.getKey());
            if (constraints == null) {
                constraints = constraintStore.merge(userId, sessionId, userInput, planDetailVO.getConstraints());
                if (log.isDebugEnabled()) {
                    log.debug("[SSoT] 本轮约束（归一化后）:\n{}", constraintStore.describe(constraints));
                }
            }

            // 获取计划后的结果，扔进GraphState中，交给Edge判断进到哪个节点
            Map<String, Object> resultMap = new HashMap<>();
            resultMap.put(GraphStateKey.ACTION.getKey(), planDetailVO.getAction());
            resultMap.put(GraphStateKey.SUB_AGENT_NAME.getKey(), planDetailVO.getSubAgentName());
            resultMap.put(GraphStateKey.ORCHESTRATOR_AGENT_PLAN_DETAIL.getKey(), planDetailVO.getPlanDetail());
            resultMap.put(GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), planDetailVO.getConclusion());
            resultMap.put(GraphStateKey.LOOP_TIMES.getKey(), loopTimes + 1);
            resultMap.put(GraphStateKey.GLOBAL_CONSTRAINTS.getKey(), constraints.toJson());

            if ("SUB_AGENT_CALL".equals(planDetailVO.getAction())) {
                AgentMDC.setEventType(AgentEventType.TASK_DISPATCH.getType());
                AgentMDC.setSubAgentName(planDetailVO.getSubAgentName());
            } else {
                AgentMDC.setEventType(AgentEventType.ORCHESTRATOR_FINISH.getType());
            }

            AgentMDC.clearContentContext();
            return resultMap;
        };
        return AsyncNodeAction.node_async(action);
    }

    /**
     * 调度者Agent中，将分步计划交给subAgent执行的node
     */
    public AsyncNodeAction subAgentNode(BaseTravelGraphAgent baseTravelGraphAgent) {
        NodeAction action = state -> {
            String planDetail = state.value(GraphStateKey.ORCHESTRATOR_AGENT_PLAN_DETAIL.getKey(), "");
            String userId = state.value(GraphStateKey.USER_ID.getKey(), "");
            String sessionId = state.value(GraphStateKey.SESSION_ID.getKey(), "");
            Long chatId = state.value(GraphStateKey.CHAT_ID.getKey(), 0L);
            String subAgentName = state.value(GraphStateKey.SUB_AGENT_NAME.getKey(), "");
            String traceId = state.value(GraphStateKey.TRACE_ID.getKey(), "");

            AgentMDC.setSubAgentName(subAgentName);
            AgentMDC.setEventType(AgentEventType.AGENT_INVOKE.getType());

            // 停止检查点②：dispose 与子图启动之间的间隙 → 不派发子任务（避免白跑一轮子图）
            if (agentSessionRegistry.isCancelled(traceId)) {
                log.info("[V3] 会话已被用户停止，跳过子任务派发 | traceId={} | subAgent={}", traceId, subAgentName);
                return Map.of();
            }

            log.info("[V3] {} 开始执行 | plan={}", baseTravelGraphAgent.name(), planDetail);

            // 下行：全量约束，不按领域筛选。
            ConstraintSet constraints = ConstraintSet.fromState(state, GraphStateKey.GLOBAL_CONSTRAINTS.getKey());
            if (constraints == null) {
                constraints = ConstraintSet.empty();
            }

            long auditStart = System.currentTimeMillis();
            SubAgentOutput output = baseTravelGraphAgent.execute(
                    planDetail, constraints, userId, sessionId, chatId, traceId, null);
            String result = output.conclusion();

            // 上行对账（后置）：仅对参与全局约束治理的专家执行（工具账本类专家走轻态隔离）。
            if (baseTravelGraphAgent.requiresConstraintGovernance() && !constraints.isEmpty()) {
                AuditResult audit = constraintAuditor.audit(constraints, output.receipt());
                agentMetrics.recordConstraintAudit(audit, System.currentTimeMillis() - auditStart);
                output.receipt().verdicts().forEach(v ->
                        agentMetrics.recordConstraintVerdict(v.status().name()));
                if (!audit.findings().isEmpty()) {
                    log.warn("[V3] 约束对账未通过 | subAgent={} | {} | findings={}",
                            subAgentName, audit.summary(), audit.findings());
                } else {
                    log.info("[V3] 约束对账通过 | subAgent={} | 约束 {} 条 | 裁决 {} 条",
                            subAgentName, constraints.items().size(), output.receipt().verdicts().size());
                }
            }

            // 写入 orchestrator 记忆（RoundMemory 当前轮）：下轮 planner 能看到本轮 subAgent 的执行结果
            roundMemory.recordSubAgentResult(userId, sessionId, subAgentName, result);
            // 旧轨 String 记忆保留（overMaxLoopTimes 收尾仍依赖；清理时机由主人定）
            shortTermMemory.addAgentTalking(userId, sessionId, subAgentName + " 执行完成，结论：" + result);

            AgentMDC.setEventType(AgentEventType.AGENT_FINISH.getType());
            AgentMDC.setWorkerConclusion(result);
            log.info("[V3] {} 执行完成 | result={}", baseTravelGraphAgent.name(), result);

            AgentMDC.clearContentContext();
            return Map.of();
        };
        return AsyncNodeAction.node_async(action);
    }

    /**
     * 调度者Agent中，需要用户补充信息时走此节点
     */
    public AsyncNodeAction clarifyNode() {
        NodeAction action = state -> {
            log.info("[V3] clarify 节点");
            return Map.of();
        };
        return AsyncNodeAction.node_async(action);
    }

    /**
     * 调度者Agent中，执行完所有的计划后，总结结论返回给前端的node
     */
    public AsyncNodeAction finishNode() {
        NodeAction action = state -> {
            log.info("[V3] finish 节点");
            return Map.of();
        };
        return AsyncNodeAction.node_async(action);
    }

    /**
     * 编排者超过最大调度轮次时收尾：把ShortTermMemory累积的结论拼成最终回复
     */
    public AsyncNodeAction overMaxLoopTimes() {
        NodeAction action = state -> {

            String userId = state.value(GraphStateKey.USER_ID.getKey(), "");
            String sessionId = state.value(GraphStateKey.SESSION_ID.getKey(), "");
            log.warn("[V3] Orchestrator 触及最大调度轮次，进入 overMaxLoopTimes 收尾");

            String memory = shortTermMemory.getMemoryByUserIdAndSessionId(userId, sessionId);
            String conclusion;
            if (memory.isBlank() || "暂无对话记忆，这是你们的初次对话".equals(memory)) {
                conclusion = "抱歉喵，任务规划超过最大轮次，未能完成全部规划，请简化需求后重试~";
            } else {
                conclusion = memory;
            }

            Map<String, Object> delta = new HashMap<>();
            delta.put(GraphStateKey.ORCHESTRATOR_AGENT_CONCLUSION.getKey(), conclusion);
            return delta;
        };
        return AsyncNodeAction.node_async(action);
    }
}
