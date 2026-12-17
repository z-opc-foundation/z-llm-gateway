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

    public RealtimeAsrTarget(String model, String upstreamModel, String endpoint, String apiKey) {
        this.model = model;
        this.upstreamModel = upstreamModel;
        this.endpoint = endpoint;
        this.apiKey = apiKey;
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
}
