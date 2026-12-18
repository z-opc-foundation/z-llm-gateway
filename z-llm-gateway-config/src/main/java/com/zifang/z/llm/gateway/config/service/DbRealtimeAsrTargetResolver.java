package com.zifang.z.llm.gateway.config.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.llm.gateway.config.entity.LlmModel;
import com.zifang.z.llm.gateway.config.entity.LlmProvider;
import com.zifang.z.llm.gateway.config.mapper.LlmModelMapper;
import com.zifang.z.llm.gateway.config.mapper.LlmProviderMapper;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTarget;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTargetResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 实时 ASR 目标解析（DB 优先，静态配置兜底）：
 * 在 {@code z_llm_model} 中查 {@code model_type=ASR} 的启用模型行，经 {@code provider_code}
 * 关联 {@code z_llm_provider} 取上游地址与凭据。
 *
 * <p>上游 WS 地址取数优先级：
 * <ol>
 *   <li>model.extConfig 里的 {@code endpoint}/{@code wsUrl}/{@code url}</li>
 *   <li>provider.baseUrl（必须已是 ws:// 或 wss://；http(s) 不自动改写，避免误接）</li>
 * </ol>
 * 上游真实模型名取 model.extConfig 的 {@code upstreamModel}，缺省为 model_code。
 */
@Primary
@Component
public class DbRealtimeAsrTargetResolver implements RealtimeAsrTargetResolver {

    private static final Logger log = LoggerFactory.getLogger(DbRealtimeAsrTargetResolver.class);
    public static final String MODEL_TYPE_ASR = "ASR";

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired(required = false)
    private LlmModelMapper modelMapper;
    @Autowired(required = false)
    private LlmProviderMapper providerMapper;
    @Autowired(required = false)
    private GatewayProperties properties;

    @Override
    public RealtimeAsrTarget resolve(String model) {
        RealtimeAsrTarget fromDb = resolveFromDb(model);
        if (fromDb != null) {
            return fromDb;
        }
        return resolveStatic(model);
    }

    @Override
    public String defaultModel() {
        if (modelMapper != null) {
            try {
                LambdaQueryWrapper<LlmModel> wrapper = new LambdaQueryWrapper<>();
                wrapper.eq(LlmModel::getEnabled, 1)
                        .eq(LlmModel::getModelType, MODEL_TYPE_ASR)
                        .last("LIMIT 1");
                LlmModel m = modelMapper.selectOne(wrapper);
                if (m != null && StringUtils.hasText(m.getModelCode())) {
                    return m.getModelCode();
                }
            } catch (Exception e) {
                log.warn("[z-llm] realtime ASR default model query failed: {}", e.getMessage());
            }
        }
        String staticDefault = staticDefaultModel();
        return staticDefault;
    }

    private RealtimeAsrTarget resolveFromDb(String model) {
        if (modelMapper == null || providerMapper == null) {
            return null;
        }
        String service = StringUtils.hasText(model) ? model.trim() : defaultModelFromDb();
        if (!StringUtils.hasText(service)) {
            return null;
        }
        try {
            LambdaQueryWrapper<LlmModel> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(LlmModel::getModelCode, service)
                    .eq(LlmModel::getEnabled, 1)
                    .last("LIMIT 1");
            LlmModel entry = modelMapper.selectOne(wrapper);
            if (entry == null) {
                return null;
            }
            String modelType = entry.getModelType();
            if (modelType == null || !MODEL_TYPE_ASR.equalsIgnoreCase(modelType.trim())) {
                log.warn("[z-llm] Realtime ASR rejected: model={} modelType={}", service, modelType);
                return null;
            }
            LambdaQueryWrapper<LlmProvider> pWrapper = new LambdaQueryWrapper<>();
            pWrapper.eq(LlmProvider::getProviderCode, entry.getProviderCode()).last("LIMIT 1");
            LlmProvider provider = providerMapper.selectOne(pWrapper);
            if (provider == null || !Integer.valueOf(1).equals(provider.getEnabled())) {
                log.warn("[z-llm] Realtime ASR provider unavailable: model={}, provider={}",
                        service, entry.getProviderCode());
                return null;
            }
            String endpoint = null;
            String upstreamModel = null;
            Double pricePerMinute = null;
            if (StringUtils.hasText(entry.getExtConfig())) {
                try {
                    JsonNode ext = JSON.readTree(entry.getExtConfig());
                    endpoint = firstText(ext, "endpoint", "wsUrl", "url");
                    upstreamModel = firstText(ext, "upstreamModel", "upstream_model");
                    pricePerMinute = firstDouble(ext, "pricePerMinute", "price_per_minute");
                } catch (Exception ignored) {
                }
            }
            if (!StringUtils.hasText(endpoint)) {
                endpoint = provider.getBaseUrl();
            }
            endpoint = endpoint == null ? null : endpoint.trim();
            if (endpoint == null || endpoint.isEmpty()) {
                log.warn("[z-llm] Realtime ASR rejected: model={} endpoint missing", service);
                return null;
            }
            String lower = endpoint.toLowerCase();
            if (!lower.startsWith("ws://") && !lower.startsWith("wss://")) {
                log.warn("[z-llm] Realtime ASR rejected: model={} endpoint is not ws/wss", service);
                return null;
            }
            String apiKey = provider.getApiKey();
            if (!StringUtils.hasText(apiKey)) {
                log.warn("[z-llm] Realtime ASR rejected: model={} apiKey missing", service);
                return null;
            }
            String upstream = StringUtils.hasText(upstreamModel) ? upstreamModel.trim() : service;
            return new RealtimeAsrTarget(service, upstream, endpoint, apiKey.trim(), pricePerMinute);
        } catch (Exception e) {
            log.warn("[z-llm] realtime ASR query failed for model={}: {}", service, e.getMessage());
            return null;
        }
    }

    private String defaultModelFromDb() {
        if (modelMapper == null) {
            return null;
        }
        try {
            LambdaQueryWrapper<LlmModel> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(LlmModel::getEnabled, 1)
                    .eq(LlmModel::getModelType, MODEL_TYPE_ASR)
                    .last("LIMIT 1");
            LlmModel m = modelMapper.selectOne(wrapper);
            return m != null ? m.getModelCode() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Double firstDouble(JsonNode ext, String... names) {
        if (ext == null || !ext.isObject()) {
            return null;
        }
        for (String name : names) {
            JsonNode n = ext.get(name);
            if (n != null && n.isNumber()) {
                return n.asDouble();
            }
            if (n != null && n.isTextual()) {
                try {
                    return Double.parseDouble(n.asText().trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private static String firstText(JsonNode ext, String... names) {
        if (ext == null || !ext.isObject()) {
            return null;
        }
        for (String name : names) {
            JsonNode n = ext.get(name);
            if (n != null && n.isTextual() && !n.asText().trim().isEmpty()) {
                return n.asText().trim();
            }
        }
        return null;
    }

    // ── 静态配置兜底（与 starter 的 StaticRealtimeAsrTargetResolver 同口径）──

    private RealtimeAsrTarget resolveStatic(String model) {
        if (properties == null) {
            return null;
        }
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
        if (requested != null && defaultModel != null && !requested.equals(defaultModel)
                && !requested.equals(upstreamModel)) {
            return null;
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

    private String staticDefaultModel() {
        if (properties == null || properties.getRealtimeAsr() == null) {
            return null;
        }
        String m = trim(properties.getRealtimeAsr().getDefaultModel());
        return m != null ? m : trim(properties.getRealtimeAsr().getUpstreamModel());
    }

    private static String trim(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }
}
