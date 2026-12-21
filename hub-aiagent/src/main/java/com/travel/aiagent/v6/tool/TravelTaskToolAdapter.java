package com.travel.aiagent.v6.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.task.TravelTaskReadExecutor;
import com.travel.aiagent.task.TravelTaskRepository;
import com.travel.aiagent.v6.grounding.ConstraintStore;
import com.travel.aiagent.v6.grounding.BudgetTool;
import com.travel.aiagent.v6.grounding.GovernanceLog;
import com.travel.aiagent.v6.grounding.PlanConstraints;
import com.travel.aiagent.v6.grounding.EvidenceRegistry;
import com.travel.aiagent.v6.hook.ObservabilityRunState;
import com.travel.aiagent.v6.hook.V6MdcScope;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 基于 {@link TravelTaskReadExecutor} 与 {@link TravelTaskRepository} 封装的 AgentScope {@code @Tool} 适配器：
 * 身份与会话隔离边界严格从 {@link RuntimeContext} 解析，不读取 {@code ThreadLocal}。
 */
@Component
public class TravelTaskToolAdapter {

    private static final String QUERY = "queryTravelTasks";
    private static final String REPLACE = "replacePendingTasks";
    private static final String UPDATE = "updateTravelTaskStatus";
    private static final String DELETE = "deleteTravelTask";
    private static final String UPDATED = "UPDATED";

    private final TravelTaskReadExecutor readExecutor;
    private final TravelTaskRepository repository;
    private final ObjectMapper objectMapper;

