package com.zifang.z.llm.gateway.core.properties;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网关配置根 — z.llm.* 配置树.
 *
 * <p>credentials: 后端 vendor 凭据列表 (每个 vendor 可配多个 AK 做兜底/轮询).
 * <p>apiKeys: 对外接入凭证列表 (网关签发, 调用方凭此鉴权).
 * <p>exposeAdmin: 是否注册 z-llm-admin 的控制面端点 (默认 false). 该开关由 z-llm-admin 的
 * {@code ZLlmAdminAutoConfiguration} 与两个控制器各自读取, 引入 z-llm-admin 且值为 true 才注册.
 */
@ConfigurationProperties(prefix = "z.llm")
public class GatewayProperties {

    /** 凭据列表. */
    @NestedConfigurationProperty
    private List<LlmCredential> credentials = new ArrayList<>();

    /** API Key 列表. */
    @NestedConfigurationProperty
    private List<ApiKey> apiKeys = new ArrayList<>();

    /** 是否暴露 admin 端点. */
    private boolean exposeAdmin = false;

    /**
     * 控制面管理令牌 (可选). 非空时 /z-llm/admin/** 必须带 {@code X-Admin-Token}
     * (或 {@code Authorization: Bearer <token>}) 且与之常量时间相等, 否则 401.
     *
     * <p>为空 = 不校验 (向后兼容; 仅建议在已由前置网关做鉴权的内网部署使用).
     * 控制面能列出凭据、改额度、停用 key, 公网/共享环境务必配上.
     */
    private String adminToken;

    /**
     * 运行时 API Key 状态持久化文件路径 (可选).
     *
     * <p>已签发 key、额度调整、停用等运行期变更默认只存内存 (重启回配置值);
     * 非空时把这份「运行期增量」落到指定 JSON 文件, 重启自动恢复, 便于按 key 长期对账.
     * 空 = 不持久化 (向后兼容).
     */
    private String apiKeyStorePath;

    /**
     * 运维覆盖层凭据的落盘路径 (可选).
     *
     * <p>控制面直接改上游凭据 (alias/apiKey/baseUrl…) 时, 若配了这个路径, 改动会落盘,
     * 重启后自动恢复; 不配则纯内存态 (重启后覆盖丢失)。
     * <p>文件里含上游 apiKey 明文, 路径必须放在运行方能管控的位置。
     */
    private String credentialStorePath;

    /** 默认最大 token 上限 (越权拒绝). */
    private Integer maxTokensLimit = 32768;

    /** 是否启用限流. */
    private boolean rateLimitEnabled = true;

    /** 单 key 最大并发 in-flight 请求数; <=0 表示不限并发. */
    private Integer maxConcurrentRequests = 0;

    /**
     * 流式请求是否替客户端补 {@code stream_options.include_usage=true}.
     * <p>OpenAI 只在带该参数时才在最后一个 chunk 里回 usage; 但部分自建兼容端点
     * 会对未知的 stream_options 报 400, 因此默认 false, 由部署方按上游能力打开.
     */
    private boolean injectStreamUsage = false;

    /** 是否强制 ApiKey 的 allowedModels / allowedVendors 白名单. */
    private boolean enforceKeyRestrictions = true;

    /**
     * 是否启用<b>租户隔离</b> (请求 {@code Tenant-Code} 头维度).
     *
     * <p>开启后, 绑定 {@code tenantCode} 的 ApiKey 在鉴权时要求请求所声明的租户
     * (默认头 {@code Tenant-Code}, 见 {@link #tenantHeader}) 与其一致, 否则 403.
     * <p>未绑定租户的平台级 key 不受影响 (任意租户可调, 由外部网关/应用按需兜底).
     */
    private boolean tenantIsolationEnabled = false;

    /** 租户隔离用到的请求头名 (默认 {@code Tenant-Code}, 与 z-team 惯例一致). */
    private String tenantHeader = "Tenant-Code";

