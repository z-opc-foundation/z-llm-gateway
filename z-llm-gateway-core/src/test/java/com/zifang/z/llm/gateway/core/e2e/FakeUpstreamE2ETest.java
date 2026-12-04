package com.zifang.z.llm.gateway.core.e2e;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.UnifiedMessage;
import com.zifang.z.llm.gateway.api.dto.UnifiedRequest;
import com.zifang.z.llm.gateway.api.dto.UnifiedStreamChunk;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.core.auth.AccessControl;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.registry.LlmCredentialStore;
import com.zifang.z.llm.gateway.core.registry.LlmProviderRegistry;
import com.zifang.z.llm.gateway.core.resilience.ProviderInvoker;
import com.zifang.z.llm.gateway.core.router.ModelRouter;
import com.zifang.z.llm.gateway.core.service.ChatGatewayService;
import com.zifang.z.llm.gateway.core.service.RateLimiter;
import com.zifang.z.llm.gateway.core.support.FakeUpstreamServer;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 协议层端到端 — 网关 → 本地假上游 → 回转 → 计量, 全走真实 HTTP.
 *
 * <p>与 {@code RealUpstreamE2ETest} 的分工: 那支要求真实 vendor key, 默认环境跑不了
 * (5 skipped); 这支用本地假上游, 任何环境都能跑, 因此协议形状 (路径/鉴权头/请求体/
 * 响应解析/SSE 分帧) 与计量链路有常态化回归保障。
 */
public class FakeUpstreamE2ETest {

    private FakeUpstreamServer upstream;
    private ChatGatewayService service;
    private RingBufferCallRecordSink callRecords;
    private UsageLedger ledger;

    @Before
    public void setUp() throws Exception {
        upstream = new FakeUpstreamServer();

        GatewayProperties props = new GatewayProperties();
        LlmCredential cred = new LlmCredential();
        cred.setAlias("fake-upstream");
        cred.setVendor(Vendor.OPENAI);
        cred.setApiKey("sk-fake-upstream");
        cred.setBaseUrl(upstream.baseUrl());
        cred.setPriority(1);
        cred.setStatus("active");
        props.setCredentials(new ArrayList<>(List.of(cred)));
        props.getRetry().setBackoffMs(0L);

        LlmCredentialStore store = new LlmCredentialStore(props);
        store.reload();
        LlmProviderRegistry registry = new LlmProviderRegistry(store);
        ModelRouter router = new ModelRouter(registry, props);
        ledger = new UsageLedger(props);
        callRecords = new RingBufferCallRecordSink(16);
        service = new ChatGatewayService(registry, store, router,
                new ProviderInvoker(props, registry, store),
                ledger, new RateLimiter(props), new AccessControl(props), props);
        service.setCallRecordSink(callRecords);
    }

    @After
    public void tearDown() {
        if (upstream != null) {
            upstream.close();
        }
    }

    private UnifiedRequest req(String model, String prompt) {
        UnifiedRequest r = new UnifiedRequest();
        r.setModel(model);
        UnifiedMessage m = new UnifiedMessage();
        m.setRole("user");
        m.setContent(prompt);
        r.setMessages(new ArrayList<>(List.of(m)));
        return r;
    }

    private final ApiKey key = TestFixtures.key("k1", "sk-k1", null, null);

    @Test
    public void chatGoesOverHttpAndComesBackParsed() {
        ChatGatewayService.ChatOutcome out = service.chat(req("openai/gpt-4o", "hello"), key);

        assertEquals(1, upstream.callCount());
        assertEquals("fake upstream reply",
                out.response().getChoices().get(0).getMessage().getContent());
        assertEquals("chat.completion", out.response().getObject());
        assertNotNull(out.response().getUsage());
        assertEquals(Integer.valueOf(11), out.response().getUsage().getPromptTokens());
        assertEquals(Integer.valueOf(7), out.response().getUsage().getCompletionTokens());
    }

    @Test
    public void upstreamReceivesApiKeyInAuthorizationHeader() {
        service.chat(req("openai/gpt-4o", "hello"), key);

        String auth = upstream.lastAuthorizationHeader();
        assertNotNull("上游必须收到鉴权头", auth);
        assertTrue("鉴权头必须带上配置的 apiKey, 实际=" + auth,
                auth.contains("sk-fake-upstream"));
    }

    @Test
    public void upstreamReceivesModelAndPrompt() {
        service.chat(req("openai/gpt-4o", "hello there"), key);

        String body = upstream.lastRequestBody();
        assertNotNull(body);
        assertTrue("请求体必须带裸 model id, 实际=" + body, body.contains("\"gpt-4o\""));
        assertTrue("请求体必须带用户输入, 实际=" + body, body.contains("hello there"));
    }

    @Test
    public void usageIsRecordedInLedgerAndCallRecord() {
        service.chat(req("openai/gpt-4o", "hello"), key);

        List<CallRecord> records = callRecords.latest(10, r -> true);
        assertEquals("每次调用都要落一条明细", 1, records.size());
        CallRecord record = records.get(0);
        assertEquals("openai", record.getVendor());
        assertEquals("openai/gpt-4o", record.getServedModel());
        assertEquals(11L, record.getPromptTokens());
        assertEquals(7L, record.getCompletionTokens());
    }

    @Test
    public void streamFramesAreReassembled() {
        List<String> deltas = new ArrayList<>();
        List<UnifiedStreamChunk> chunks = new ArrayList<>();

        ChatGatewayService.StreamOutcome out = service.streamChat(req("openai/gpt-4o", "hi"), key,
                chunks::add,
                t -> {
                    throw new IllegalStateException("流式不应失败: " + t.getMessage());
                },
                () -> {
                });

        for (UnifiedStreamChunk chunk : chunks) {
            if (chunk.getChoices() != null && !chunk.getChoices().isEmpty()) {
                String content = chunk.getChoices().get(0).getDelta().getContent();
                if (content != null) {
                    deltas.add(content);
                }
            }
        }
        assertEquals("两个增量应拼成完整回答", "fake streamed reply", String.join("", deltas));
        assertTrue("流式也要落明细", callRecords.latest(10, r -> true).size() >= 1);
        assertNotNull(out);
    }
}
