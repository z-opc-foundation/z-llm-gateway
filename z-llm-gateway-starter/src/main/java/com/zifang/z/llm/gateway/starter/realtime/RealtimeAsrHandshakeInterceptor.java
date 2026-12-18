package com.zifang.z.llm.gateway.starter.realtime;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.credential.ApiKeyService;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTarget;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTargetResolver;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.net.URI;
import java.net.URLDecoder;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 实时 ASR WebSocket 握手鉴权：网关 AK 校验、额度检查、模型解析与白名单校验。
 *
 * <p>AK 提取顺序：Authorization: Bearer、x-api-key、query api_key / token
 * （浏览器 WebSocket 不能自定义请求头，query 是主路径）。
 */
public class RealtimeAsrHandshakeInterceptor implements HandshakeInterceptor {

    private static final Logger log = LoggerFactory.getLogger(RealtimeAsrHandshakeInterceptor.class);

    public static final String ATTR_TARGET = "z.llm.realtime.asr.target";
    public static final String ATTR_API_KEY = "z.llm.realtime.asr.apiKey";

    private final ApiKeyService apiKeyService;
    private final RealtimeAsrTargetResolver resolver;
    private final GatewayProperties properties;
    private final UsageLedger usageLedger;

    public RealtimeAsrHandshakeInterceptor(ApiKeyService apiKeyService,
                                           RealtimeAsrTargetResolver resolver,
                                           GatewayProperties properties,
                                           UsageLedger usageLedger) {
        this.apiKeyService = apiKeyService;
        this.resolver = resolver;
        this.properties = properties;
        this.usageLedger = usageLedger;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        URI uri = request.getURI();
        String ak = extractAk(request, uri);
        if (ak == null || ak.isEmpty()) {
            log.warn("[z-llm] Realtime ASR missing API key");
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        ApiKey apiKey;
        try {
            apiKey = apiKeyService.authenticate(ak);
        } catch (GatewayException e) {
            log.warn("[z-llm] Realtime ASR invalid API key: {}", e.getMessage());
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        if (apiKey == null) {
            log.warn("[z-llm] Realtime ASR invalid API key");
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        // 租户隔离: 与 HTTP 链路同口径（请求头带 Tenant-Code 时才校验）
        String tenantHeader = properties.getTenantHeader();
        String requestTenant = request.getHeaders().getFirst(
                tenantHeader == null || tenantHeader.isEmpty() ? "Tenant-Code" : tenantHeader);
        try {
            apiKeyService.enforceTenant(requestTenant, apiKey);
        } catch (GatewayException e) {
            log.warn("[z-llm] Realtime ASR tenant mismatch: {}", e.getMessage());
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        if (apiKey.getQuota() != null && usageLedger != null) {
            double used = usageLedger.totalCost(apiKey);
            if (used >= apiKey.getQuota()) {
                log.warn("[z-llm] Realtime ASR quota exceeded: akId={}", apiKey.getId());
                response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                return false;
            }
        }

        String model = queryParam(uri, "model");
        if (model == null || model.isEmpty()) {
            model = resolver.defaultModel();
        }
        if (model == null || model.isEmpty()) {
            log.warn("[z-llm] Realtime ASR no ASR model configured");
            response.setStatusCode(HttpStatus.NOT_FOUND);
            return false;
        }
        RealtimeAsrTarget target = resolver.resolve(model);
        if (target == null) {
            log.warn("[z-llm] Realtime ASR model unavailable: model={}", model);
            response.setStatusCode(HttpStatus.NOT_FOUND);
            return false;
        }
        if (!allowed(apiKey.getAllowedModels(), target.getModel())) {
            log.warn("[z-llm] Realtime ASR model not allowed for AK: akId={}, model={}",
                    apiKey.getId(), target.getModel());
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        attributes.put(ATTR_TARGET, target);
        attributes.put(ATTR_API_KEY, apiKey);
        log.debug("[z-llm] Realtime ASR handshake OK: akId={}, model={}",
                apiKey.getId(), target.getModel());
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }

    static boolean allowed(List<String> patterns, String model) {
        if (patterns == null || patterns.isEmpty()) {
            return true;
        }
        String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
        for (String raw : patterns) {
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            String p = raw.trim().toLowerCase(Locale.ROOT);
            if ("*".equals(p) || p.equals(m)) {
                return true;
            }
            if (p.endsWith("*") && m.startsWith(p.substring(0, p.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    static String extractAk(ServerHttpRequest request, URI uri) {
        String auth = request.getHeaders().getFirst("Authorization");
        if (auth != null) {
            String value = auth.trim();
            if (value.regionMatches(true, 0, "Bearer ", 0, 7)) {
                value = value.substring(7).trim();
            }
            if (!value.isEmpty()) {
                return value;
            }
        }
        String xApiKey = request.getHeaders().getFirst("x-api-key");
        if (xApiKey != null && !xApiKey.trim().isEmpty()) {
            return xApiKey.trim();
        }
        String queryKey = queryParam(uri, "api_key");
        if (queryKey != null && !queryKey.isEmpty()) {
            return queryKey;
        }
        return queryParam(uri, "token");
    }

    static String queryParam(URI uri, String key) {
        if (uri == null || uri.getQuery() == null || uri.getQuery().isEmpty()) {
            return "";
        }
        for (String part : uri.getQuery().split("&")) {
            int i = part.indexOf('=');
            if (i <= 0) {
                continue;
            }
            if (key.equals(part.substring(0, i))) {
                String v = part.substring(i + 1);
                try {
                    return URLDecoder.decode(v, "UTF-8");
                } catch (Exception e) {
                    return v;
                }
            }
        }
        return "";
    }
}
