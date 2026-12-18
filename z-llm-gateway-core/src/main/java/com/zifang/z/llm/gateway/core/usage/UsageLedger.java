package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * 用量与花费台账 — 按 (ApiKey, model) 维度累计请求数 / token / 成本.
 *
 * <p>网关原本只有限流没有记账: 调用方无法知道自己烧了多少钱, 运维也无法定位
 * 是哪个 key 在打哪个模型. 这里是记账口, 与限流解耦 (限流看窗口, 记账看累计).
 *
 * <p>单价来自 {@code z.llm.pricing}, 单位是每百万 token; 未配置价格的模型按 0 计,
 * 并计入 {@code unpricedRequests} 而不是静默当作没花销.
 */
public class UsageLedger {

    private static final Logger log = LoggerFactory.getLogger(UsageLedger.class);

    /** 单次调用的用量记录. */
    public static final class Record {
        private final String model;
        private final long promptTokens;
        private final long completionTokens;
        private final long cacheReadTokens;
        private final long cacheWriteTokens;
        private final double cost;
        private final boolean estimated;
        private final long priceVersion;
        /** 计费档位: PEAK / OFF_PEAK / null (未分档或未配价). */
        private final String priceTier;

        public Record(String model, long promptTokens, long completionTokens, double cost, boolean estimated) {
            this(model, promptTokens, completionTokens, 0L, 0L, cost, estimated, 0L, null);
        }

        public Record(String model, long promptTokens, long completionTokens, double cost,
                      boolean estimated, long priceVersion) {
            this(model, promptTokens, completionTokens, 0L, 0L, cost, estimated, priceVersion, null);
        }

        public Record(String model, long promptTokens, long completionTokens,
                      long cacheReadTokens, long cacheWriteTokens,
                      double cost, boolean estimated, long priceVersion, String priceTier) {
            this.model = model;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.cacheReadTokens = cacheReadTokens;
            this.cacheWriteTokens = cacheWriteTokens;
            this.cost = cost;
            this.estimated = estimated;
            this.priceVersion = priceVersion;
            this.priceTier = priceTier;
        }

        public String model() {
            return model;
        }

        public long promptTokens() {
            return promptTokens;
        }

        public long completionTokens() {
            return completionTokens;
        }

        public double cost() {
            return cost;
        }

        public boolean estimated() {
            return estimated;
        }

        /** 计费命中的标价版本: 静态配置价 = 0, 未配价 = -1. */
        public long priceVersion() {
            return priceVersion;
        }

        /** 缓存命中 token (promptTokens 的子集). */
        public long cacheReadTokens() {
            return cacheReadTokens;
        }

        /** 缓存写回 token (promptTokens 的子集). */
        public long cacheWriteTokens() {
            return cacheWriteTokens;
        }

        /** 计费档位 (PriceTier.dbValue()); null = 未分档或未配价. */
        public String priceTier() {
            return priceTier;
        }
    }

    private static final class Bucket {
        final AtomicLong requests = new AtomicLong();
        final AtomicLong promptTokens = new AtomicLong();
        final AtomicLong completionTokens = new AtomicLong();
        final AtomicLong cacheReadTokens = new AtomicLong();
        final AtomicLong cacheWriteTokens = new AtomicLong();
        final AtomicLong resourceMillis = new AtomicLong();
        final AtomicLong peakRequests = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final AtomicLong unpriced = new AtomicLong();
        final DoubleAdder cost = new DoubleAdder();
        volatile long lastSeenMs = System.currentTimeMillis();
    }

    private final GatewayProperties properties;
    /** 有效价解析器 (DB 管理价); null = 只用静态配置价. */
    private volatile PriceResolver priceResolver;
    /** keyId → bucket. */
    private final ConcurrentHashMap<String, Bucket> byKey = new ConcurrentHashMap<>();
    /** "keyId|model" → bucket. */
    private final ConcurrentHashMap<String, Bucket> byKeyModel = new ConcurrentHashMap<>();
    /** tenantCode → bucket (租户隔离: 运维按租户对账). */
    private final ConcurrentHashMap<String, Bucket> byTenant = new ConcurrentHashMap<>();

    public UsageLedger(GatewayProperties properties) {
        this.properties = properties;
    }

    /** 注入受管价解析器 (z-llm-gateway-config 的 DB 标价); 先于静态配置命中. */
    public void setPriceResolver(PriceResolver resolver) {
        this.priceResolver = resolver;
    }

