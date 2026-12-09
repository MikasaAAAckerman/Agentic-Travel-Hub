package com.travel.aiagent.common.memory;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 子 Agent 一次执行的 ReAct 记忆（v3 专用，存在子 Agent 图的 GraphState 中）。
 *
 * <p>跨 GraphState 存储时走 {@link #toJson()} / {@link #parse(String)}，
 * 避免图框架 {@code GenericListDeserializer} 在多次检查点克隆后把 {@code List<TurnVO>} 还原成 {@code LinkedHashMap}。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SubAgentReActContextVO {

    /** orchestrator 下发的原始 plan（固定，不变） */
    private String orchestratorPlan;

    /** 子 Agent 内部多轮自我 ReAct（每轮 append，累积） */
    private List<TurnVO> turns;

    public String toJson() {
        return JSON.toJSONString(this);
    }

    public static SubAgentReActContextVO parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JSONObject root = JSON.parseObject(json);
            if (root == null) {
                return null;
            }
            List<TurnVO> turnList = new ArrayList<>();
            JSONArray array = root.getJSONArray("turns");
            if (array != null) {
                for (int i = 0; i < array.size(); i++) {
                    JSONObject item = array.getJSONObject(i);
                    if (item != null) {
                        turnList.add(item.toJavaObject(TurnVO.class));
                    }
                }
            }
            return SubAgentReActContextVO.builder()
                    .orchestratorPlan(root.getString("orchestratorPlan"))
                    .turns(turnList)
                    .build();
        } catch (Exception ignored) {
            return null;
        }
    }

    public static SubAgentReActContextVO fromState(OverAllState state, String key, String fallbackPlan) {
        if (state != null) {
            Optional<Object> raw = state.value(key);
            if (raw.isPresent() && raw.get() != null) {
                Object value = raw.get();
                if (value instanceof SubAgentReActContextVO vo) {
                    if (vo.getTurns() == null) {
                        vo.setTurns(new ArrayList<>());
                    }
                    return vo;
                }
                if (value instanceof String json) {
                    SubAgentReActContextVO parsed = parse(json);
                    if (parsed != null) {
                        return parsed;
                    }
                } else {
                    SubAgentReActContextVO parsed = parse(JSON.toJSONString(value));
                    if (parsed != null) {
                        return parsed;
                    }
                }
            }
        }
        return SubAgentReActContextVO.builder()
                .orchestratorPlan(fallbackPlan)
                .turns(new ArrayList<>())
                .build();
    }
}
