package com.travel.aiagent.common.core.worker;

/**
 * 固定工具组提供者 —— 给不需要走全局 RAG 召回的垂直子专家暴露专属工具。
 * 实现类不必实现 {@code IAgentTool}，从而不会进入 {@code LocalToolRagChannel}。
 */
public interface FixedToolProvider {

    /** 固定工具组名称（如 UserTravelTaskAgent） */
    String groupName();

    /** 带 {@code @Tool} 方法的 Spring Bean */
    Object toolBean();
}
