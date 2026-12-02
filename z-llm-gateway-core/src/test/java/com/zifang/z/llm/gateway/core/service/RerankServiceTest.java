package com.zifang.z.llm.gateway.core.service;

import com.zifang.z.llm.gateway.api.dto.RerankRequest;
import com.zifang.z.llm.gateway.api.dto.RerankResponse;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.auth.AccessControl;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.resilience.ProviderInvoker;
import com.zifang.z.llm.gateway.core.router.ModelRouter;
import com.zifang.z.llm.gateway.core.support.FakeLlmProvider;
import com.zifang.z.llm.gateway.core.support.FakeUpstreamHttp;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * rerank 的协议形状与守门 — 端点/请求体/响应解析 + 路由与缺价拒绝, 与 embeddings 同一套纪律.
 */
public class RerankServiceTest {

    private GatewayProperties props;
    private FakeUpstreamHttp upstream;
    private RerankService service;

    @Before
    public void setUp() {
        props = TestFixtures.properties(
                TestFixtures.credential(Vendor.DASHSCOPE, "ak-ds", 1),
                TestFixtures.credential(Vendor.OPENAI, "ak-oa", 1));
        props.getRetry().setBackoffMs(0L);
        LlmCredentialStore store = TestFixtures.store(props);
        LlmProviderRegistry registry = TestFixtures.registry(store);
        registry.replace(Vendor.DASHSCOPE, "ak-ds", new FakeLlmProvider("dashscope", "gte-"));
        registry.replace(Vendor.OPENAI, "ak-oa", new FakeLlmProvider("openai", "gpt-"));
        ModelRouter router = new ModelRouter(registry, props);
        ProviderInvoker invoker = new ProviderInvoker(props, registry, store);
        upstream = new FakeUpstreamHttp();
        service = new RerankService(props, store, router, invoker, new UsageLedger(props),
                new RateLimiter(props), new AccessControl(props), upstream);
    }

    private static RerankRequest req(String model, String query, String... docs) {
        RerankRequest r = new RerankRequest();
        r.setModel(model);
        r.setQuery(query);
        r.setDocuments(new ArrayList<>(Arrays.asList(docs)));
        return r;
    }

    @Test
    public void dashScopeUsesItsNativeRerankShape() {
        upstream.enqueue("{\"output\":{\"results\":["
                + "{\"index\":1,\"relevance_score\":0.9},{\"index\":0,\"relevance_score\":0.1}]},"
                + "\"usage\":{\"total_tokens\":7}}");

        RerankResponse out = service.rerank(req("dashscope/gte-rerank", "什么是重排", "a", "b"),
                TestFixtures.key("k1", "sk-k1", null, null));

        FakeUpstreamHttp.Call call = upstream.lastCall();
        assertTrue("DashScope 原生端点: " + call.url,
                call.url.endsWith("/services/rerank/text-rerank/text-rerank"));
        assertEquals("什么是重排", call.field("input").path("query").asText());
        assertEquals("a", call.field("input").path("documents").at(0).asText());
        assertEquals(false, call.field("parameters").path("return_documents").asBoolean(false));
        // 上游乱序回也按相关度降序排回去 (Cohere 形状约定).
        assertEquals(1, out.getResults().get(0).getIndex().intValue());
        assertEquals(0.9, out.getResults().get(0).getRelevanceScore(), 1e-9);
        assertEquals(0, out.getResults().get(1).getIndex().intValue());
        assertEquals("dashscope/gte-rerank", out.getModel());
        assertEquals(Integer.valueOf(7), out.getUsage().getPromptTokens());
        assertNull("默认不回填原文档", out.getResults().get(0).getDocument());
    }

    @Test
    public void topNTruncatesAndReturnDocumentsFillsOriginalText() {
        upstream.enqueue("{\"output\":{\"results\":["
                + "{\"index\":0,\"relevance_score\":0.1},{\"index\":1,\"relevance_score\":0.3},"
                + "{\"index\":2,\"relevance_score\":0.2}]},\"usage\":{\"total_tokens\":9}}");

        RerankRequest r = req("dashscope/gte-rerank", "q", "a", "b", "c");
        r.setTopN(2);
        r.setReturnDocuments(true);
        RerankResponse out = service.rerank(r, TestFixtures.key("k1", "sk-k1", null, null));

        assertEquals("top_n 透传给上游", 2,
                upstream.lastCall().field("parameters").path("top_n").asInt(0));
        assertEquals(2, out.getResults().size());
        assertEquals(1, out.getResults().get(0).getIndex().intValue());
        assertEquals("b", out.getResults().get(0).getDocument());
        assertEquals(2, out.getResults().get(1).getIndex().intValue());
        assertEquals("c", out.getResults().get(1).getDocument());
    }

