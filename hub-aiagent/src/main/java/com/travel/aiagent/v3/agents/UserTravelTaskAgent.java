package com.travel.aiagent.v3.agents;

import com.travel.aiagent.task.TravelTaskTools;
import com.travel.aiagent.v3.graph.SubAgentGraph;
import org.springframework.stereotype.Component;

/**
 * 当前聊天窗口的行程清单。注册进现有专家表，图会自己加节点。
 * 开启轻态约束隔离（免除全局旅游约束与回执审计），并通过统一 WorkerService 使用固定工具组。
 */
@Component
public class UserTravelTaskAgent extends BaseTravelGraphAgent {

    private static final String WORKER_SYSTEM_PROMPT = """
            你是行程清单执行器，只能使用本次提供的四个工具，严禁编造查询结果。
            - 查：queryTravelTasks。SQL 只准查视图 v_travel_task_detail_safe（列：id, chat_id, seq, destination, planned_date, status, detail_text, created_at, updated_at）。不要自己写 user_id 或 session_id 条件，服务端会自动注入；需要查更早轮次时可在 WHERE 中使用 chat_id < 当前轮次。禁止 SELECT *。
            - 记：replacePendingTasks，只在调度者明确给出定稿清单时调用。它会整稿替换当前对话窗口（session_id）的全部 PENDING 草案，不动已接受、已拒绝、已去过的行，并绑定当前轮次 chat_id。
            - 改：updateTravelTaskStatus。
            - 删：deleteTravelTask。
            如果工具返回「需要用户确认」「查询被拒绝」或报错信息，请在汇报中如实说明，不要自己挑一条或编造数据。
            """;

    public UserTravelTaskAgent(SubAgentGraph subAgentGraph) {
        super(subAgentGraph);
    }

    @Override
    public String name() {
        return TravelTaskTools.GROUP_NAME;
    }

    @Override
    public String description() {
        return "行程清单专家：查询、记下、修改或删除当前对话窗口（session_id）的行程。纯规划不要派。要记下新方案时，等其他专家都完成后再派，planDetail 只放定稿清单";
    }

    @Override
    public boolean requiresConstraintGovernance() {
        return false;
    }

    @Override
    protected String fixedToolGroup() {
        return TravelTaskTools.GROUP_NAME;
    }

    @Override
    protected String customWorkerSystemPrompt() {
        return WORKER_SYSTEM_PROMPT;
    }

    @Override
    protected String domainInstruction() {
        return "只处理当前对话窗口（session_id）的行程清单。"
                + "查询用 queryTravelTasks，SQL 只能查 v_travel_task_detail_safe，不要写 user_id 或 session_id（支持按 chat_id 过滤历史轮次）。"
                + "记下定稿用 replacePendingTasks，它只替换 PENDING，不动 ACCEPTED、REJECTED、VISITED。"
                + "改状态用 updateTravelTaskStatus，删除用 deleteTravelTask。"
                + "工具返回多条候选时，action 必须是 CLARIFY，把候选原样告诉调度者，不要自己挑。"
                + "调度者如果只要求查询，禁止调用替换、改状态或删除。";
    }
}
