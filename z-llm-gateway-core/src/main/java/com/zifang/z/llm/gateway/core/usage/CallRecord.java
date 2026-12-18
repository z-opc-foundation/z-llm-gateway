package com.zifang.z.llm.gateway.core.usage;

/**
 * 一次网关调用的明细记录 — 与 {@link UsageLedger.Record} 的聚合口径互补:
 * 台账回答"这个 key 一共用了多少", 本类回答"具体某一次调用发生了什么".
 *
 * <p>失败调用同样记录 (无 token / 无成本), 用于定位"哪次调用坏了、坏在哪个凭据上".
 *
 * <p>本类只承载事实, 不携带请求/响应正文 — 任何落库或展示路径都拿不到用户内容.
 */
public class CallRecord {

    /** 服务结果: 成功. */
    public static final String STATUS_SUCCESS = "success";
    /** 服务结果: 失败 (上游故障/配额拒绝/路由失败等, 以 errorCode 区分). */
    public static final String STATUS_FAILED = "failed";

    /** 协议面: OpenAI chat (非流式). */
    public static final String PROTOCOL_CHAT = "chat";
    /** 协议面: OpenAI chat (SSE 流式), 含多模态直连的流式. */
    public static final String PROTOCOL_STREAM = "stream";
    /** 协议面: OpenAI embeddings. */
    public static final String PROTOCOL_EMBEDDINGS = "embeddings";
    /** 协议面: 多模态直连 (非流式). */
    public static final String PROTOCOL_MULTIMODAL = "multimodal";
    /** 协议面: 重排序 (/v1/rerank). */
    public static final String PROTOCOL_RERANK = "rerank";
    /** 协议面: 实时语音 ASR WebSocket 会话. */
    public static final String PROTOCOL_REALTIME_ASR = "realtime_asr";

    private String requestId;
    /** 请求开始时间 (epoch millis). */
    private long startedAtMs;
    /** 整次调用耗时 (毫秒, 从进入服务到记账完成). */
    private long durationMs;
    /**
     * 流式首块到达耗时 (毫秒); 非流式调用为 {@code null}.
     * <p>是"上游慢不慢"的直接探针 — 总耗时里混杂了模型生成时间, 首块时间才是排队/网络/推理启动的成本.
     */
    private Long ttftMs;
    private String apiKeyId;
    private String tenantCode;
    /** 见本类 PROTOCOL_* 常量. */
    private String protocol;
    /** 调用方请求里的原始 model 字符串. */
    private String requestedModel;
    /** 路由后的规范 model ("vendor/bareModel"). */
    private String servedModel;
    private String vendor;
    /** 实际服务的凭据别名 (failover 后是最终接住请求的那条); 未知时为 null. */
    private String credentialAlias;
    private boolean stream;
    private long promptTokens;
    private long completionTokens;
    private long totalTokens;
    /** 本笔成本 (币种取 z.llm.currency; 未配价的模型按 0 并置 unpriced=true). */
    private double cost;
    /** true = 该模型没配单价, 成本按 0 计 (不是"上游没回 usage"). */
    private boolean unpriced;
    /** 计费命中的标价版本 (DB 管理价自增版本; 静态配置价 0; 失败/未配价 -1). */
    private long priceVersion = -1L;
    /** 缓存命中 token (promptTokens 的子集). */
    private long cacheReadTokens;
    /** 缓存写回 token (promptTokens 的子集). */
    private long cacheWriteTokens;
    /** 计费档位: PEAK / OFF_PEAK; null = 未分档或未配价. */
    private String priceTier;
    /** 资源型计费类型 (如实时 ASR 的 audio); token 型调用为 null. */
    private String resourceType;
    /** 资源用量数值 (实时 ASR 为会话时长毫秒). */
    private Long resourceUnits;
    /** 资源用量单位 (实时 ASR 为 ms). */
    private String resourceUnit;
    /** 见 STATUS_* 常量. */
    private String status;
    /** 失败时的错误码 (GatewayException#getCode); 成功为 null. */
    private String errorCode;
    /** 失败时的 HTTP 状态码; 成功为 null. */
    private Integer httpStatus;
    /** 跨凭据尝试次数 (含首个); 未知记 -1. */
    private int attempts = -1;

    public String getRequestId() {
        return requestId;
    }

    public CallRecord setRequestId(String requestId) {
        this.requestId = requestId;
        return this;
    }

    public long getStartedAtMs() {
        return startedAtMs;
    }

