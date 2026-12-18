package com.zifang.z.llm.gateway.starter.realtime;

import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTarget;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTargetResolver;

/**
 * 静态配置兜底的实时 ASR 目标解析：读 {@code z.llm.realtime-asr.*}。
 * 配置面（DB）的解析器存在时以前者为主（@Primary），本类作为兜底。
 */
public class StaticRealtimeAsrTargetResolver implements RealtimeAsrTargetResolver {

    private final GatewayProperties properties;

    public StaticRealtimeAsrTargetResolver(GatewayProperties properties) {
        this.properties = properties;
    }

    @Override
    public RealtimeAsrTarget resolve(String model) {
        GatewayProperties.RealtimeAsr cfg = properties.getRealtimeAsr();
        if (cfg == null) {
            return null;
        }
        String url = trim(cfg.getUpstreamUrl());
        String apiKey = trim(cfg.getUpstreamApiKey());
        if (url == null || apiKey == null) {
            return null;
        }
        String lower = url.toLowerCase();
        if (!lower.startsWith("ws://") && !lower.startsWith("wss://")) {
            return null;
        }
        String defaultModel = trim(cfg.getDefaultModel());
        String upstreamModel = trim(cfg.getUpstreamModel());
        String requested = trim(model);
        if (requested != null && defaultModel != null && !requested.equals(defaultModel)) {
            // 静态配置只兜底一个模型；请求了别的模型视为不可用
            if (!requested.equals(upstreamModel)) {
                return null;
            }
        }
        String effectiveModel = requested != null ? requested
                : (defaultModel != null ? defaultModel : upstreamModel);
        if (effectiveModel == null) {
            return null;
        }
        String effectiveUpstream = upstreamModel != null ? upstreamModel : effectiveModel;
        return new RealtimeAsrTarget(effectiveModel, effectiveUpstream, url, apiKey,
                cfg.getPricePerMinute());
    }

    @Override
    public String defaultModel() {
        GatewayProperties.RealtimeAsr cfg = properties.getRealtimeAsr();
        if (cfg == null) {
            return null;
        }
        String m = trim(cfg.getDefaultModel());
        if (m != null) {
            return m;
        }
        return trim(cfg.getUpstreamModel());
    }

    private static String trim(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }
}