    public Record record(ApiKey key, Vendor vendor, String bareModel,
                         long promptTokens, long completionTokens) {
        return record(key, vendor, bareModel, promptTokens, completionTokens, 0L, 0L, 0L);
    }

    /**
     * 记账 (含图片输入拆分, 缓存按 0 计).
     */
    public Record record(ApiKey key, Vendor vendor, String bareModel,
                         long promptTokens, long completionTokens, long imageTokens) {
        return record(key, vendor, bareModel, promptTokens, completionTokens, 0L, 0L, imageTokens);
    }

    /**
     * 记账 (含图片输入与缓存拆分).
     *
     * <p>{@code promptTokens} 是含缓存的总口径: cacheRead / cacheWrite 是它的子集
     * (OpenAI prompt_tokens 含缓存命中; Anthropic 侧网关已折算为 input+cacheRead+cacheWrite).
     * 成本公式: 未缓存 prompt 走输入价, 缓存命中走缓存命中价 (未配价按免费计),
     * 缓存写回走缓存写回价 (未配价回落输入价, 绝不按 0 计), 图片输入拆出走图片价.
     *
     * <p>档位在落账时刻 (响应结束) 解析: 该模型配了忙时价且时刻落在配置窗口内按忙时价,
     * 窗口外按闲时价, 未分档按原价. {@code imageTokens} 超出剩余 prompt 时封顶.
     */
    public Record record(ApiKey key, Vendor vendor, String bareModel,
                         long promptTokens, long completionTokens,
                         long cacheReadTokens, long cacheWriteTokens, long imageTokens) {
        long p = Math.max(0L, promptTokens);
        long c = Math.max(0L, completionTokens);
        long cr = Math.min(Math.max(0L, cacheReadTokens), p);
        long cw = Math.min(Math.max(0L, cacheWriteTokens), Math.max(0L, p - cr));
        long imgRaw = Math.max(0L, imageTokens);
        String canonical = vendor == null ? String.valueOf(bareModel) : vendor.code() + "/" + bareModel;
        ResolvedPrice price = priceOf(vendor, bareModel);
        PriceTier tier = PriceTier.NONE;
        double cost = 0d;
        boolean unpriced = price == null;
        long version = -1L;
        if (price != null) {
            tier = resolveTier(price);
            ResolvedPrice pv = price.tierView(tier);
            version = pv.version();
            long afterCache = Math.max(0L, p - cr - cw);
            long img = Math.min(imgRaw, afterCache);
            long plain = afterCache - img;
            Double cacheReadPrice = pv.effectiveCacheReadPerMillion();
            cost = (plain / 1_000_000d * pv.effectivePromptPerMillion()
                    + img / 1_000_000d * pv.effectiveImagePerMillion()
                    + cr / 1_000_000d * (cacheReadPrice == null ? 0d : cacheReadPrice)
                    + cw / 1_000_000d * pv.effectiveCacheWritePerMillion()
                    + c / 1_000_000d * pv.effectiveCompletionPerMillion());
        }
        Record rec = new Record(canonical, p, c, cr, cw, cost, unpriced, version, tier.dbValue());
        if (key == null || key.getId() == null) {
            return rec;
        }
        boolean peak = tier == PriceTier.PEAK;
        Bucket b = bucket(byKey, key.getId());
        accumulate(b, p, c, cr, cw, cost, unpriced, peak);
        accumulate(bucket(byKeyModel, key.getId() + "|" + canonical), p, c, cr, cw, cost, unpriced, peak);
        String tc = key.getTenantCode();
        if (tc != null && !tc.isEmpty()) {
            accumulate(bucket(byTenant, tc), p, c, cr, cw, cost, unpriced, peak);
        }
        return rec;
    }

    /** 档位解析: 只对配了忙时价的模型生效, 落账时刻在忙时窗口内为 PEAK. */
    private PriceTier resolveTier(ResolvedPrice price) {
        if (!price.isTiered()) {
            return PriceTier.NONE;
        }
        PeakWindow window = new PeakWindow(properties.getPeakWindowStart(), properties.getPeakWindowEnd());
        return window.isPeak(Instant.now()) ? PriceTier.PEAK : PriceTier.OFF_PEAK;
    }

    public void recordFailure(ApiKey key) {
        recordFailure(key, null, null);
    }