    /** 失败重试 / 凭据冷却. */
    @NestedConfigurationProperty
    private Retry retry = new Retry();

    /**
     * 模型别名表: 请求里的 model → 网关内部 "vendor/model" 形式.
     * <p>用于让裸 model 名 (OpenAI SDK 只发 "gpt-4o") 与含斜杠的三方 model id
     * (如 "meta-llama/Llama-3.1-70B") 都能命中正确的 vendor.
     */
    private Map<String, String> modelAliases = new LinkedHashMap<>();

    /** 模型计价表 (每百万 token 单价, 美元), key 为 "vendor/model". */
    @NestedConfigurationProperty
    private Map<String, Price> pricing = new LinkedHashMap<>();

    /**
     * 忙时窗口开始 (东八区, 含), 默认 08:00. 该模型配了忙时价时, 落账时刻落在本窗口内按忙时价计.
     */
    private java.time.LocalTime peakWindowStart = java.time.LocalTime.of(8, 0);

    /** 忙时窗口结束 (东八区, 不含), 默认 22:00. */
    private java.time.LocalTime peakWindowEnd = java.time.LocalTime.of(22, 0);

    /** 计费币种标记, 仅用于 /usage 接口回显. */
    private String currency = "USD";

    /**
     * 是否拒绝没有配价的模型调用.
     * <p>默认 false (未配价按 0 成本计并计入 unpricedRequests); 打开后计费口径才是硬约束:
     * 没价的模型直接 403, 防止"免费白嫖一台没标价的贵模型".
     */
    private boolean rejectUnpriced = false;

    /**
     * 每张图片输入的 token 估算值 (用于图片输入价计费).
     * <p>上游 usage 的 prompt_tokens 已含图片 token 且不单列, 网关只能按张数估算;
     * 0 (默认) = 不做图片拆分计费, 图片 token 随 prompt 价走.
     */
    private long imageTokenEstimatePerImage = 0L;

    /**
     * 带图片 part 的请求是否走"网关直连上游 OpenAI 兼容端点".
     * <p>kernel 的 provider 只把 {@code Msg.content} 当纯文本下发, 经它转发的图片会被静默丢掉;
     * 打开后网关对 openai / deepseek / qwen 三家绕过 provider 直连, 图片才真能到模型。
     */
    private boolean relayMultimodal = true;

    /**
     * 直连关闭 (或 vendor 非 OpenAI 兼容) 时, 是否允许把多模态摊平成纯文本继续服务.
     * <p>默认 false: 宁可显式报错, 也不要返回一个"根本没看到图"的回答。
     */
    private boolean allowMultimodalDowngrade = false;

    /** 网关直连上游的连接超时 (秒). */
    private int upstreamConnectTimeoutSec = 10;

    /** 网关直连上游的读超时 (秒); 流式长回答要留足. */
    private int upstreamReadTimeoutSec = 300;

    /** 网关直连上游的写超时 (秒). */
    private int upstreamWriteTimeoutSec = 60;

    /** 单次 /v1/embeddings 最多允许几条输入 (OpenAI 上限 2048). */
    private int maxEmbeddingBatch = 2048;

    /**
     * 裸 embedding 模型名 (如 "text-embedding-3-small") 归属的 vendor.
     * <p>kernel provider 的 supportsModel 只声明对话模型, 向量模型走那条路必然 404,
     * 因此 embeddings 路由需要这个显式归属; 未配置时若只配了一个 OpenAI 兼容 vendor 则自动选中它。
     */
    private String embeddingVendor;

    /**
     * 裸 rerank 模型名 (如 "gte-rerank") 归属的 vendor.
     * <p>与 {@link #embeddingVendor} 同理: rerank 模型不在 provider 声明的对话模型清单里;
     * 目前只有 dashscope 提供 rerank 端点, 未配置时若只配了一个可 rerank 的 vendor 则自动归它。
     */
    private String rerankVendor;

