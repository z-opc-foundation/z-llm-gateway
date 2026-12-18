package com.zifang.z.llm.gateway.core.usage;

/**
 * 持久化成本账本查询条件。时间窗口为 {@code [fromMs, toMs)}。
 */
public class UsageLedgerQuery {

    public static final String GROUP_DAY = "day";
    public static final String GROUP_KEY = "key";
    public static final String GROUP_MODEL = "model";
    public static final String GROUP_TENANT = "tenant";
    public static final String GROUP_VENDOR = "vendor";
    public static final String GROUP_PROTOCOL = "protocol";
    public static final String GROUP_NONE = "none";

    private Long fromMs;
    private Long toMs;
    /** 默认 day；可选 key / model / tenant / vendor / protocol / none。 */
    private String groupBy = GROUP_DAY;
    private String tenantCode;
    private String apiKeyId;
    private String model;
    private String status;
    private String vendor;
    private String protocol;

    public Long getFromMs() {
        return fromMs;
    }

    public UsageLedgerQuery setFromMs(Long fromMs) {
        this.fromMs = fromMs;
        return this;
    }

    public Long getToMs() {
        return toMs;
    }

    public UsageLedgerQuery setToMs(Long toMs) {
        this.toMs = toMs;
        return this;
    }

    public String getGroupBy() {
        return groupBy;
    }

    public UsageLedgerQuery setGroupBy(String groupBy) {
        this.groupBy = groupBy;
        return this;
    }

    public String getTenantCode() {
        return tenantCode;
    }

    public UsageLedgerQuery setTenantCode(String tenantCode) {
        this.tenantCode = tenantCode;
        return this;
    }

    public String getApiKeyId() {
        return apiKeyId;
    }

    public UsageLedgerQuery setApiKeyId(String apiKeyId) {
        this.apiKeyId = apiKeyId;
        return this;
    }

    public String getModel() {
        return model;
    }

    public UsageLedgerQuery setModel(String model) {
        this.model = model;
        return this;
    }

    public String getStatus() {
        return status;
    }

    public UsageLedgerQuery setStatus(String status) {
        this.status = status;
        return this;
    }

    public String getVendor() {
        return vendor;
    }

    public UsageLedgerQuery setVendor(String vendor) {
        this.vendor = vendor;
        return this;
    }

    public String getProtocol() {
        return protocol;
    }

    public UsageLedgerQuery setProtocol(String protocol) {
        this.protocol = protocol;
        return this;
    }
}
