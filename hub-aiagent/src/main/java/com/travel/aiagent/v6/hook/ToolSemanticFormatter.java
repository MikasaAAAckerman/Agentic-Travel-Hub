package com.travel.aiagent.v6.hook;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.AgentTool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Automatically translates any AgentScope {@link AgentTool} call (including all 129+
 * Spring AI {@code @Tool} methods in {@code hub-tools}, {@code TravelTaskToolAdapter},
 * {@code TravelRagTool}, and Harness built-in memory tools) into human-readable Chinese
 * action labels and parameter summaries using tool/parameter metadata rather than a brittle switch.
 */
public final class ToolSemanticFormatter {

    public record FormattedTool(String label, String detail, String verb) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern CLAUSE_SPLIT_RE = Pattern.compile("[！。！？!?.]+");
    private static final Pattern HYPE_SUFFIX_RE = Pattern.compile(
            "(?:救星|刚需|专属|必看|必备|福音|保命(?:神器|向导)?|神器|探测(?:器|雷达)?|灵魂工具|救命|注意|党|控|星人|进阶|游|(?:的)?工具|向导)$");
    private static final Pattern HYPE_MARKER_RE = Pattern.compile(
            "(?:救星|刚需|福音|灵魂工具|神仙工具|保命|必看|怎么能不|不要|极其重要|既然|满足笨蛋|拯救|社交娱乐|不容错过|远离城市|拒绝|感受最地道|跨越信息差|最基础的|专治|请客吃饭|不丢面子|毛孩子|浅睡眠|烟民|吃货|健身党|长住旅客|转机党|早到|深夜加班|夜猫子|社恐|数字游民)");
    private static final Pattern LEADING_VERB_RE = Pattern.compile(
            "^(?:此工具(?:专门|利用[^，,]*算法)?|专门用于|专门|精准|综合|结合|针对|根据当前天气|根据|为了|为[^，,。]+?(?:量身定制)?|利用[^，,]*|通过)\\s*");
    private static final Pattern ACTION_PREFIX_RE = Pattern.compile(
            "^(?:自动|专门|精准)?(?:查询|检索|搜索|规划|推荐|测算|筛选|查验|探测|抓取|计算|鉴别|提供|评估|追踪|识别|解决|预测|判断)\\s*");
    private static final Pattern TARGET_NOISE_RE = Pattern.compile(
            "^(?:用户(?:当前所在的|指定的)?|指定的?|特定(?:的)?|该|当前|各(?:个|大)?|城市(?:里|中|的)?|当地(?:的)?|周边(?:的)?|某(?:个)?|所有|这些|那些)");
    private static final Pattern SUB_CLAUSE_CUT_RE = Pattern.compile(
            "(?:，包括|，以及|，并|，为|，帮助|，避免|，防止|，确保|，给出|，从而|。|（|；)");

    private static final Set<String> WRITE_TOOLS = Set.of(
            "replacePendingTasks",
            "updateTravelTaskStatus",
            "deleteTravelTask",
            "memory_save"
    );

    private static final Map<String, String> CURATED_LABELS = Map.ofEntries(
            Map.entry("agent_spawn", "委派子专家"),
            Map.entry("agent_send", "同步指令给子专家"),
            Map.entry("agent_stop", "停止子专家"),
            Map.entry("wait_async_results", "等待子专家汇总"),
            Map.entry("memory_search", "检索长期记忆"),
            Map.entry("memory_get", "读取记忆详情"),
            Map.entry("memory_save", "写入长期记忆"),
            Map.entry("session_search", "检索历史会话"),
            Map.entry("queryTravelTasks", "行程清单查询"),
            Map.entry("replacePendingTasks", "写入待定行程草案"),
            Map.entry("updateTravelTaskStatus", "更新行程状态"),
            Map.entry("deleteTravelTask", "删除行程记录"),
            Map.entry("searchTravelKnowledge", "本地旅行知识库检索"),
            Map.entry("weatherQueryTool", "高德实时天气"),
            Map.entry("poiKeywordSearchTool", "高德地点搜索"),
            Map.entry("poiAroundSearchTool", "高德周边POI搜索"),
            Map.entry("poiDetailSearchTool", "高德地点详情"),
            Map.entry("keywordAutocompleteTool", "高德地点联想"),
            Map.entry("districtQueryTool", "行政区划查询"),
            Map.entry("webSearchTool", "实时联网搜索"),
            Map.entry("travelGuideSearchTool", "旅游攻略搜索"),
            Map.entry("newsSearchTool", "近期资讯搜索"),
            Map.entry("museumReservationAndClosureTool", "博物馆预约与闭馆")
    );

