package com.travel.aiagent.common.core.rag;

import com.travel.aiagent.common.utils.SpringAIDocumentUtils;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;

import java.util.List;
import java.util.Set;

/**
 * Tool RAG 召回策略接口
 * 支持多种召回通道：百炼云端、本地多路召回等
 */
public interface ToolRagChannel {

    /**
     * 根据查询召回相关文档
     *
     * @param query 查询内容
     * @return 召回的文档列表
     */
    List<Document> retrieve(Query query);

    /** 云端通道只提供最终结果，本地通道可提前将候选限定在调用方的工具范围内。 */
    default List<Document> retrieveCandidates(Query query, Set<String> allowed) {
        return retrieve(query).stream().filter(doc -> allowed.contains(toolName(doc))).toList();
    }

    /** 优先使用本地入库元数据，兼容只在正文中保存工具标记的旧文档。 */
    static String toolName(Document doc) {
        var metadata = doc.getMetadata();
        if ("false".equalsIgnoreCase(String.valueOf(metadata.get("isActive")))) return "";
        if (metadata.get("toolBeanName") instanceof String name && !name.isBlank()) return name.strip();
        var matcher = SpringAIDocumentUtils.TOOL_NAME_PATTERN.matcher(doc.getFormattedContent());
        return matcher.find() ? matcher.group(1) : "";
    }

    /**
     * 获取通道名称
     *
     * @return 通道标识
     */
    String getChannelName();
}