    /** 单次 /v1/rerank 最多允许几条文档; 0 (默认) = 不限, 由部署方按上游约束设置. */
    private int maxRerankBatch = 0;

    /**
     * 调用明细内存环形缓冲的容量 (条数).
     *
     * <p>每条调用在缓冲里保留一份事实记录 (模型/凭据/耗时/TTFT/token/成本/结果),
     * 供控制面 {@code GET /z-llm/admin/records} 查询. 攒满丢最旧; 落库等旁路实现不受
     * 本容量限制. 调大按内存预算: 每条约 400 字节堆.
     */
    private Integer callRecordBufferSize = 1000;

    /**
     * 实时语音 ASR WebSocket 代理（/v1/realtime/asr 与 /v1/ws/realtime-asr）.
     * <p>静态配置兜底：配置面（z-llm-config）的 ASR 模型行优先，未命中时回落到这里的
     * upstreamUrl/upstreamApiKey/upstreamModel。
     */
    @NestedConfigurationProperty
    private RealtimeAsr realtimeAsr = new RealtimeAsr();

    public static class RealtimeAsr {
        /** 是否启用实时 ASR 代理（默认 true；引入 starter 且宿主开启 WebSocket 即生效）。 */
        private boolean enabled = true;
        /** 上游 ws/wss 地址（兜底路径必填）。 */
        private String upstreamUrl;
        /** 上游 Bearer 凭据。 */
        private String upstreamApiKey;
        /** 上游真实模型名（run-task payload.model 改写成它）。 */
        private String upstreamModel;
        /** 对外暴露的模型名（请求未带 ?model= 时使用）；缺省取 upstreamModel。 */
        private String defaultModel;
        /** 实时 ASR 计费单价（每分钟，币种取 z.llm.currency）；null = 未配价。 */
        private Double pricePerMinute;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getUpstreamUrl() {
            return upstreamUrl;
        }

        public void setUpstreamUrl(String upstreamUrl) {
            this.upstreamUrl = upstreamUrl;
        }

        public String getUpstreamApiKey() {
            return upstreamApiKey;
        }

        public void setUpstreamApiKey(String upstreamApiKey) {
            this.upstreamApiKey = upstreamApiKey;
        }

        public String getUpstreamModel() {
            return upstreamModel;
        }

        public void setUpstreamModel(String upstreamModel) {
            this.upstreamModel = upstreamModel;
        }

        public String getDefaultModel() {
            return defaultModel;
        }

        public void setDefaultModel(String defaultModel) {
            this.defaultModel = defaultModel;
        }

        public Double getPricePerMinute() {
            return pricePerMinute;
        }

        public void setPricePerMinute(Double pricePerMinute) {
            this.pricePerMinute = pricePerMinute;
        }
    }

    public static class Retry {
        /** 是否启用跨凭据 failover. */
        private boolean enabled = true;
        /** 单次请求最多尝试几个凭据 (含首个). */
        private int maxAttempts = 3;
        /**
         * 跨凭据重试的<b>总时长预算</b>（毫秒）. {@code 0} 表示不限.
         *
         * <p>为什么需要它：{@code maxAttempts} 只约束<b>次数</b>，而每次尝试都要跑一遍真实的
         * 上游调用。总挂起时间因此是 {@code min(maxAttempts, 凭据池大小) × 单次上游超时}
         * 再加退避——按本仓默认（3 次 × {@code upstream-read-timeout-sec=300} + 连接超时 10s）
         * 最坏约 <b>930 秒</b>，整条链路占着一个 servlet 请求线程。改 {@code maxAttempts}
         * 会把这个乘积线性放大，而没有任何配置项能看见它。</p>
         *
         * <p>设为 {@code > 0} 后即为硬上限：预算用尽就停止换凭据，直接返回失败，
         * <b>并且不再退避</b>（调用方注定要收到池耗尽错误，让它在请求线程上多睡一轮没有意义）。</p>
         *
         * <p>取值要<b>大于单次上游超时</b>，否则第一次尝试结束时预算就已用尽，
         * failover 等于关闭——流式长回答本来就靠那个读超时兜着。</p>
         */
        private long maxElapsedMs = 0L;
        /** 每次重试前的基准退避毫秒 (按尝试次数线性放大). */
        private long backoffMs = 200L;
        /** 凭据被打上冷却的时长. */
        private long cooldownMs = 30_000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getMaxElapsedMs() {
            return maxElapsedMs;
        }