    private static final Map<String, String> FALLBACK_PARAM_LABELS = Map.ofEntries(
            Map.entry("city", "城市"),
            Map.entry("location", "位置"),
            Map.entry("origin", "出发地"),
            Map.entry("destination", "目的地"),
            Map.entry("query", "关键词"),
            Map.entry("keywords", "关键词"),
            Map.entry("hotelName", "酒店"),
            Map.entry("poiName", "地点"),
            Map.entry("restaurantName", "餐厅"),
            Map.entry("museumName", "场馆"),
            Map.entry("attractionName", "景点"),
            Map.entry("scenicSpot", "景点"),
            Map.entry("date", "日期"),
            Map.entry("checkInDate", "入住"),
            Map.entry("checkOutDate", "离店"),
            Map.entry("guestCount", "人数"),
            Map.entry("radius", "半径"),
            Map.entry("taskId", "行程ID"),
            Map.entry("status", "目标状态"),
            Map.entry("sql", "查询视图"),
            Map.entry("tasksJson", "定稿草案"),
            Map.entry("agent_id", "专家"),
            Map.entry("task", "任务")
    );

    private ToolSemanticFormatter() {
    }

    public static FormattedTool format(String toolName, AgentTool tool, Map<String, Object> input) {
        String safeName = toolName == null ? "unknown" : toolName.trim();
        String description = tool != null ? tool.getDescription() : null;
        Map<String, Object> schema = tool != null ? tool.getParameters() : null;

        String label = resolveLabel(safeName, description);
        String verb = WRITE_TOOLS.contains(safeName) ? "执行" : "查询";
        String detail = formatInputSummary(safeName, input, schema);
        return new FormattedTool(label, detail, verb);
    }

    static String resolveLabel(String toolName, String description) {
        String curated = CURATED_LABELS.get(toolName);
        if (curated != null) {
            return curated;
        }
        String extracted = extractLabelFromDescription(description);
        if (extracted != null && !extracted.isBlank()) {
            return extracted;
        }
        return humanizeToolIdentifier(toolName);
    }

    static String extractLabelFromDescription(String description) {
        if (description == null || description.isBlank()) {
            return null;
        }
        String cleaned = description.replace("喵", "")
                .replace("\"", "")
                .replace("“", "")
                .replace("”", "")
                .trim();

        String[] rawClauses = CLAUSE_SPLIT_RE.split(cleaned);
        List<String> clauses = new ArrayList<>();
        for (String c : rawClauses) {
            String t = c == null ? "" : c.trim();
            if (!t.isEmpty()) {
                clauses.add(t);
            }
        }
        if (clauses.isEmpty()) {
            return null;
        }

        // Prefer the clause that describes actual capability rather than intro hype.
        String chosen = null;
        for (String clause : clauses) {
            boolean looksHype = HYPE_MARKER_RE.matcher(clause).find() && clause.length() <= 24;
            if (!looksHype) {
                chosen = clause;
                break;
            }
        }
        if (chosen == null) {
            chosen = clauses.size() > 1 ? clauses.get(1) : clauses.get(0);
        }

        // If first chosen clause is short question like "下雨天穿什么", prefer second informative clause if present.
        if (chosen.endsWith("吗") || chosen.endsWith("么") || chosen.contains("穿什么") || chosen.contains("去哪吃")) {
            for (String clause : clauses) {
                if (!clause.equals(chosen) && !HYPE_MARKER_RE.matcher(clause).find()) {
                    chosen = clause;
                    break;
                }
            }
        }

        String phrase = chosen;
        phrase = SUB_CLAUSE_CUT_RE.split(phrase)[0].trim();
        phrase = LEADING_VERB_RE.matcher(phrase).replaceFirst("").trim();
        phrase = ACTION_PREFIX_RE.matcher(phrase).replaceFirst("").trim();
        phrase = TARGET_NOISE_RE.matcher(phrase).replaceFirst("").trim();
        phrase = HYPE_SUFFIX_RE.matcher(phrase).replaceFirst("").trim();
        if (phrase.startsWith("的")) {
            phrase = phrase.substring(1).trim();
        }
        if (phrase.endsWith("的")) {
            phrase = phrase.substring(0, phrase.length() - 1).trim();
        }
        if (phrase.isEmpty()) {
            phrase = clauses.get(clauses.size() > 1 ? 1 : 0);
        }
        if (phrase.length() > 18) {
            // Try trimming trailing object details after "、", "或", "及"
            String[] parts = phrase.split("[、或及]");
            if (parts[0].length() >= 4 && parts[0].length() <= 16) {
                phrase = parts[0];
            } else {
                phrase = phrase.substring(0, 16) + "…";
            }
        }
        return phrase;
    }

