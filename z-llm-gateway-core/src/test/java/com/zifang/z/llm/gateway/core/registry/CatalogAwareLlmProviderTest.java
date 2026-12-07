package com.zifang.z.llm.gateway.core.registry;

import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.LlmProvider;
import com.zifang.z.agent.kernel.llm.Model;
import com.zifang.z.llm.gateway.api.dto.LlmModelCard;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 目录型 provider 包装: listModels / supportsModel 以 DB 下发的模型卡为准,
 * 其余全部委托 — 这是 DB 登记的自建模型 (裸名) 能被路由与广播的关键.
 */
public class CatalogAwareLlmProviderTest {

    /** 委托者: 静态目录只认 gpt-*, chat 调用计数. */
    private static final class StaticProvider implements LlmProvider {
        final AtomicInteger chatCalls = new AtomicInteger();

        @Override
        public String name() {
            return "openai";
        }

        @Override
        public List<Model> listModels() {
            return Collections.singletonList(new Model("gpt-4o", "GPT-4o", "openai",
                    Collections.<Model.Capability>emptyList(), 128000L, 16384L));
        }

        @Override
        public boolean supportsModel(String modelId) {
            return modelId != null && modelId.toLowerCase().startsWith("gpt-");
        }

        @Override
        public ChatCompletionsResponse chat(ChatCompletionsRequest request) {
            chatCalls.incrementAndGet();
            return new ChatCompletionsResponse("id", request.getModel(),
                    Collections.<ChatCompletionsResponse.Choice>emptyList(),
                    com.zifang.z.agent.kernel.types.TokenUsage.empty(), "stop",
                    Collections.<String, Object>emptyMap());
        }

        @Override
        public void streamChat(ChatCompletionsRequest request,
                               Consumer<ChatCompletionsResponse> onChunk,
                               Consumer<Throwable> onError) {
            // 测试不需要真流
        }
    }

    private static LlmModelCard card(String id, String... caps) {
        return new LlmModelCard(id, id + " 展示名", 65536L, 8192L, Arrays.asList(caps));
    }

    private static CatalogAwareLlmProvider wrapper(LlmProvider delegate, LlmModelCard... cards) {
        return new CatalogAwareLlmProvider(delegate, CatalogAwareLlmProvider.toKernelModels(Arrays.asList(cards)));
    }

    @Test
    public void claimsCatalogIdsBareName() {
        CatalogAwareLlmProvider p = wrapper(new StaticProvider(),
                card("zBiz-Text-35B", "chat", "stream", "tools"),
                card("zBiz-Vision-35B", "chat", "vision"));

        assertTrue("目录内的裸名必须被认领", p.supportsModel("zBiz-Text-35B"));
        assertTrue("认领应忽略大小写", p.supportsModel("zbiz-text-35b"));
        assertFalse("目录外的不认领", p.supportsModel("gpt-4o"));
        assertFalse(p.supportsModel(null));
    }

    @Test
    public void listModelsComesFromCatalogNotStaticList() {
        CatalogAwareLlmProvider p = wrapper(new StaticProvider(),
                card("zBiz-Text-35B", "chat"),
                card("zBiz-Vision-35B", "vision"));

        List<Model> models = p.listModels();
        assertEquals(2, models.size());
        assertEquals("zBiz-Text-35B", models.get(0).getId());
        assertEquals(65536L, models.get(0).getContextWindow());
        // 能力位字符串要转成 kernel 枚举
        assertTrue(models.get(1).getCapabilities().contains(Model.Capability.VISION));
    }

    @Test
    public void unknownCapabilityStringIsIgnoredNotFatal() {
        List<Model> models = CatalogAwareLlmProvider.toKernelModels(
                Collections.singletonList(card("m1", "chat", "not-a-real-cap")));
        assertEquals(1, models.size());
        assertEquals(1, models.get(0).getCapabilities().size());
    }

    @Test
    public void chatAndNameDelegate() {
        StaticProvider delegate = new StaticProvider();
        CatalogAwareLlmProvider p = wrapper(delegate, card("zBiz-Text-35B", "chat"));

        assertEquals("openai", p.name());
        ChatCompletionsRequest req = new ChatCompletionsRequest(
                "zBiz-Text-35B", Collections.<com.zifang.z.agent.kernel.message.Msg>emptyList());
        p.chat(req);
        assertEquals("chat 必须原样委托", 1, delegate.chatCalls.get());
    }

    @Test
    public void nullAndEmptyCardsAreSkipped() {
        List<LlmModelCard> cards = new ArrayList<>();
        cards.add(null);
        cards.add(new LlmModelCard("  ", "空 id", null, null, null));
        cards.add(card("real-model", "chat"));
        List<Model> models = CatalogAwareLlmProvider.toKernelModels(cards);
        assertEquals(1, models.size());
        assertEquals("real-model", models.get(0).getId());
    }
}
