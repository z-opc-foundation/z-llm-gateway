package com.zifang.z.llm.gateway.starter.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * 注册实时 ASR WebSocket 端点：
 * {@code /v1/realtime/asr}、{@code /v1/ws/realtime-asr} 及带 {@code /z-llm} 前缀的同名别名。
 *
 * <p>{@code @EnableWebSocket} 放在 starter 自身：宿主（z-opc-llm）无需显式开启，
 * 引入依赖即生效；宿主若已有 {@code WebSocketConfigurer} 会与本类一起被收集。
 */
@Configuration
@EnableWebSocket
public class RealtimeAsrWebSocketConfig implements WebSocketConfigurer {

    private static final Logger log = LoggerFactory.getLogger(RealtimeAsrWebSocketConfig.class);

    static final String[] ENDPOINT_PATHS = {
            "/v1/realtime/asr",
            "/v1/ws/realtime-asr",
            "/z-llm/v1/realtime/asr",
            "/z-llm/v1/ws/realtime-asr"
    };

    private final RealtimeAsrWebSocketHandler handler;
    private final RealtimeAsrHandshakeInterceptor interceptor;

    public RealtimeAsrWebSocketConfig(RealtimeAsrWebSocketHandler handler,
                                      RealtimeAsrHandshakeInterceptor interceptor) {
        this.handler = handler;
        this.interceptor = interceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        for (String path : ENDPOINT_PATHS) {
            registry.addHandler(handler, path)
                    .addInterceptors(interceptor)
                    .setAllowedOrigins("*");
            log.info("[z-llm] Realtime ASR WebSocket endpoint registered: {}", path);
        }
    }
}
