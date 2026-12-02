package com.zifang.z.llm.gateway.core.service;

import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.LlmProvider;
import com.zifang.z.agent.kernel.llm.Model;
import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.UnifiedMessage;
import com.zifang.z.llm.gateway.api.dto.UnifiedRequest;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.auth.AccessControl;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.resilience.ProviderInvoker;
import com.zifang.z.llm.gateway.core.router.ModelRouter;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * 缺价拒绝开关 (z.llm.reject-unpriced): 打开后没配价的模型 403 拒绝,
 * 配了价的照常放行 — 防止"免费白嫖一台没标价的贵模型".
 */
public class RejectUnpricedTest {

    private GatewayProperties props;
    private UsageLedger ledger;
    private ChatGatewayService service;

    /** 只认 gpt-4o 的最小 provider. */
    private static final class GptOnlyProvider implements LlmProvider {
        @Override
        public String name() {
            return "openai";
        }

        @Override
        public List<Model> listModels() {
            return new ArrayList<>();
        }

        @Override
        public boolean supportsModel(String modelId) {
            return modelId != null && modelId.startsWith("gpt-4o");
        }

        @Override
        public ChatCompletionsResponse chat(ChatCompletionsRequest request) {
            return new ChatCompletionsResponse("cmpl", request.getModel(),
                    new ArrayList<>(), null, "stop", new java.util.HashMap<>());
        }

        @Override
        public void streamChat(ChatCompletionsRequest request,
                               java.util.function.Consumer<ChatCompletionsResponse> onChunk,
                               java.util.function.Consumer<Throwable> onError) {
            onError.accept(new IllegalStateException("not expected in this test"));
        }
    }

    @Before
    public void setUp() {
        props = TestFixtures.properties(TestFixtures.credential(Vendor.OPENAI, "ak-a", 1));
        props.getRetry().setBackoffMs(0L);
        LlmCredentialStore store = TestFixtures.store(props);
        LlmProviderRegistry registry = TestFixtures.registry(store);
        registry.replace(Vendor.OPENAI, "ak-a", new GptOnlyProvider());
        ledger = new UsageLedger(props);
        service = new ChatGatewayService(registry, store, new ModelRouter(registry, props),
                new ProviderInvoker(props, registry, store),
                ledger, new RateLimiter(props), new AccessControl(props), props);
    }

    private UnifiedRequest req(String model) {
        UnifiedRequest r = new UnifiedRequest();
        r.setModel(model);
        UnifiedMessage m = new UnifiedMessage();
        m.setRole("user");
        m.setContent("hi");
        List<UnifiedMessage> msgs = new ArrayList<>();
        msgs.add(m);
        r.setMessages(msgs);
        return r;
    }

    private final ApiKey key = TestFixtures.key("k1", "sk-k1", null, null);

    @Test
    public void rejectUnpricedDisabledByDefault() {
        // 未配价 + 开关默认关: 放行 (按 0 成本记账).
        service.chat(req("openai/gpt-4o"), key);
    }

    @Test
    public void rejectUnpricedBlocksModelWithoutPrice() {
        props.setRejectUnpriced(true);
        try {
            service.chat(req("openai/gpt-4o"), key);
            fail("expected price_not_configured");
        } catch (GatewayException e) {
            assertEquals(403, e.getHttpStatus());
            assertEquals("price_not_configured", e.getCode());
        }
    }

    @Test
    public void pricedModelPassesEvenWhenRejectUnpricedEnabled() {
        props.setRejectUnpriced(true);
        props.getPricing().put("openai/gpt-4o",
                new GatewayProperties.Price(10d, 20d));
        service.chat(req("openai/gpt-4o"), key);
    }
}
