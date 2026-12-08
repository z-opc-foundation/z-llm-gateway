package com.zifang.z.llm.gateway.config.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.zifang.z.meta.api.annotation.BizField;
import com.zifang.z.meta.api.annotation.BizModel;

import java.time.LocalDateTime;

/**
 * LLM 网关调用明细 (每次调用一条, 成功与失败都记).
 *
 * <p>与遗留的 z_llm_usage_record (旧网关 z-agent-llm-gateway 的表) 无关:
 * 本表归 z-llm-gateway 自己写, 字段口径按新网关的事实模型设计.
 */
@BizModel(name = "z_llm_gateway_usage_record", module = "z-llm-gateway", description = "LLM 网关调用明细")
@TableName("z_llm_gateway_usage_record")
public class LlmGatewayUsageRecord {

    @TableId(type = IdType.AUTO)
    @BizField(name = "id", type = BizField.FieldType.INTEGER)
    private Long id;

    /** 网关为本次调用生成的请求 id. */
    @BizField(name = "requestId", type = BizField.FieldType.STRING)
    private String requestId;

    @BizField(name = "apiKeyId", type = BizField.FieldType.STRING)
    private String apiKeyId;

    @BizField(name = "tenantCode", type = BizField.FieldType.STRING)
    private String tenantCode;

    /** chat / stream / embeddings / multimodal. */
    @BizField(name = "protocol", type = BizField.FieldType.STRING)
    private String protocol;

    /** 调用方请求里的原始 model. */
    @BizField(name = "requestedModel", type = BizField.FieldType.STRING)
    private String requestedModel;

    /** 路由后的规范 model (vendor/bareModel). */
    @BizField(name = "servedModel", type = BizField.FieldType.STRING)
    private String servedModel;

    @BizField(name = "vendor", type = BizField.FieldType.STRING)
    private String vendor;

    /** 实际服务的凭据别名. */
    @BizField(name = "credentialAlias", type = BizField.FieldType.STRING)
    private String credentialAlias;

    @BizField(name = "stream", type = BizField.FieldType.INTEGER)
    private Integer stream;

    @BizField(name = "promptTokens", type = BizField.FieldType.INTEGER)
    private Long promptTokens;

    @BizField(name = "completionTokens", type = BizField.FieldType.INTEGER)
    private Long completionTokens;

    @BizField(name = "totalTokens", type = BizField.FieldType.INTEGER)
    private Long totalTokens;

    @BizField(name = "cost", type = BizField.FieldType.STRING)
    private Double cost;

    /** 1 = 该模型没配单价, 成本按 0 计. */
    @BizField(name = "unpriced", type = BizField.FieldType.INTEGER)
    private Integer unpriced;

    /** 计费命中的标价版本 (DB 管理价 id; 静态配置价 0; 未配价/失败 -1). */
    @BizField(name = "priceVersion", type = BizField.FieldType.INTEGER)
    private Long priceVersion;

    /** 缓存命中 token (promptTokens 的子集). */
    @BizField(name = "cacheReadTokens", type = BizField.FieldType.INTEGER)
    private Long cacheReadTokens;

    /** 缓存写回 token (promptTokens 的子集). */
    @BizField(name = "cacheWriteTokens", type = BizField.FieldType.INTEGER)
    private Long cacheWriteTokens;

    /** 计费档位: PEAK / OFF_PEAK; null = 未分档或未配价. */
    @BizField(name = "priceTier", type = BizField.FieldType.STRING)
    private String priceTier;

    /** success / failed. */
    @BizField(name = "status", type = BizField.FieldType.STRING)
    private String status;

    @BizField(name = "errorCode", type = BizField.FieldType.STRING)
    private String errorCode;

    @BizField(name = "httpStatus", type = BizField.FieldType.INTEGER)
    private Integer httpStatus;

    @BizField(name = "durationMs", type = BizField.FieldType.INTEGER)
    private Long durationMs;

    /** 流式首块耗时 (毫秒); 非流式为 null. */
    @BizField(name = "ttftMs", type = BizField.FieldType.INTEGER)
    private Long ttftMs;

