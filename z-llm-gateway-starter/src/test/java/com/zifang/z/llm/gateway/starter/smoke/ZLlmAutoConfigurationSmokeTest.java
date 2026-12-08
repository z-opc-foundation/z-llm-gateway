package com.zifang.z.llm.gateway.starter.smoke;

import com.zifang.z.llm.gateway.core.controller.AnthropicController;
import com.zifang.z.llm.gateway.core.controller.OpenAIController;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.service.ChatGatewayService;
import com.zifang.z.llm.gateway.starter.autoconfig.ZLlmAutoConfiguration;
import org.junit.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * z-llm 冒烟测试 — 验证 auto-config 能正常挂载, 所有 bean 被 Spring 容器管理.
 *
 * <p>不依赖 z-opc, 用最小化 Spring Boot context 模拟引入 z-llm-starter 的场景.
 */
public class ZLlmAutoConfigurationSmokeTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    WebMvcAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    ZLlmAutoConfiguration.class));

    @Test
    public void auto_config_registers_all_gateway_beans() {
        contextRunner.withPropertyValues(
                "z.llm.enabled=true",
                "z.llm.credentials[0].alias=openai-primary",
                "z.llm.credentials[0].vendor=OPENAI",
                "z.llm.credentials[0].api-key=sk-test",
                "z.llm.credentials[0].priority=10",
                "z.llm.credentials[0].status=active"
        ).run(ctx -> {
            assertThat(ctx).hasSingleBean(LlmCredentialStore.class);
            assertThat(ctx).hasSingleBean(LlmProviderRegistry.class);
            assertThat(ctx).hasSingleBean(ChatGatewayService.class);
            assertThat(ctx).hasSingleBean(OpenAIController.class);
            assertThat(ctx).hasSingleBean(AnthropicController.class);
            // 配置 1 个凭据后, registry 内 1 个 cached provider
            assertThat(ctx.getBean(LlmProviderRegistry.class).keys().size()).isEqualTo(1);
        });
    }

    @Test
    public void application_yaml_credentials_loaded_into_store() {
        contextRunner.withPropertyValues(
                "z.llm.enabled=true",
                "z.llm.credentials[0].alias=openai-primary",
                "z.llm.credentials[0].vendor=OPENAI",
                "z.llm.credentials[0].api-key=sk-test",
                "z.llm.credentials[0].priority=10",
                "z.llm.credentials[0].status=active",
                "z.llm.api-keys[0].id=k1",
                "z.llm.api-keys[0].key=sk-gw-test",
                "z.llm.api-keys[0].status=active"
        ).run(ctx -> {
            LlmCredentialStore store = ctx.getBean(LlmCredentialStore.class);
            assertThat(store.size()).isEqualTo(1);
            assertThat(store.pick(com.zifang.z.llm.gateway.api.dto.Vendor.OPENAI).getApiKey())
                    .isEqualTo("sk-test");
        });
    }

    @Test
    public void call_record_sink_is_composite_and_carries_listeners() {
        // 回归锁: ring bean 自身实现了 CallRecordSink, composite 的
        // @ConditionalOnMissingBean(CallRecordSink) 若不 ignored 它, 评估时必然误判
        // "已有 sink" 而跳过 composite ⇒ DB 落库 listener 永远挂不上 (0.1.12~0.1.14 实际如此,
        // AIO 里 ring 有记录、usage_record 表恒空). 此处断言 composite 必须注册且 listener 在列.
        java.util.List<com.zifang.z.llm.gateway.core.usage.CallRecord> received =
                new java.util.ArrayList<>();
        contextRunner.withPropertyValues(
                "z.llm.enabled=true",
                "z.llm.credentials[0].alias=openai-primary",
                "z.llm.credentials[0].vendor=OPENAI",
                "z.llm.credentials[0].api-key=sk-test",
                "z.llm.credentials[0].priority=10",
                "z.llm.credentials[0].status=active"
        ).withBean("recordingListener", com.zifang.z.llm.gateway.core.usage.CallRecordListener.class,
                () -> received::add).run(ctx -> {
            com.zifang.z.llm.gateway.core.usage.CallRecordSink sink =
                    ctx.getBean("zLlmCallRecordSink",
                            com.zifang.z.llm.gateway.core.usage.CallRecordSink.class);
            // composite (而非裸 ring) 必须占据 sink 位 — 否则旁路 listener 全部落空.
            org.assertj.core.api.Assertions.assertThat(sink)
                    .isInstanceOf(com.zifang.z.llm.gateway.core.usage.CompositeCallRecordSink.class);
            assertThat(ctx).hasSingleBean(
                    com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink.class);
            sink.record(new com.zifang.z.llm.gateway.core.usage.CallRecord()
                    .setRequestId("regression-lock"));
            assertThat(received).hasSize(1);
            assertThat(received.get(0).getRequestId()).isEqualTo("regression-lock");
            // ring 也照常收到 (composite 转发).
            assertThat(ctx.getBean(com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink.class)
                    .latest(1, null)).hasSize(1);
        });
    }
}