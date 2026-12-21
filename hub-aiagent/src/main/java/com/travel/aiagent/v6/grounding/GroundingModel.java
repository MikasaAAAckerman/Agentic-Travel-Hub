package com.travel.aiagent.v6.grounding;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;

/** 独立无工具的短调用，走当前请求的用量统计与取消链。 */
public record GroundingModel(Model model, BiConsumer<Integer, Integer> usage) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    Mono<JsonNode> ask(String instruction, Object data) {
        return Mono.fromCallable(() -> JSON.writeValueAsString(data))
                .flatMapMany(input -> model.stream(List.of(
                        Msg.builder().role(MsgRole.SYSTEM).textContent(instruction).build(),
                        new UserMessage(input)), List.of(), GenerateOptions.builder().build()))
                .doOnNext(response -> {
                    var cost = response.getUsage();
                    if (cost != null) usage.accept(cost.getInputTokens(), cost.getOutputTokens());
                })
                .collect(StringBuilder::new, (out, response) -> {
                    if (response.getContent() == null) return;
                    for (var block : response.getContent()) {
                        if (block instanceof TextBlock text) out.append(text.getText());
                        if (out.length() > 16000) throw new IllegalArgumentException("治理输出过长");
                    }
                })
                .flatMap(out -> Mono.fromCallable(() -> JSON.readTree(out.toString().strip()
                        .replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", ""))))
                .subscribeOn(Schedulers.boundedElastic()).timeout(Duration.ofSeconds(15));
    }
}