        public void setMaxElapsedMs(long maxElapsedMs) {
            this.maxElapsedMs = maxElapsedMs;
        }

        public long getBackoffMs() {
            return backoffMs;
        }

        public void setBackoffMs(long backoffMs) {
            this.backoffMs = backoffMs;
        }

        public long getCooldownMs() {
            return cooldownMs;
        }

        public void setCooldownMs(long cooldownMs) {
            this.cooldownMs = cooldownMs;
        }
    }

    public static class Price {
        private double promptPerMillion;
        private double completionPerMillion;
        /** 图片输入价 (每百万 token); null = 按 prompt 价计. */
        private Double imageInputPerMillion;
        /** 缓存命中价 (每百万 token); null = 缓存命中部分免费 (配了才计). */
        private Double cacheReadPerMillion;
        /** 缓存写回价 (每百万 token); null = 回落输入价 (缓存写入绝不按 0 计). */
        private Double cacheWritePerMillion;
        /** 忙时输入价; null = 该模型输入不分档 (回落实时价). */
        private Double peakInputPerMillion;
        /** 忙时输出价; null = 回落实时输出价. */
        private Double peakOutputPerMillion;
        /** 忙时缓存命中价; null = 回落实时缓存命中价. */
        private Double peakCacheReadPerMillion;
        /** 忙时缓存写回价; null = 回落实时缓存写回价. */
        private Double peakCacheWritePerMillion;
        /** 售价折扣 (0-1], 标价 × 折扣 = 实收; null = 无折扣. */
        private Double discount;

        public Price() {
        }

        public Price(double promptPerMillion, double completionPerMillion) {
            this.promptPerMillion = promptPerMillion;
            this.completionPerMillion = completionPerMillion;
        }

        public double getPromptPerMillion() {
            return promptPerMillion;
        }

        public void setPromptPerMillion(double promptPerMillion) {
            this.promptPerMillion = promptPerMillion;
        }

        public double getCompletionPerMillion() {
            return completionPerMillion;
        }

        public void setCompletionPerMillion(double completionPerMillion) {
            this.completionPerMillion = completionPerMillion;
        }

        public Double getImageInputPerMillion() {
            return imageInputPerMillion;
        }

        public void setImageInputPerMillion(Double imageInputPerMillion) {
            this.imageInputPerMillion = imageInputPerMillion;
        }

        public Double getCacheReadPerMillion() {
        return cacheReadPerMillion;
    }

    public void setCacheReadPerMillion(Double cacheReadPerMillion) {
        this.cacheReadPerMillion = cacheReadPerMillion;
    }

    public Double getCacheWritePerMillion() {
        return cacheWritePerMillion;
    }

    public void setCacheWritePerMillion(Double cacheWritePerMillion) {
        this.cacheWritePerMillion = cacheWritePerMillion;
    }

    public Double getPeakInputPerMillion() {
        return peakInputPerMillion;
    }

    public void setPeakInputPerMillion(Double peakInputPerMillion) {
        this.peakInputPerMillion = peakInputPerMillion;
    }

    public Double getPeakOutputPerMillion() {
        return peakOutputPerMillion;
    }

    public void setPeakOutputPerMillion(Double peakOutputPerMillion) {
        this.peakOutputPerMillion = peakOutputPerMillion;
    }