    /**
     * 失败计数（按 key / key+model / tenant 三个维度同步累计）。
     *
     * <p>模型在路由前失败时 {@code vendor}/{@code bareModel} 可为 null，此时只记 key 维度。
     */
    public void recordFailure(ApiKey key, Vendor vendor, String bareModel) {
        if (key == null || key.getId() == null) {
            return;
        }
        bucket(byKey, key.getId()).failures.incrementAndGet();
        if (bareModel != null && !bareModel.isEmpty()) {
            String canonical = vendor == null ? bareModel : vendor.code() + "/" + bareModel;
            bucket(byKeyModel, key.getId() + "|" + canonical).failures.incrementAndGet();
        }
        String tc = key.getTenantCode();
        if (tc != null && !tc.isEmpty()) {
            bucket(byTenant, tc).failures.incrementAndGet();
        }
    }

    /**
     * 资源型用量记账（如实时 ASR 的音频会话时长）：按毫秒数 × 每分钟单价计成本。
     *
     * <p>单价为空按未配价处理（成本 0 且计入 unpricedRequests）。
     */
    public Record recordResource(ApiKey key, String resourceName, long resourceMillis, Double pricePerMinute) {
        long ms = Math.max(0L, resourceMillis);
        String name = resourceName == null || resourceName.isEmpty() ? "resource" : resourceName;
        boolean unpriced = pricePerMinute == null;
        double cost = unpriced ? 0d : ms / 60_000d * pricePerMinute;
        Record rec = new Record(name, 0L, 0L, 0L, 0L, cost, unpriced, unpriced ? -1L : 0L, null);
        if (key == null || key.getId() == null) {
            return rec;
        }
        accumulateResource(bucket(byKey, key.getId()), ms, cost, unpriced);
        accumulateResource(bucket(byKeyModel, key.getId() + "|" + name), ms, cost, unpriced);
        String tc = key.getTenantCode();
        if (tc != null && !tc.isEmpty()) {
            accumulateResource(bucket(byTenant, tc), ms, cost, unpriced);
        }
        return rec;
    }

    /** 累计 token 数 (供限流做 TPM 判定前的已用量查询). */
    public long totalTokens(ApiKey key) {
        if (key == null || key.getId() == null) {
            return 0L;
        }
        Bucket b = byKey.get(key.getId());
        return b == null ? 0L : b.promptTokens.get() + b.completionTokens.get();
    }

    public double totalCost(ApiKey key) {
        if (key == null || key.getId() == null) {
            return 0d;
        }
        Bucket b = byKey.get(key.getId());
        return b == null ? 0d : b.cost.sum();
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currency", properties.getCurrency());
        List<Map<String, Object>> keys = new ArrayList<>();
        for (Map.Entry<String, Bucket> e : byKey.entrySet()) {
            keys.add(row(e.getKey(), null, e.getValue()));
        }
        List<Map<String, Object>> perModel = new ArrayList<>();
        for (Map.Entry<String, Bucket> e : byKeyModel.entrySet()) {
            String[] split = e.getKey().split("\\|", 2);
            perModel.add(row(split[0], split.length > 1 ? split[1] : null, e.getValue()));
        }
        List<Map<String, Object>> tenants = new ArrayList<>();
        for (Map.Entry<String, Bucket> e : byTenant.entrySet()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("tenantCode", e.getKey());
            t.putAll(row(e.getKey(), null, e.getValue()));
            t.remove("keyId");
            tenants.add(t);
        }
        out.put("byKey", keys);
        out.put("byKeyModel", perModel);
        out.put("byTenant", tenants);
        return out;
    }

    /** 指定租户的累计花费 (租户隔离对账用; 未开启租户计量的数据不可查). */
    public double totalCostByTenant(String tenantCode) {
        if (tenantCode == null || tenantCode.trim().isEmpty()) {
            return 0d;
        }
        Bucket b = byTenant.get(tenantCode.trim());
        return b == null ? 0d : b.cost.sum();
    }

