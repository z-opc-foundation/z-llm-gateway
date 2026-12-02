package com.zifang.z.llm.gateway.core.service;

import com.zifang.z.agent.kernel.llm.support.LlmException;
import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.UnifiedMessage;
import com.zifang.z.llm.gateway.api.dto.UnifiedRequest;
import com.zifang.z.llm.gateway.api.dto.UnifiedStreamChunk;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.auth.AccessControl;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.resilience.ProviderInvoker;
import com.zifang.z.llm.gateway.core.router.ModelRouter;
import com.zifang.z.llm.gateway.core.support.FakeLlmProvider;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 调用明细录制: chat / stream / 失败 三条路径都要落一份 CallRecord,
 * 字段取自真实执行轨迹 (requestedModel 在 prepare 之前捕获, attempts 来自 failover 循环).
 */
public class ChatGatewayCallRecordTest {

    private GatewayProperties props;
    private LlmProviderRegistry registry;
    private UsageLedger ledger;
    private ChatGatewayService service;
    private FakeLlmProvider openai;
    private RingBufferCallRecordSink ring;

    @Before
    public void setUp() {
        props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "ak-a", 1),
                TestFixtures.credential(Vendor.OPENAI, "ak-b", 2));
        props.getRetry().setBackoffMs(0L);
        LlmCredentialStore store = TestFixtures.store(props);
        registry = TestFixtures.registry(store);
        openai = new FakeLlmProvider("openai", "gpt-");
        registry.replace(Vendor.OPENAI, "ak-a", openai);
        registry.replace(Vendor.OPENAI, "ak-b", new FakeLlmProvider("openai", "gpt-"));
        ModelRouter router = new ModelRouter(registry, props);
        ledger = new UsageLedger(props);
        ring = new RingBufferCallRecordSink(16);
        service = new ChatGatewayService(registry, store, router,
                new ProviderInvoker(props, registry, store),
                ledger, new RateLimiter(props), new AccessControl(props), props);
        service.setCallRecordSink(ring);
    }

    private UnifiedRequest req(String model, String... prompts) {
        UnifiedRequest r = new UnifiedRequest();
        r.setModel(model);
        List<UnifiedMessage> msgs = new ArrayList<>();
        for (String p : prompts) {
            UnifiedMessage m = new UnifiedMessage();
            m.setRole("user");
            m.setContent(p);
            msgs.add(m);
        }
        r.setMessages(msgs);
        return r;
    }

    private final ApiKey key = TestFixtures.key("k1", "sk-k1", null, null);

    @Test
    public void syncChatRecordsSuccessDetail() {
        long before = System.currentTimeMillis();
        service.chat(req("openai/gpt-4o", "hi"), key);

        assertEquals(1, ring.latest(Integer.MAX_VALUE, null).size());
        CallRecord r = ring.latest(1, null).get(0);
        assertEquals(CallRecord.STATUS_SUCCESS, r.getStatus());
        assertEquals(CallRecord.PROTOCOL_CHAT, r.getProtocol());
        assertEquals("k1", r.getApiKeyId());
        assertEquals("openai/gpt-4o", r.getRequestedModel());
        assertEquals("openai/gpt-4o", r.getServedModel());
        assertEquals("openai", r.getVendor());
        assertEquals("ak-a", r.getCredentialAlias());
        assertEquals(false, r.isStream());
        assertEquals(11L, r.getPromptTokens());
        assertEquals(7L, r.getCompletionTokens());
        assertEquals(18L, r.getTotalTokens());
        assertEquals(1, r.getAttempts());
        assertNotNull(r.getRequestId());
        assertTrue(r.getStartedAtMs() >= before);
        assertTrue(r.getDurationMs() >= 0);
        assertNull(r.getTtftMs());
        assertNull(r.getErrorCode());
        // 未配置价格 → 计入 unpriced 而不是静默算 0 成本.
        assertTrue(r.isUnpriced());
        assertEquals(0.0, r.getCost(), 1e-9);
    }

    @Test
    public void exhaustedPoolRecordsFailureWithErrorCode() {
        props.getRetry().setMaxAttempts(1);
        openai.failOn(0, new LlmException("openai", 500, "boom"));
        try {
            service.chat(req("openai/gpt-4o", "hi"), key);
            fail("expected upstream failure");
        } catch (GatewayException expected) {
            assertEquals(502, expected.getHttpStatus());
        }

        CallRecord r = ring.latest(1, null).get(0);
        assertEquals(CallRecord.STATUS_FAILED, r.getStatus());
        assertEquals("upstream_failed", r.getErrorCode());
        assertEquals(Integer.valueOf(502), r.getHttpStatus());
        assertEquals("ak-a", r.getCredentialAlias());
        assertEquals(1, r.getAttempts());
        assertNull(r.getTtftMs());
        // 失败调用没有用量, 不能凭空记 0 token 的成功账.
        assertEquals(0L, r.getTotalTokens());
    }

    @Test
    public void streamChatRecordsDetailWithTtft() {
        openai.streamTexts("a", "b");
        AtomicInteger completions = new AtomicInteger();
        service.streamChat(req("openai/gpt-4o", "hi"), key,
                c -> { }, e -> fail("should not fail"), completions::incrementAndGet);
        assertEquals(1, completions.get());

        CallRecord r = ring.latest(1, null).get(0);
        assertEquals(CallRecord.STATUS_SUCCESS, r.getStatus());
        assertEquals(CallRecord.PROTOCOL_STREAM, r.getProtocol());
        assertEquals(true, r.isStream());
        assertEquals("openai/gpt-4o", r.getRequestedModel());
        assertEquals("ak-a", r.getCredentialAlias());
        assertEquals(1, r.getAttempts());
        assertNotNull(r.getTtftMs());
        assertTrue(r.getTtftMs() >= 0);
        assertEquals(11L, r.getPromptTokens());
    }

    @Test
    public void streamPoolExhaustionRecordsSingleFailure() {
        // 整池凭据在首 chunk 之前失败: 恰好一条失败明细, 不能每个 attempt 记一张.
        props.getRetry().setMaxAttempts(1);
        openai.failOn(0, new LlmException("openai", 500, "boom"));
        try {
            service.streamChat(req("openai/gpt-4o", "hi"), key,
                    c -> { }, e -> { }, () -> { });
            fail("expected stream failure");
        } catch (GatewayException expected) {
            assertEquals(502, expected.getHttpStatus());
        }
        assertEquals(1, ring.latest(Integer.MAX_VALUE, null).size());
        CallRecord r = ring.latest(1, null).get(0);
        assertEquals(CallRecord.STATUS_FAILED, r.getStatus());
        assertEquals(CallRecord.PROTOCOL_STREAM, r.getProtocol());
        assertEquals(true, r.isStream());
        assertEquals(1, r.getAttempts());
    }

    @Test
    public void recordsAreIndependentPerCall() {
        service.chat(req("openai/gpt-4o", "hi"), key);
        service.chat(req("openai/gpt-4o", "hi"), key);

        List<CallRecord> all = ring.latest(10, null);
        assertEquals(2, all.size());
        // latest 语义: 最新的在前.
        assertTrue(all.get(0).getStartedAtMs() >= all.get(1).getStartedAtMs());
    }
}