    @Test
    public void indexOutOfRangeIsAFailureNotSilentMisalignment() {
        upstream.enqueue("{\"output\":{\"results\":[{\"index\":5,\"relevance_score\":0.9}]}}");
        try {
            service.rerank(req("dashscope/gte-rerank", "q", "a", "b"),
                    TestFixtures.key("k1", "sk-k1", null, null));
            fail("越界 index 必须报错, 否则调用方会拿错文档");
        } catch (GatewayException expected) {
            assertEquals(502, expected.getHttpStatus());
            assertTrue(expected.getMessage().contains("outside 0..1"));
        }
    }

    @Test
    public void vendorWithoutRerankEndpointIsRejected() {
        try {
            service.rerank(req("openai/rerank-x", "q", "a"),
                    TestFixtures.key("k1", "sk-k1", null, null));
            fail("openai 没有 rerank 端点, 不能假装能转发");
        } catch (GatewayException expected) {
            assertEquals(400, expected.getHttpStatus());
            assertTrue(expected.getMessage().contains("no rerank endpoint"));
        }
        assertEquals("拒绝必须发生在打上游之前", 0, upstream.callCount());
    }

    /** 只有 dashscope 可 rerank 时, 裸 rerank 模型名自动归它 — 单渠道部署的常态. */
    @Test
    public void bareRerankModelAutoRoutesToSoleCapableVendor() {
        upstream.enqueue("{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}]}}");
        RerankResponse out = service.rerank(req("gte-rerank", "q", "a"),
                TestFixtures.key("k1", "sk-k1", null, null));
        assertEquals("gte-rerank", upstream.lastCall().field("model").asText());
        assertEquals("dashscope/gte-rerank", out.getModel());
    }

    @Test
    public void rerankVendorConfigForcesOwnership() {
        props.setRerankVendor("dashscope");
        upstream.enqueue("{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}]}}");
        service.rerank(req("gte-rerank", "q", "a"), TestFixtures.key("k1", "sk-k1", null, null));
        assertEquals(1, upstream.callCount());
    }

    @Test
    public void rejectUnpricedBlocksRerankWithoutPrice() {
        props.setRejectUnpriced(true);
        try {
            service.rerank(req("dashscope/gte-rerank", "q", "a"),
                    TestFixtures.key("k1", "sk-k1", null, null));
            fail("没配价的 rerank 模型在缺价拒绝打开时必须 403");
        } catch (GatewayException expected) {
            assertEquals(403, expected.getHttpStatus());
            assertEquals("price_not_configured", expected.getCode());
        }
        assertEquals("拒绝必须发生在打上游之前", 0, upstream.callCount());
    }

    @Test
    public void successCallIsRecordedWithRerankProtocol() {
        RingBufferCallRecordSink ring = new RingBufferCallRecordSink(4);
        service.setCallRecordSink(ring);
        upstream.enqueue("{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}]},"
                + "\"usage\":{\"total_tokens\":7}}");

        service.rerank(req("dashscope/gte-rerank", "q", "a"),
                TestFixtures.key("k1", "sk-k1", null, null));

        assertEquals(1, ring.size());
        CallRecord rec = ring.latest(10, r -> true).get(0);
        assertEquals(CallRecord.PROTOCOL_RERANK, rec.getProtocol());
        assertEquals("k1", rec.getApiKeyId());
        assertEquals("dashscope/gte-rerank", rec.getServedModel());
        assertEquals(7L, rec.getPromptTokens());
        assertEquals(7L, rec.getTotalTokens());
        assertEquals(1, rec.getAttempts());
        assertEquals(CallRecord.STATUS_SUCCESS, rec.getStatus());
    }
}
