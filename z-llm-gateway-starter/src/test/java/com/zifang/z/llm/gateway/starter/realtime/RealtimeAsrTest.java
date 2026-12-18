package com.zifang.z.llm.gateway.starter.realtime;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.core.credential.ApiKeyService;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTarget;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.net.URI;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class RealtimeAsrTest {

    @Test
    public void bindRunTaskModelRewritesOnlyRunTaskPayload() throws Exception {
        String runTask = "{\"header\":{\"action\":\"run-task\"},\"payload\":{\"model\":\"alias\",\"parameters\":{}}}";
        String bound = RealtimeAsrWebSocketHandler.bindRunTaskModel(runTask, "real-asr");
        assertTrue(bound.contains("\"model\":\"real-asr\""), bound);
        assertEquals(runTask, RealtimeAsrWebSocketHandler.bindRunTaskModel(runTask, ""));
        String other = "{\"header\":{\"action\":\"finish-task\"}}";
        assertEquals(other, RealtimeAsrWebSocketHandler.bindRunTaskModel(other, "real-asr"));
    }

    @Test
    public void staticResolverUsesConfiguredUpstream() {
        GatewayProperties properties = new GatewayProperties();
        GatewayProperties.RealtimeAsr cfg = new GatewayProperties.RealtimeAsr();
        cfg.setUpstreamUrl("wss://asr.example.com/v1/realtime");
        cfg.setUpstreamApiKey("sk-upstream");
        cfg.setUpstreamModel("qwen-asr");
        cfg.setDefaultModel("qwen-asr");
        cfg.setPricePerMinute(0.25d);
        properties.setRealtimeAsr(cfg);
        StaticRealtimeAsrTargetResolver resolver = new StaticRealtimeAsrTargetResolver(properties);
        RealtimeAsrTarget target = resolver.resolve(null);
        assertNotNull(target);
        assertEquals("qwen-asr", target.getModel());
        assertEquals("qwen-asr", target.getUpstreamModel());
        assertEquals("wss://asr.example.com/v1/realtime", target.getEndpoint());
        assertEquals("sk-upstream", target.getApiKey());
        assertEquals(Double.valueOf(0.25d), target.getPricePerMinute());
        assertNull(resolver.resolve("other-model"));
        assertEquals("qwen-asr", resolver.defaultModel());
    }

    @Test
    public void handshakeRejectsMissingKeyAndAllowsValidKey() {
        GatewayProperties properties = new GatewayProperties();
        ApiKey key = new ApiKey();
        key.setId("k1");
        key.setKey("sk-gw-voice");
        key.setStatus("active");
        properties.setApiKeys(Collections.singletonList(key));
        ApiKeyService apiKeyService = new ApiKeyService(properties);
        apiKeyService.afterPropertiesSet();
        GatewayProperties.RealtimeAsr cfg = new GatewayProperties.RealtimeAsr();
        cfg.setUpstreamUrl("wss://asr.example.com/v1/realtime");
        cfg.setUpstreamApiKey("sk-upstream");
        cfg.setDefaultModel("qwen-asr");
        properties.setRealtimeAsr(cfg);
        RealtimeAsrHandshakeInterceptor interceptor = new RealtimeAsrHandshakeInterceptor(
                apiKeyService, new StaticRealtimeAsrTargetResolver(properties), properties,
                new UsageLedger(properties));

        ServerHttpRequest missing = mockRequest("ws://localhost/v1/realtime/asr", new HttpHeaders());
        ServerHttpResponse resp1 = mock(ServerHttpResponse.class);
        assertFalse(interceptor.beforeHandshake(missing, resp1, new TextWebSocketHandler(), new HashMap<>()));
        verify(resp1).setStatusCode(HttpStatus.UNAUTHORIZED);

        HttpHeaders auth = new HttpHeaders();
        auth.set(HttpHeaders.AUTHORIZATION, "Bearer sk-gw-voice");
        ServerHttpRequest ok = mockRequest("ws://localhost/v1/realtime/asr?model=qwen-asr", auth);
        ServerHttpResponse resp2 = mock(ServerHttpResponse.class);
        Map<String, Object> attrs = new HashMap<>();
        assertTrue(interceptor.beforeHandshake(ok, resp2, new TextWebSocketHandler(), attrs));
        assertNotNull(attrs.get(RealtimeAsrHandshakeInterceptor.ATTR_TARGET));
        assertNotNull(attrs.get(RealtimeAsrHandshakeInterceptor.ATTR_API_KEY));

        ServerHttpRequest wrongModel = mockRequest("ws://localhost/v1/realtime/asr?model=other", auth);
        ServerHttpResponse resp3 = mock(ServerHttpResponse.class);
        assertFalse(interceptor.beforeHandshake(wrongModel, resp3, new TextWebSocketHandler(), new HashMap<>()));
        verify(resp3).setStatusCode(HttpStatus.NOT_FOUND);
    }

    @Test
    public void allowedModelsSupportsWildcard() {
        assertTrue(RealtimeAsrHandshakeInterceptor.allowed(null, "qwen-asr"));
        assertTrue(RealtimeAsrHandshakeInterceptor.allowed(Collections.singletonList("*"), "anything"));
        assertTrue(RealtimeAsrHandshakeInterceptor.allowed(Collections.singletonList("qwen-*"), "qwen-asr"));
        assertFalse(RealtimeAsrHandshakeInterceptor.allowed(Collections.singletonList("qwen-*"), "other"));
    }

    @Test
    public void extractAkSupportsHeaderXApiKeyAndQuery() {
        HttpHeaders h = new HttpHeaders();
        h.set(HttpHeaders.AUTHORIZATION, "Bearer sk-1");
        assertEquals("sk-1", RealtimeAsrHandshakeInterceptor.extractAk(mockRequest("ws://x/y", h),
                URI.create("ws://x/y")));
        HttpHeaders x = new HttpHeaders();
        x.set("x-api-key", "sk-2");
        assertEquals("sk-2", RealtimeAsrHandshakeInterceptor.extractAk(mockRequest("ws://x/y", x),
                URI.create("ws://x/y")));
        assertEquals("sk 3", RealtimeAsrHandshakeInterceptor.extractAk(mockRequest("ws://x/y", new HttpHeaders()),
                URI.create("ws://x/y?api_key=sk%203")));
    }

    private static ServerHttpRequest mockRequest(String uri, HttpHeaders headers) {
        ServerHttpRequest req = mock(ServerHttpRequest.class);
        when(req.getURI()).thenReturn(URI.create(uri));
        when(req.getHeaders()).thenReturn(headers);
        return req;
    }
}
