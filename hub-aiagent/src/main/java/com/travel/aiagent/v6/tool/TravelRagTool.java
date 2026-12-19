package com.travel.aiagent.v6.tool;

import com.travel.aiagent.common.core.rag.PdfRagChannel;
import com.travel.aiagent.v6.hook.V6MdcScope;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 面向 v6 子专家暴露本仓库混合旅行知识库（PDF 攻略 + 多模态 RAG）的 AgentScope 工具，异常时支持 fail-open 降级提示。
 */
@Slf4j
@Component
public class TravelRagTool {

    private static final int DEFAULT_TOP_K = 5;
    private static final String SEARCH = "searchTravelKnowledge";

    private final PdfRagChannel pdfRagChannel;

    @Autowired
    public TravelRagTool(ObjectProvider<PdfRagChannel> pdfRagChannelProvider) {
        this.pdfRagChannel = pdfRagChannelProvider != null ? pdfRagChannelProvider.getIfAvailable() : null;
    }

    TravelRagTool(PdfRagChannel pdfRagChannel) {
        this.pdfRagChannel = pdfRagChannel;
    }

    @Tool(
            name = SEARCH,
            description = "检索本地旅行 PDF 攻略与资料库（含页码溯源）。当需要查询已导入的本地攻略、手册或专有资料时调用；若无结果再结合联网搜索工具。"
    )
    public String searchTravelKnowledge(
            @ToolParam(name = "query", description = "检索关键词或问题，如'京都交通卡使用指南'") String query,
            RuntimeContext runtimeContext, Agent agent) {
        // 将检索失败时的降级日志也纳入工具作用域。
        try (V6MdcScope ignored = V6MdcScope.openForTool(runtimeContext, agent, SEARCH)) {
            return searchTravelKnowledge(query);
        }
    }

    public String searchTravelKnowledge(String query) {
        if (query == null || query.isBlank()) {
            return "检索失败：query 不能为空。";
        }
        if (pdfRagChannel == null) {
            return "本地知识库当前未启用，请改用联网搜索工具。";
        }
        try {
            List<Document> docs = pdfRagChannel.retrieve(query.trim(), DEFAULT_TOP_K);
            if (docs == null || docs.isEmpty()) {
                return "本地知识库未检索到相关资料。";
            }
            StringBuilder result = new StringBuilder();
            int index = 1;
            for (Document doc : docs) {
                Map<String, Object> metadata = doc.getMetadata();
                Object docName = metadata != null ? metadata.get("docName") : null;
                Object page = metadata != null ? metadata.get("page") : null;
                result.append(index++).append(". ");
                if (docName != null) {
                    result.append("[").append(docName);
                    if (page != null) {
                        result.append(" p.").append(page);
                    }
                    result.append("] ");
                }
                String text = doc.getText() == null ? "" : doc.getText().trim();
                if (text.length() > 600) {
                    text = text.substring(0, 600) + "...";
                }
                result.append(text).append('\n');
            }
            return result.toString().trim();
        } catch (Exception e) {
            log.warn("[V6-RAG] 本地知识库检索异常，fail-open 返回提示 | query={}", query, e);
            return "本地知识库暂不可用（" + e.getMessage() + "），请改用联网搜索工具。";
        }
    }
}
