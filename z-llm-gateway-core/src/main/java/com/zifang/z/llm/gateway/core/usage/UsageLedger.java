package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
        private final double cost;
        private final boolean estimated;
        private final long priceVersion;

        public Record(String model, long promptTokens, long completionTokens, double cost, boolean estimated) {
            this(model, promptTokens, completionTokens, cost, estimated, 0L);
        }

        public Record(String model, long promptTokens, long completionTokens, double cost,
                      boolean estimated, long priceVersion) {
            this.model = model;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.cost = cost;
            this.estimated = estimated;
            this.priceVersion = priceVersion;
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
    }

    private static final class Bucket {
        final AtomicLong requests = new AtomicLong();
        final AtomicLong promptTokens = new AtomicLong();
        final AtomicLong completionTokens = new AtomicLong();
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
        return record(key, vendor, bareModel, promptTokens, completionTokens, 0L);
    }

    /**
     * 记账 (含图片输入拆分).
     *
     * <p>{@code imageTokens} 是 promptTokens 的子集 — 上游 usage 不单列图片 token,
     * 网关按"张数 × 估算值"拆出, 这部分走图片输入价, 其余 prompt 走输入价;
     * 未单列图片价时全部按 prompt 价计 (与拆分前等价). 超出 promptTokens 时按其封顶.
     */
    public Record record(ApiKey key, Vendor vendor, String bareModel,
                         long promptTokens, long completionTokens, long imageTokens) {
        long p = Math.max(0L, promptTokens);
        long c = Math.max(0L, completionTokens);
        long img = Math.min(Math.max(0L, imageTokens), p);
        String canonical = vendor == null ? String.valueOf(bareModel) : vendor.code() + "/" + bareModel;
        ResolvedPrice price = priceOf(vendor, bareModel);
        double cost = 0d;
        boolean unpriced = price == null;
        long version = -1L;
        if (price != null) {
            version = price.version();
            long plainPrompt = p - img;
            cost = (plainPrompt / 1_000_000d * price.effectivePromptPerMillion()
                    + img / 1_000_000d * price.effectiveImagePerMillion()
                    + c / 1_000_000d * price.effectiveCompletionPerMillion());
        }
        Record rec = new Record(canonical, p, c, cost, unpriced, version);
        if (key == null || key.getId() == null) {
            return rec;
        }
        Bucket b = bucket(byKey, key.getId());
        accumulate(b, p, c, cost, unpriced);
        accumulate(bucket(byKeyModel, key.getId() + "|" + canonical), p, c, cost, unpriced);
        String tc = key.getTenantCode();
        if (tc != null && !tc.isEmpty()) {
            accumulate(bucket(byTenant, tc), p, c, cost, unpriced);
        }
        return rec;
    }

    public void recordFailure(ApiKey key) {
        if (key == null || key.getId() == null) {
            return;
        }
        bucket(byKey, key.getId()).failures.incrementAndGet();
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
        m.put("failures", b.failures.get());
        m.put("unpricedRequests", b.unpriced.get());
        m.put("cost", Math.round(b.cost.sum() * 1e8) / 1e8);
        m.put("lastSeenMs", b.lastSeenMs);
        return m;
    }

    private static void accumulate(Bucket b, long p, long c, double cost, boolean unpriced) {
        b.requests.incrementAndGet();
        b.promptTokens.addAndGet(p);
        b.completionTokens.addAndGet(c);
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
                p.getImageInputPerMillion(), p.getDiscount(), 0L);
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