    public Double getPeakCacheReadPerMillion() {
        return peakCacheReadPerMillion;
    }

    public void setPeakCacheReadPerMillion(Double peakCacheReadPerMillion) {
        this.peakCacheReadPerMillion = peakCacheReadPerMillion;
    }

    public Double getPeakCacheWritePerMillion() {
        return peakCacheWritePerMillion;
    }

    public void setPeakCacheWritePerMillion(Double peakCacheWritePerMillion) {
        this.peakCacheWritePerMillion = peakCacheWritePerMillion;
    }

    public Double getDiscount() {
            return discount;
        }

        public void setDiscount(Double discount) {
            this.discount = discount;
        }
    }

    public List<LlmCredential> getCredentials() {
        return credentials;
    }

    public void setCredentials(List<LlmCredential> credentials) {
        this.credentials = credentials;
    }

    public List<ApiKey> getApiKeys() {
        return apiKeys;
    }

    public void setApiKeys(List<ApiKey> apiKeys) {
        this.apiKeys = apiKeys;
    }

    public boolean isExposeAdmin() {
        return exposeAdmin;
    }

    public void setExposeAdmin(boolean exposeAdmin) {
        this.exposeAdmin = exposeAdmin;
    }

    public String getAdminToken() {
        return adminToken;
    }

    public void setAdminToken(String adminToken) {
        this.adminToken = adminToken;
    }

    public String getApiKeyStorePath() {
        return apiKeyStorePath;
    }

    public void setApiKeyStorePath(String apiKeyStorePath) {
        this.apiKeyStorePath = apiKeyStorePath;
    }

    public String getCredentialStorePath() {
        return credentialStorePath;
    }

    public void setCredentialStorePath(String credentialStorePath) {
        this.credentialStorePath = credentialStorePath;
    }

    public Integer getMaxTokensLimit() {
        return maxTokensLimit;
    }

    public void setMaxTokensLimit(Integer maxTokensLimit) {
        this.maxTokensLimit = maxTokensLimit;
    }

    public boolean isRateLimitEnabled() {
        return rateLimitEnabled;
    }

    public Integer getMaxConcurrentRequests() {
        return maxConcurrentRequests;
    }

    public void setMaxConcurrentRequests(Integer maxConcurrentRequests) {
        this.maxConcurrentRequests = maxConcurrentRequests;
    }

    public boolean isInjectStreamUsage() {
        return injectStreamUsage;
    }

    public void setInjectStreamUsage(boolean injectStreamUsage) {
        this.injectStreamUsage = injectStreamUsage;
    }

    public void setRateLimitEnabled(boolean rateLimitEnabled) {
        this.rateLimitEnabled = rateLimitEnabled;
    }

    public boolean isEnforceKeyRestrictions() {
        return enforceKeyRestrictions;
    }

    public void setEnforceKeyRestrictions(boolean enforceKeyRestrictions) {
        this.enforceKeyRestrictions = enforceKeyRestrictions;
    }

    public boolean isTenantIsolationEnabled() {
        return tenantIsolationEnabled;
    }

    public void setTenantIsolationEnabled(boolean tenantIsolationEnabled) {
        this.tenantIsolationEnabled = tenantIsolationEnabled;
    }

    public String getTenantHeader() {
        return tenantHeader;
    }

    public void setTenantHeader(String tenantHeader) {
        this.tenantHeader = tenantHeader == null ? "Tenant-Code" : tenantHeader;
    }

    public Retry getRetry() {
        return retry;
    }

    public void setRetry(Retry retry) {
        this.retry = retry == null ? new Retry() : retry;
    }

    public Map<String, String> getModelAliases() {
        return modelAliases;
    }

    public void setModelAliases(Map<String, String> modelAliases) {
        this.modelAliases = modelAliases == null ? new LinkedHashMap<>() : modelAliases;
    }

