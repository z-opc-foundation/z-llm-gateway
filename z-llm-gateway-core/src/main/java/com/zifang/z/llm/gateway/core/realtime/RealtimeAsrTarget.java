package com.zifang.z.llm.gateway.core.realtime;

/**
 * 实时 ASR 代理目标：网关 AK 鉴权通过后，用此上游 endpoint + apiKey 建连。
 */
public final class RealtimeAsrTarget {

    /** 网关对外模型名（请求 ?model= 命中的名字，用于白名单校验与日志）。 */
    private final String model;
    /** 上游实时模型名（run-task 首帧 payload.model 会被改写为此值）。 */
    private final String upstreamModel;
    /** 上游 WebSocket 地址（ws:// 或 wss://）。 */
    private final String endpoint;
    /** 上游凭据（Bearer）。 */
    private final String apiKey;
    /** 计费单价（每分钟，币种取 z.llm.currency）；null = 未配价（按 0 计并记 unpriced）。 */
    private final Double pricePerMinute;

    public RealtimeAsrTarget(String model, String upstreamModel, String endpoint, String apiKey) {
        this(model, upstreamModel, endpoint, apiKey, null);
    }

    public RealtimeAsrTarget(String model, String upstreamModel, String endpoint, String apiKey,
                             Double pricePerMinute) {
        this.model = model;
        this.upstreamModel = upstreamModel;
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.pricePerMinute = pricePerMinute;
    }

    public String getModel() {
        return model;
    }

    public String getUpstreamModel() {
        return upstreamModel;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public String getApiKey() {
        return apiKey;
    }

    public Double getPricePerMinute() {
        return pricePerMinute;
    }
}