    public TravelTaskToolAdapter(TravelTaskReadExecutor readExecutor,
                                 TravelTaskRepository repository,
                                 ObjectMapper objectMapper) {
        this.readExecutor = readExecutor;
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @Tool(
            name = QUERY,
            description = "查询当前用户、当前对话窗口的行程清单。只允许一条 SELECT，且只能查视图 v_travel_task_detail_safe（列：id, chat_id, seq, destination, planned_date, status, detail_text, created_at, updated_at）。不要自己写 user_id 或 session_id 条件，服务端会强制加上。不要 SELECT *。"
    )
    public String queryTravelTasks(
            @ToolParam(name = "sql", description = "一条 PostgreSQL SELECT，查询 v_travel_task_detail_safe") String sql,
            RuntimeContext runtimeContext, Agent agent) {
        try (V6MdcScope ignored = V6MdcScope.openForTool(runtimeContext, agent, QUERY)) {
            return queryTravelTasks(sql, runtimeContext);
        }
    }

    public String queryTravelTasks(String sql, RuntimeContext runtimeContext) {
        TravelRunScope scope = TravelRunScope.fromRuntimeContext(runtimeContext);
        try {
            String rows = readExecutor.query(sql, scope.userId(), scope.sessionId());
            return EvidenceRegistry.attach(runtimeContext, QUERY, EvidenceRegistry.Kind.TASK_QUERY, rows, rows);
        } catch (RuntimeException exception) {
            return "查询被拒绝：" + exception.getMessage();
        }
    }

    @Tool(
            name = REPLACE,
            description = "用定稿清单替换当前窗口全部 PENDING 草案，并关联本轮 chat_id。不改 ACCEPTED、REJECTED、VISITED。details 可以是空数组。"
    )
    public ToolResultBlock replacePendingTasks(
            @ToolParam(name = "tasksJson", description = "JSON 数组，元素含 destination、plannedDate、details:[{poiName,detailSummary,rawSource}]。" + BudgetTool.FORMAT) String tasksJson,
            RuntimeContext runtimeContext, Agent agent) {
        try (V6MdcScope ignored = V6MdcScope.openForTool(runtimeContext, agent, REPLACE)) {
            String result = replacePendingTasks(tasksJson, runtimeContext);
            return result.startsWith("替换失败") ? ToolResultBlock.error(result) : ToolResultBlock.text(result);
        }
    }

    public String replacePendingTasks(String tasksJson, RuntimeContext runtimeContext) {
        TravelRunScope scope = TravelRunScope.fromRuntimeContext(runtimeContext);
        GovernanceLog audit = GovernanceLog.from(runtimeContext);
        audit.info("replacePendingTasks | 开始整稿写前校验，尚未修改旧草案");
        String stage = "解析清单";
        try {
            List<Map<String, Object>> raw = objectMapper.readValue(tasksJson, new TypeReference<>() {
            });
            List<TravelTaskRepository.TaskDraft> drafts = new ArrayList<>();
            for (Map<String, Object> item : raw) {
                String destination = trimToNull(item.get("destination"));
                if (destination == null) {
                    audit.info("replacePendingTasks | 拦截 | 第{}项缺少 destination", drafts.size() + 1);
                    return "替换失败：每一项都要有 destination";
                }
                drafts.add(new TravelTaskRepository.TaskDraft(
                        destination,
                        trimToNull(item.get("plannedDate")),
                        detailsOf(item.get("details"))));
            }
            ConstraintStore constraints = runtimeContext.get(ConstraintStore.class);
            stage = "日期及预算校验";
            if (constraints != null) {
                ConstraintStore.Check check = constraints.check(drafts, audit);
                audit.info("replacePendingTasks | TRAVEL_DATES | {} | 条数={} | {}", check.status(), drafts.size(),
                        check.blocked() ? "整批拦截，反馈专家：" + check.feedback() :
                                check.status() == ConstraintStore.Status.PASS ? "日期合规，进入预算检查" : "无适用日期范围，跳过");
                if (check.blocked()) {
                    return "替换失败：" + check.status() + " " + check.feedback();
                }
            }
            var budget = BudgetTool.check(tasksJson, runtimeContext.get(PlanConstraints.class), audit, "replacePendingTasks 写前复算");
            if (!budget.allowed()) return "替换失败：" + budget.message();
            stage = "执行替换";
            audit.info("replacePendingTasks | 适用规则未发现阻断项，放行至仓库");
            int count = repository.replacePending(
                    scope.userId(),
                    scope.sessionId(),
                    scope.chatId(),
                    scope.traceId(),
                    drafts);
            // 数量仅表示新插入的草案数，空清单也可能已删除旧草案。
            markTasksMutated(runtimeContext);
            audit.info("replacePendingTasks | 仓库替换成功 | 新增草案={}条", count);
            return EvidenceRegistry.attach(runtimeContext, REPLACE, EvidenceRegistry.Kind.WRITE_RECEIPT, count,
                    "已替换当前窗口的待接受草案，共 " + count + " 条。已接受、已拒绝、已去过的记录没有改动。");
        } catch (Exception exception) {
            audit.info("replacePendingTasks | 失败阶段={} | 异常类型={}", stage, exception.getClass().getSimpleName());
            return "替换失败：" + exception.getMessage();
        }
    }

    @Tool(
            name = UPDATE,
            description = "修改当前窗口一条行程的状态。status 只能是 PENDING、ACCEPTED、REJECTED、VISITED。taskId 和 destination 至少给一个。同名多条时不要猜，把候选交给用户确认。"
    )
    public String updateTravelTaskStatus(
            @ToolParam(name = "taskId", required = false, description = "行程 id，不知道就传空字符串") String taskId,
            @ToolParam(name = "destination", required = false, description = "地点名，不知道 id 时用它") String destination,
            @ToolParam(name = "status", description = "PENDING、ACCEPTED、REJECTED 或 VISITED") String status,
            RuntimeContext runtimeContext, Agent agent) {
        try (V6MdcScope ignored = V6MdcScope.openForTool(runtimeContext, agent, UPDATE)) {
            return updateTravelTaskStatus(taskId, destination, status, runtimeContext);
        }
    }

    public String updateTravelTaskStatus(String taskId, String destination, String status, RuntimeContext runtimeContext) {
        TravelRunScope scope = TravelRunScope.fromRuntimeContext(runtimeContext);
        Long parsedId = parseId(taskId);
        String cleanDestination = blankToNull(destination);
        if (parsedId == null && cleanDestination == null) {
            return "改状态失败：要给 taskId 或地点名";
        }
        TravelTaskRepository.StatusChange change = repository.changeStatus(
                scope.userId(),
                scope.sessionId(),
                parsedId,
                cleanDestination,
                status == null ? "" : status.trim());
        return handleChange(change, runtimeContext, UPDATE);
    }

    @Tool(
            name = DELETE,
            description = "删除当前窗口一条行程及其子项。taskId 和 destination 至少给一个。同名多条时不要猜。"
    )
    public String deleteTravelTask(
            @ToolParam(name = "taskId", required = false, description = "行程 id，不知道就传空字符串") String taskId,
            @ToolParam(name = "destination", required = false, description = "地点名") String destination,
            RuntimeContext runtimeContext, Agent agent) {
        try (V6MdcScope ignored = V6MdcScope.openForTool(runtimeContext, agent, DELETE)) {
            return deleteTravelTask(taskId, destination, runtimeContext);
        }
    }

    public String deleteTravelTask(String taskId, String destination, RuntimeContext runtimeContext) {
        TravelRunScope scope = TravelRunScope.fromRuntimeContext(runtimeContext);
        Long parsedId = parseId(taskId);
        String cleanDestination = blankToNull(destination);
        if (parsedId == null && cleanDestination == null) {
            return "删除失败：要给 taskId 或地点名";
        }
        TravelTaskRepository.StatusChange change = repository.delete(
                scope.userId(),
                scope.sessionId(),
                parsedId,
                cleanDestination);
        return handleChange(change, runtimeContext, DELETE);
    }

    private List<TravelTaskRepository.DetailDraft> detailsOf(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<TravelTaskRepository.DetailDraft> details = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                String poiName = trimToNull(map.get("poiName"));
                if (poiName == null) {
                    continue;
                }
                details.add(new TravelTaskRepository.DetailDraft(
                        poiName,
                        trimToNull(map.get("detailSummary")),
                        trimToNull(map.get("rawSource"))));
            }
        }
        return details;
    }

    private static void markTasksMutated(RuntimeContext context) {
        ObservabilityRunState state = context.get(ObservabilityRunState.class);
        if (state != null) {
            state.markTasksMutated();
        }
    }

    /** 修改与删除均以仓库的结构化结果为准，不依赖返回给模型的文案。 */
    private static String handleChange(TravelTaskRepository.StatusChange change, RuntimeContext context, String tool) {
        if (UPDATED.equals(change.kind())) {
            markTasksMutated(context);
            return EvidenceRegistry.attach(context, tool, EvidenceRegistry.Kind.WRITE_RECEIPT, change, change.message());
        }
        if (!change.needsClarify()) {
            return change.message();
        }
        StringBuilder text = new StringBuilder("需要用户确认，匹配到多条：");
        for (TravelTaskRepository.TravelTaskRow row : change.candidates()) {
            text.append("\n- id=").append(row.id())
                    .append("，地点=").append(row.destination())
                    .append("，状态=").append(row.status());
        }
        return text.toString();
    }

    private static Long parseId(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(taskId.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static String trimToNull(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
