package com.travel.aiagent.common.router;

import com.alibaba.fastjson.JSON;
import com.travel.aiagent.common.domain.prompt.SystemPrompt;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;

/**
 * 意图识别路由
 * 目的：只有旅游计划才进入ReAct对话，拦截普通闲聊
 */
@Slf4j
@Service
public class IntentRecognitionRouter {

    @Resource
    private ChatClient assistantClient;

    public String doIntentRecognition(String userInput) {
        log.info(" 开始对用户输入做意图识别 ");
        ChatResponse chatResponse = assistantClient.prompt()
                .system(SystemPrompt.INTENT_RECOGNITION_ROUTER_SYSTEM_PROMPT)
                .user(userInput)
                .call().chatResponse();
        log.info(" 获取意图识别结果 -> {}", JSON.toJSONString(chatResponse));
        String result = chatResponse.getResult().getOutput().getText();
        if (result.contains("PLAN")) {
            return "PLAN";
        } else {
            return "CHAT";
        }
    }


}