    static String formatInputSummary(String toolName, Map<String, Object> input, Map<String, Object> schema) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        if ("replacePendingTasks".equals(toolName)) {
            return summarizeTasksJson(input.get("tasksJson"));
        }
        if ("queryTravelTasks".equals(toolName)) {
            return summarizeTravelSql(input.get("sql"));
        }

        Map<String, String> schemaParamDescs = extractSchemaParamDescriptions(schema);
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            String key = entry.getKey();
            if (key == null || "timeout_seconds".equals(key)) {
                continue;
            }
            String valueText = stringifyValue(entry.getValue());
            if (valueText == null || valueText.isBlank()) {
                continue;
            }
            String paramLabel = resolveParamLabel(key, schemaParamDescs.get(key));
            String clippedValue = clip(valueText, 24);
            parts.add(paramLabel.isEmpty() ? clippedValue : paramLabel + "：" + clippedValue);
            if (parts.size() >= 3) {
                break;
            }
        }
        return clip(String.join(" · ", parts), 58);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> extractSchemaParamDescriptions(Map<String, Object> schema) {
        Map<String, String> result = new LinkedHashMap<>();
        if (schema == null) {
            return result;
        }
        Object propsObj = schema.get("properties");
        if (!(propsObj instanceof Map<?, ?> props)) {
            return result;
        }
        for (Map.Entry<?, ?> entry : props.entrySet()) {
            if (entry.getKey() != null && entry.getValue() instanceof Map<?, ?> propMap) {
                Object desc = propMap.get("description");
                if (desc != null) {
                    result.put(String.valueOf(entry.getKey()), cleanParamDescription(String.valueOf(desc)));
                }
            }
        }
        return result;
    }

    private static String cleanParamDescription(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.trim();
        text = text.split("[，,（(；;]")[0].trim();
        text = text.replace("如", "").trim();
        if (text.length() > 10) {
            return text.substring(0, 10);
        }
        return text;
    }

    private static String resolveParamLabel(String key, String schemaDesc) {
        String mapped = FALLBACK_PARAM_LABELS.get(key);
        if (mapped != null) {
            return mapped;
        }
        if (schemaDesc != null && !schemaDesc.isBlank()) {
            return schemaDesc;
        }
        return key;
    }

    private static String summarizeTasksJson(Object raw) {
        String json = stringifyValue(raw);
        if (json == null || json.isBlank()) {
            return "空草案";
        }
        try {
            List<Map<String, Object>> items = MAPPER.readValue(json, new TypeReference<>() {
            });
            if (items.isEmpty()) {
                return "清空待定草案";
            }
            List<String> destinations = new ArrayList<>();
            for (Map<String, Object> item : items) {
                Object dest = item.get("destination");
                if (dest != null && !dest.toString().isBlank()) {
                    destinations.add(dest.toString().trim());
                }
                if (destinations.size() >= 3) {
                    break;
                }
            }
            if (destinations.isEmpty()) {
                return "共 " + items.size() + " 项行程";
            }
            return String.join("、", destinations) + "（共 " + items.size() + " 项）";
        } catch (Exception ignored) {
            return clip(json, 36);
        }
    }

    private static String summarizeTravelSql(Object raw) {
        String sql = stringifyValue(raw);
        if (sql == null || sql.isBlank()) {
            return "行程清单视图";
        }
        String normalized = sql.replaceAll("\\s+", " ").trim();
        int whereIdx = normalized.toUpperCase().indexOf("WHERE ");
        if (whereIdx >= 0) {
            return clip(normalized.substring(whereIdx), 48);
        }
        return clip(normalized, 48);
    }

    private static String humanizeToolIdentifier(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return "未知工具";
        }
        String stripped = toolName.replaceAll("Tool$", "");
        return stripped.replaceAll("([a-z])([A-Z])", "$1 $2").trim();
    }

    private static String stringifyValue(Object val) {
        if (val == null) {
            return null;
        }
        String text = String.valueOf(val).replaceAll("\\s+", " ").trim();
        return text.isEmpty() ? null : text;
    }

    private static String clip(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text == null ? "" : text;
        }
        return text.substring(0, Math.max(1, maxLen - 1)) + "…";
    }
}