    /** 跨凭据尝试次数; 未知记 -1. */
    @BizField(name = "attempts", type = BizField.FieldType.INTEGER)
    private Integer attempts;

    /** 请求开始时间 (epoch millis, 由网关记录; gmt_create 是落库时间, 两者可能相差队列延迟). */
    @BizField(name = "startedAtMs", type = BizField.FieldType.INTEGER)
    private Long startedAtMs;

    @BizField(name = "gmtCreate", type = BizField.FieldType.DATETIME)
    private LocalDateTime gmtCreate;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getApiKeyId() {
        return apiKeyId;
    }

    public void setApiKeyId(String apiKeyId) {
        this.apiKeyId = apiKeyId;
    }

    public String getTenantCode() {
        return tenantCode;
    }

    public void setTenantCode(String tenantCode) {
        this.tenantCode = tenantCode;
    }

    public String getProtocol() {
        return protocol;
    }

    public void setProtocol(String protocol) {
        this.protocol = protocol;
    }

    public String getRequestedModel() {
        return requestedModel;
    }

    public void setRequestedModel(String requestedModel) {
        this.requestedModel = requestedModel;
    }

    public String getServedModel() {
        return servedModel;
    }

    public void setServedModel(String servedModel) {
        this.servedModel = servedModel;
    }

    public String getVendor() {
        return vendor;
    }

    public void setVendor(String vendor) {
        this.vendor = vendor;
    }

    public String getCredentialAlias() {
        return credentialAlias;
    }

    public void setCredentialAlias(String credentialAlias) {
        this.credentialAlias = credentialAlias;
    }

    public Integer getStream() {
        return stream;
    }

    public void setStream(Integer stream) {
        this.stream = stream;
    }

    public Long getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Long promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Long getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Long completionTokens) {
        this.completionTokens = completionTokens;
    }

    public Long getTotalTokens() {
        return totalTokens;
    }

    public void setTotalTokens(Long totalTokens) {
        this.totalTokens = totalTokens;
    }

    public Double getCost() {
        return cost;
    }

    public void setCost(Double cost) {
        this.cost = cost;
    }

    public Integer getUnpriced() {
        return unpriced;
    }

    public void setUnpriced(Integer unpriced) {
        this.unpriced = unpriced;
    }

    public Long getPriceVersion() {
        return priceVersion;
    }

    public void setPriceVersion(Long priceVersion) {
        this.priceVersion = priceVersion;
    }

    public Long getCacheReadTokens() {
        return cacheReadTokens;
    }

    public void setCacheReadTokens(Long cacheReadTokens) {
        this.cacheReadTokens = cacheReadTokens;
    }

    public Long getCacheWriteTokens() {
        return cacheWriteTokens;
    }

    public void setCacheWriteTokens(Long cacheWriteTokens) {
        this.cacheWriteTokens = cacheWriteTokens;
    }

    public String getPriceTier() {
        return priceTier;
    }

    public void setPriceTier(String priceTier) {
        this.priceTier = priceTier;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public Integer getHttpStatus() {
        return httpStatus;
    }

    public void setHttpStatus(Integer httpStatus) {
        this.httpStatus = httpStatus;
    }

    public Long getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(Long durationMs) {
        this.durationMs = durationMs;
    }

    public Long getTtftMs() {
        return ttftMs;
    }

    public void setTtftMs(Long ttftMs) {
        this.ttftMs = ttftMs;
    }

    public Integer getAttempts() {
        return attempts;
    }

    public void setAttempts(Integer attempts) {
        this.attempts = attempts;
    }

    public Long getStartedAtMs() {
        return startedAtMs;
    }

    public void setStartedAtMs(Long startedAtMs) {
        this.startedAtMs = startedAtMs;
    }

    public LocalDateTime getGmtCreate() {
        return gmtCreate;
    }

    public void setGmtCreate(LocalDateTime gmtCreate) {
        this.gmtCreate = gmtCreate;
    }
}
