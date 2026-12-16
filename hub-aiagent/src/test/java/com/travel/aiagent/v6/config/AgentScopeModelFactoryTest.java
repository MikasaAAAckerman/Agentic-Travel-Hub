package com.travel.aiagent.v6.config;

import com.travel.aiagent.common.config.ModelPoolRef;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("单测：AgentScopeModelFactory 模型池解析与缓存")
class AgentScopeModelFactoryTest {

    @Test
    @DisplayName("DeepSeek 模型关闭 nativeStructuredOutput 并缓存流式/阻塞实例")
    void resolvesDeepSeekAndCachesInstances() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("agent-model.planner", "deepseek.models.chat")
                .withProperty("deepseek.api-key", "test-key")
                .withProperty("deepseek.endpoint", "https://api.deepseek.com/")
                .withProperty("deepseek.models.chat", "deepseek-chat");

        AgentScopeModelFactory factory = new AgentScopeModelFactory(env);
        ModelPoolRef ref = factory.resolveModelRef();
        assertThat(ref.provider()).isEqualTo("deepseek");
        assertThat(ref.model()).isEqualTo("deepseek-chat");

        OpenAIChatModel stream1 = factory.streaming();
        OpenAIChatModel stream2 = factory.streaming();
        OpenAIChatModel blocking = factory.blocking();

        assertThat(stream1).isSameAs(stream2);
        assertThat(blocking).isNotSameAs(stream1);
        assertThat(stream1.getModelName()).isEqualTo("deepseek-chat");
        assertThat(stream1.supportsNativeStructuredOutput()).isFalse();
    }

    @Test
    @DisplayName("优先使用 agent-model.v6，非 DeepSeek 开启 nativeStructuredOutput")
    void prefersV6OverrideAndEnablesNativeStructuredOutputForNonDeepSeek() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("agent-model.planner", "deepseek.models.chat")
                .withProperty("agent-model.v6", "qwen.models.plus")
                .withProperty("qwen.api-key", "test-key")
                .withProperty("qwen.endpoint", "https://dashscope.aliyuncs.com/compatible-mode")
                .withProperty("qwen.models.plus", "qwen-plus");

        AgentScopeModelFactory factory = new AgentScopeModelFactory(env);
        OpenAIChatModel model = factory.streaming();

        assertThat(model.getModelName()).isEqualTo("qwen-plus");
        assertThat(model.supportsNativeStructuredOutput()).isTrue();
    }

    @Test
    @DisplayName("未配置任何模型时给出明确异常")
    void throwsWhenNoModelConfigured() {
        AgentScopeModelFactory factory = new AgentScopeModelFactory(new MockEnvironment());
        assertThatThrownBy(factory::streaming)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未找到 v6 模型配置");
    }
}