    /** 租户维度快照: 返回该租户的累计请求/token/成本. 未开通的租户返回空 map. */
    public Map<String, Object> snapshotByTenant(String tenantCode) {
        if (tenantCode == null || tenantCode.trim().isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        Bucket b = byTenant.get(tenantCode.trim());
        if (b == null) {
            return java.util.Collections.emptyMap();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantCode", tenantCode.trim());
        m.putAll(row(tenantCode.trim(), null, b));
        m.remove("keyId");
        return m;
    }

    public void reset() {
        byKey.clear();
        byKeyModel.clear();
        byTenant.clear();
    }

    // ---- 私有 ----

    private static Map<String, Object> row(String keyId, String model, Bucket b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("keyId", keyId);
        if (model != null) {
            m.put("model", model);
        }
        m.put("requests", b.requests.get());
        m.put("promptTokens", b.promptTokens.get());
        m.put("completionTokens", b.completionTokens.get());
        m.put("cacheReadTokens", b.cacheReadTokens.get());
        m.put("cacheWriteTokens", b.cacheWriteTokens.get());
        m.put("resourceMillis", b.resourceMillis.get());
        m.put("peakRequests", b.peakRequests.get());
        m.put("failures", b.failures.get());
        m.put("unpricedRequests", b.unpriced.get());
        m.put("cost", Math.round(b.cost.sum() * 1e8) / 1e8);
        m.put("lastSeenMs", b.lastSeenMs);
        return m;
    }

    private static void accumulate(Bucket b, long p, long c, long cr, long cw,
                                   double cost, boolean unpriced, boolean peak) {
        b.requests.incrementAndGet();
        b.promptTokens.addAndGet(p);
        b.completionTokens.addAndGet(c);
        b.cacheReadTokens.addAndGet(cr);
        b.cacheWriteTokens.addAndGet(cw);
        if (peak) {
            b.peakRequests.incrementAndGet();
        }
        b.cost.add(cost);
        b.lastSeenMs = System.currentTimeMillis();
        if (unpriced) {
            b.unpriced.incrementAndGet();
        }
    }

    private static void accumulateResource(Bucket b, long resourceMillis,
                                           double cost, boolean unpriced) {
        b.requests.incrementAndGet();
        b.resourceMillis.addAndGet(resourceMillis);
        b.cost.add(cost);
        b.lastSeenMs = System.currentTimeMillis();
        if (unpriced) {
            b.unpriced.incrementAndGet();
        }
    }

    private static Bucket bucket(ConcurrentHashMap<String, Bucket> map, String k) {
        Bucket b = map.get(k);
        if (b == null) {
            b = new Bucket();
            Bucket existing = map.putIfAbsent(k, b);
            if (existing != null) {
                b = existing;
            }
        }
        return b;
    }

    /**
     * 该模型当前是否配了价 (受管价优先, 回落静态配置).
     * 缺价拒绝开关 ({@code z.llm.reject-unpriced}) 的判定入口.
     */
    public boolean hasPrice(Vendor vendor, String bareModel) {
        return priceOf(vendor, bareModel) != null;
    }

    /** 先查受管价 (DB), 未命中回落静态 pricing 配置. */
    private ResolvedPrice priceOf(Vendor vendor, String bareModel) {
        PriceResolver resolver = priceResolver;
        if (resolver != null) {
            ResolvedPrice managed = resolver.resolve(vendor, bareModel);
            if (managed != null) {
                return managed;
            }
        }
        String canonical = vendor == null ? String.valueOf(bareModel) : vendor.code() + "/" + bareModel;
        GatewayProperties.Price p = staticPriceOf(canonical, bareModel);
        if (p == null) {
            return null;
        }
        return new ResolvedPrice(p.getPromptPerMillion(), p.getCompletionPerMillion(),
                p.getImageInputPerMillion(),
                p.getCacheReadPerMillion(), p.getCacheWritePerMillion(),
                p.getPeakInputPerMillion(), p.getPeakOutputPerMillion(),
                p.getPeakCacheReadPerMillion(), p.getPeakCacheWritePerMillion(),
                p.getDiscount(), 0L);
    }

    /** 静态配置价的四段匹配链: 精确 "vendor/model" → 裸名 → vendor 默认 → 后缀. */
    private GatewayProperties.Price staticPriceOf(String canonical, String bareModel) {
        Map<String, GatewayProperties.Price> pricing = properties.getPricing();
        if (pricing == null || pricing.isEmpty()) {
            return null;
        }
        GatewayProperties.Price p = pricing.get(canonical);
        if (p == null && bareModel != null) {
            p = pricing.get(bareModel);
        }
        if (p == null && canonical != null) {
            int slash = canonical.indexOf('/');
            if (slash > 0) {
                p = pricing.get(canonical.substring(0, slash));
            }
        }
        if (p == null) {
            for (Map.Entry<String, GatewayProperties.Price> e : pricing.entrySet()) {
                if (e.getKey() != null && bareModel != null
                        && e.getKey().toLowerCase(Locale.ROOT).endsWith(bareModel.toLowerCase(Locale.ROOT))) {
                    return e.getValue();
                }
            }
        }
        return p;
    }
}
