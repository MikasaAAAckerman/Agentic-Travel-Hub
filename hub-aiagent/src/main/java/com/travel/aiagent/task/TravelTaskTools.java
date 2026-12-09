package com.travel.aiagent.task;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.common.core.worker.FixedToolProvider;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 只给清单专家的 worker 挂载。不实现 {@code IAgentTool}，而是实现 {@link FixedToolProvider}，
 * 因此不会进全局工具召回。
 */
@Component
public class TravelTaskTools implements FixedToolProvider {

    public static final String GROUP_NAME = "UserTravelTaskAgent";

    private final TravelTaskReadExecutor readExecutor;
    private final TravelTaskRepository repository;
    private final ObjectMapper objectMapper;

    public TravelTaskTools(TravelTaskReadExecutor readExecutor,
                           TravelTaskRepository repository,
                           ObjectMapper objectMapper) {
        this.readExecutor = readExecutor;
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @Override
    public String groupName() {
        return GROUP_NAME;
    }

    @Override
    public Object toolBean() {
        return this;
    }

    @Tool(description = "查询当前用户、当前对话窗口的行程清单。只允许一条 SELECT，且只能查视图 v_travel_task_detail_safe（列：id, chat_id, seq, destination, planned_date, status, detail_text, created_at, updated_at）。不要自己写 user_id 或 session_id 条件，服务端会强制加上。不要 SELECT *。")
    public String queryTravelTasks(
            @ToolParam(description = "一条 PostgreSQL SELECT，查询 v_travel_task_detail_safe") String sql,
            ToolContext toolContext) {
        try {
            return readExecutor.query(sql, userId(toolContext), sessionId(toolContext));
        } catch (RuntimeException exception) {
            return "查询被拒绝：" + exception.getMessage();
        }
    }

    @Tool(description = "用定稿清单替换当前窗口全部 PENDING 草案，并关联本轮 chat_id。不改 ACCEPTED、REJECTED、VISITED。details 可以是空数组。")
    public String replacePendingTasks(
            @ToolParam(description = "JSON 数组，元素含 destination、plannedDate、details:[{poiName,detailSummary,rawSource}]") String tasksJson,
            ToolContext toolContext) {
        try {
            List<Map<String, Object>> raw = objectMapper.readValue(tasksJson, new TypeReference<>() {
            });
            List<TravelTaskRepository.TaskDraft> drafts = new ArrayList<>();
            for (Map<String, Object> item : raw) {
                String destination = string(item.get("destination"));
                if (destination == null) {
                    return "替换失败：每一项都要有 destination";
                }
                drafts.add(new TravelTaskRepository.TaskDraft(
                        destination,
                        string(item.get("plannedDate")),
                        detailsOf(item.get("details"))));
            }
            int count = repository.replacePending(
                    userId(toolContext), sessionId(toolContext), chatId(toolContext), traceId(toolContext), drafts);
            return "已替换当前窗口的待接受草案，共 " + count + " 条。已接受、已拒绝、已去过的记录没有改动。";
        } catch (Exception exception) {
            return "替换失败：" + exception.getMessage();
        }
    }

    @Tool(description = "修改当前窗口一条行程的状态。status 只能是 PENDING、ACCEPTED、REJECTED、VISITED。taskId 和 destination 至少给一个。同名多条时不要猜，把候选交回调度者。")
    public String updateTravelTaskStatus(
            @ToolParam(description = "行程 id，不知道就传空字符串", required = false) String taskId,
            @ToolParam(description = "地点名，不知道 id 时用它", required = false) String destination,
            @ToolParam(description = "PENDING、ACCEPTED、REJECTED 或 VISITED") String status,
            ToolContext toolContext) {
        if (parseId(taskId) == null && blankToNull(destination) == null) {
            return "改状态失败：要给 taskId 或地点名";
        }
        TravelTaskRepository.StatusChange change = repository.changeStatus(
                userId(toolContext),
                sessionId(toolContext),
                parseId(taskId),
                blankToNull(destination),
                status == null ? "" : status.trim());
        return describe(change);
    }

    @Tool(description = "删除当前窗口一条行程及其子项。taskId 和 destination 至少给一个。同名多条时不要猜。")
    public String deleteTravelTask(
            @ToolParam(description = "行程 id，不知道就传空字符串", required = false) String taskId,
            @ToolParam(description = "地点名", required = false) String destination,
            ToolContext toolContext) {
        if (parseId(taskId) == null && blankToNull(destination) == null) {
            return "删除失败：要给 taskId 或地点名";
        }
        TravelTaskRepository.StatusChange change = repository.delete(
                userId(toolContext),
                sessionId(toolContext),
                parseId(taskId),
                blankToNull(destination));
        return describe(change);
    }

    private List<TravelTaskRepository.DetailDraft> detailsOf(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<TravelTaskRepository.DetailDraft> details = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                String poiName = string(map.get("poiName"));
                if (poiName == null) {
                    continue;
                }
                details.add(new TravelTaskRepository.DetailDraft(
                        poiName,
                        string(map.get("detailSummary")),
                        string(map.get("rawSource"))));
            }
        }
        return details;
    }

    private static String describe(TravelTaskRepository.StatusChange change) {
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

    private static String userId(ToolContext toolContext) {
        return required(toolContext, "userId");
    }

    private static String sessionId(ToolContext toolContext) {
        return required(toolContext, "sessionId");
    }

    private static Long chatId(ToolContext toolContext) {
        Object value = toolContext == null ? null : toolContext.getContext().get("chatId");
        if (value instanceof Number num) {
            long id = num.longValue();
            return id > 0 ? id : null;
        }
        return value == null ? null : parseId(value.toString());
    }

    private static String traceId(ToolContext toolContext) {
        Object value = toolContext.getContext().get("traceId");
        return value == null ? null : value.toString();
    }

    private static String required(ToolContext toolContext, String key) {
        Object value = toolContext == null ? null : toolContext.getContext().get(key);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalStateException("缺少服务端身份 " + key);
        }
        return value.toString();
    }

    private static Long parseId(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(taskId.trim());
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static String string(Object value) {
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