    public java.time.LocalTime getPeakWindowStart() {
        return peakWindowStart;
    }

    public void setPeakWindowStart(java.time.LocalTime peakWindowStart) {
        this.peakWindowStart = peakWindowStart;
    }

    public java.time.LocalTime getPeakWindowEnd() {
        return peakWindowEnd;
    }

    public void setPeakWindowEnd(java.time.LocalTime peakWindowEnd) {
        this.peakWindowEnd = peakWindowEnd;
    }

    public Map<String, Price> getPricing() {
        return pricing;
    }

    public void setPricing(Map<String, Price> pricing) {
        this.pricing = pricing == null ? new LinkedHashMap<>() : pricing;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public boolean isRejectUnpriced() {
        return rejectUnpriced;
    }

    public void setRejectUnpriced(boolean rejectUnpriced) {
        this.rejectUnpriced = rejectUnpriced;
    }

    public long getImageTokenEstimatePerImage() {
        return imageTokenEstimatePerImage;
    }

    public void setImageTokenEstimatePerImage(long imageTokenEstimatePerImage) {
        this.imageTokenEstimatePerImage = imageTokenEstimatePerImage;
    }

    public boolean isRelayMultimodal() {
        return relayMultimodal;
    }

    public void setRelayMultimodal(boolean relayMultimodal) {
        this.relayMultimodal = relayMultimodal;
    }

    public boolean isAllowMultimodalDowngrade() {
        return allowMultimodalDowngrade;
    }

    public void setAllowMultimodalDowngrade(boolean allowMultimodalDowngrade) {
        this.allowMultimodalDowngrade = allowMultimodalDowngrade;
    }

    public int getUpstreamConnectTimeoutSec() {
        return upstreamConnectTimeoutSec;
    }

    public void setUpstreamConnectTimeoutSec(int upstreamConnectTimeoutSec) {
        this.upstreamConnectTimeoutSec = upstreamConnectTimeoutSec;
    }

    public int getUpstreamReadTimeoutSec() {
        return upstreamReadTimeoutSec;
    }

    public void setUpstreamReadTimeoutSec(int upstreamReadTimeoutSec) {
        this.upstreamReadTimeoutSec = upstreamReadTimeoutSec;
    }

    public int getUpstreamWriteTimeoutSec() {
        return upstreamWriteTimeoutSec;
    }

    public void setUpstreamWriteTimeoutSec(int upstreamWriteTimeoutSec) {
        this.upstreamWriteTimeoutSec = upstreamWriteTimeoutSec;
    }

    public int getMaxEmbeddingBatch() {
        return maxEmbeddingBatch;
    }

    public void setMaxEmbeddingBatch(int maxEmbeddingBatch) {
        this.maxEmbeddingBatch = maxEmbeddingBatch;
    }

    public String getEmbeddingVendor() {
        return embeddingVendor;
    }

    public void setEmbeddingVendor(String embeddingVendor) {
        this.embeddingVendor = embeddingVendor;
    }

    public String getRerankVendor() {
        return rerankVendor;
    }

    public void setRerankVendor(String rerankVendor) {
        this.rerankVendor = rerankVendor;
    }

    public int getMaxRerankBatch() {
        return maxRerankBatch;
    }

    public void setMaxRerankBatch(int maxRerankBatch) {
        this.maxRerankBatch = maxRerankBatch;
    }

    public Integer getCallRecordBufferSize() {
        return callRecordBufferSize;
    }

    public void setCallRecordBufferSize(Integer callRecordBufferSize) {
        this.callRecordBufferSize = callRecordBufferSize;
    }

    public RealtimeAsr getRealtimeAsr() {
        return realtimeAsr;
    }

    public void setRealtimeAsr(RealtimeAsr realtimeAsr) {
        this.realtimeAsr = realtimeAsr != null ? realtimeAsr : new RealtimeAsr();
    }
}