    public CallRecord setStartedAtMs(long startedAtMs) {
        this.startedAtMs = startedAtMs;
        return this;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public CallRecord setDurationMs(long durationMs) {
        this.durationMs = durationMs;
        return this;
    }

    public Long getTtftMs() {
        return ttftMs;
    }

    public CallRecord setTtftMs(Long ttftMs) {
        this.ttftMs = ttftMs;
        return this;
    }

    public String getApiKeyId() {
        return apiKeyId;
    }

    public CallRecord setApiKeyId(String apiKeyId) {
        this.apiKeyId = apiKeyId;
        return this;
    }

    public String getTenantCode() {
        return tenantCode;
    }

    public CallRecord setTenantCode(String tenantCode) {
        this.tenantCode = tenantCode;
        return this;
    }

    public String getProtocol() {
        return protocol;
    }

    public CallRecord setProtocol(String protocol) {
        this.protocol = protocol;
        return this;
    }

    public String getRequestedModel() {
        return requestedModel;
    }

    public CallRecord setRequestedModel(String requestedModel) {
        this.requestedModel = requestedModel;
        return this;
    }

    public String getServedModel() {
        return servedModel;
    }

    public CallRecord setServedModel(String servedModel) {
        this.servedModel = servedModel;
        return this;
    }

    public String getVendor() {
        return vendor;
    }

    public CallRecord setVendor(String vendor) {
        this.vendor = vendor;
        return this;
    }

    public String getCredentialAlias() {
        return credentialAlias;
    }

    public CallRecord setCredentialAlias(String credentialAlias) {
        this.credentialAlias = credentialAlias;
        return this;
    }

    public boolean isStream() {
        return stream;
    }

    public CallRecord setStream(boolean stream) {
        this.stream = stream;
        return this;
    }

    public long getPromptTokens() {
        return promptTokens;
    }

    public CallRecord setPromptTokens(long promptTokens) {
        this.promptTokens = promptTokens;
        return this;
    }

    public long getCompletionTokens() {
        return completionTokens;
    }

    public CallRecord setCompletionTokens(long completionTokens) {
        this.completionTokens = completionTokens;
        return this;
    }

    public long getTotalTokens() {
        return totalTokens;
    }

    public CallRecord setTotalTokens(long totalTokens) {
        this.totalTokens = totalTokens;
        return this;
    }

    public double getCost() {
        return cost;
    }

    public CallRecord setCost(double cost) {
        this.cost = cost;
        return this;
    }

    public boolean isUnpriced() {
        return unpriced;
    }

    public CallRecord setUnpriced(boolean unpriced) {
        this.unpriced = unpriced;
        return this;
    }

    public long getPriceVersion() {
        return priceVersion;
    }

    public CallRecord setPriceVersion(long priceVersion) {
        this.priceVersion = priceVersion;
        return this;
    }

    public long getCacheReadTokens() {
        return cacheReadTokens;
    }

    public CallRecord setCacheReadTokens(long cacheReadTokens) {
        this.cacheReadTokens = cacheReadTokens;
        return this;
    }

    public long getCacheWriteTokens() {
        return cacheWriteTokens;
    }

    public CallRecord setCacheWriteTokens(long cacheWriteTokens) {
        this.cacheWriteTokens = cacheWriteTokens;
        return this;
    }

    public String getPriceTier() {
        return priceTier;
    }

    public CallRecord setPriceTier(String priceTier) {
        this.priceTier = priceTier;
        return this;
    }

    public String getResourceType() {
        return resourceType;
    }

    public CallRecord setResourceType(String resourceType) {
        this.resourceType = resourceType;
        return this;
    }

    public Long getResourceUnits() {
        return resourceUnits;
    }

    public CallRecord setResourceUnits(Long resourceUnits) {
        this.resourceUnits = resourceUnits;
        return this;
    }

    public String getResourceUnit() {
        return resourceUnit;
    }

    public CallRecord setResourceUnit(String resourceUnit) {
        this.resourceUnit = resourceUnit;
        return this;
    }

    public String getStatus() {
        return status;
    }

    public CallRecord setStatus(String status) {
        this.status = status;
        return this;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public CallRecord setErrorCode(String errorCode) {
        this.errorCode = errorCode;
        return this;
    }

    public Integer getHttpStatus() {
        return httpStatus;
    }

    public CallRecord setHttpStatus(Integer httpStatus) {
        this.httpStatus = httpStatus;
        return this;
    }

    public int getAttempts() {
        return attempts;
    }

    public CallRecord setAttempts(int attempts) {
        this.attempts = attempts;
        return this;
    }

    /**
     * 从台账记录 ({@code UsageLedger.Record}) 补齐 usage 侧字段 — 单一来源, 避免两处换算口径漂移.
     */
    public CallRecord setUsage(com.zifang.z.llm.gateway.core.usage.UsageLedger.Record rec) {
        if (rec == null) {
            return this;
        }
        this.promptTokens = rec.promptTokens();
        this.completionTokens = rec.completionTokens();
        this.cacheReadTokens = rec.cacheReadTokens();
        this.cacheWriteTokens = rec.cacheWriteTokens();
        this.totalTokens = rec.promptTokens() + rec.completionTokens();
        this.cost = rec.cost();
        this.unpriced = rec.estimated();
        this.priceVersion = rec.priceVersion();
        this.priceTier = rec.priceTier();
        return this;
    }
}
