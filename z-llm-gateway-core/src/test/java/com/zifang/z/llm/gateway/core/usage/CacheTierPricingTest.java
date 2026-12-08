package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * 缓存 token 计价 + 忙闲分档的记账集成: promptTokens 含缓存总口径, 缓存命中/写回是其子集;
 * 档位在落账时刻解析, 逐字段回落, Record 带缓存列与档位供明细与对账.
 */
public class CacheTierPricingTest {

    private static ApiKey key(String id) {
        ApiKey k = new ApiKey();
        k.setId(id);
        k.setKey("sk-" + id);
        k.setStatus("active");
        return k;
    }

    /** 确定性窗口: 全天忙时 (LocalTime.MAX 边界每日只有 1 纳秒例外). */
    private static GatewayProperties propsAlwaysPeak(Map<String, GatewayProperties.Price> pricing) {
        GatewayProperties props = new GatewayProperties();
        props.setPricing(pricing);
        props.setPeakWindowStart(java.time.LocalTime.of(0, 0));
        props.setPeakWindowEnd(java.time.LocalTime.MAX);
        return props;
    }

    /** 确定性窗口: 空窗口 (起止相同) — 恒为闲时. */
    private static GatewayProperties propsNeverPeak(Map<String, GatewayProperties.Price> pricing) {
        GatewayProperties props = new GatewayProperties();
        props.setPricing(pricing);
        props.setPeakWindowStart(java.time.LocalTime.of(8, 0));
        props.setPeakWindowEnd(java.time.LocalTime.of(8, 0));
        return props;
    }

    private static Map<String, GatewayProperties.Price> pricing(double in, double out) {
        Map<String, GatewayProperties.Price> pricing = new HashMap<>();
        pricing.put("openai/gpt-4o", new GatewayProperties.Price(in, out));
        return pricing;
    }

    /** 与 UsageLedger 静态价路径同形的 Price → ResolvedPrice 换算 (供受管价解析器用). */
    private static ResolvedPrice resolved(GatewayProperties.Price p) {
        return new ResolvedPrice(p.getPromptPerMillion(), p.getCompletionPerMillion(),
                p.getImageInputPerMillion(),
                p.getCacheReadPerMillion(), p.getCacheWritePerMillion(),
                p.getPeakInputPerMillion(), p.getPeakOutputPerMillion(),
                p.getPeakCacheReadPerMillion(), p.getPeakCacheWritePerMillion(),
                p.getDiscount(), 7L);
    }

    // ---- 缓存计价 ----

    @Test
    public void cacheReadPricedSeparatelyFromUncachedPrompt() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setCacheReadPerMillion(4d);
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        // prompt 1M 含 300k 缓存命中: 700k 走输入价 + 300k 走缓存价.
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 300_000L, 0L, 0L);
        assertEquals(8.2d, rec.cost(), 1e-9);
        assertEquals(300_000L, rec.cacheReadTokens());
        assertEquals(1_000_000L, rec.promptTokens());
    }

    @Test
    public void cacheReadUnpricedIsFree() {
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 300_000L, 0L, 0L);
        // 未配缓存价 = 免费语义 (回落输入价会让缓存优化反而更贵).
        assertEquals(7.0d, rec.cost(), 1e-9);
    }

    @Test
    public void cacheWriteFallsBackToInputPrice() {
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        // 写回绝不按 0 计: 未单列写回价时回落输入价, 总额与不拆分时一致.
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 0L, 200_000L, 0L);
        assertEquals(10.0d, rec.cost(), 1e-9);
        assertEquals(200_000L, rec.cacheWriteTokens());
    }

    @Test
    public void cacheWritePricedSeparately() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setCacheWritePerMillion(12.5d);
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 0L, 200_000L, 0L);
        assertEquals(10.5d, rec.cost(), 1e-9);
    }

    @Test
    public void cacheTokensAreSubsetOfPrompt() {
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        // 缓存读 + 写合超出 prompt 时按 prompt 封顶, 写回再以剩余为上限.
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                100_000L, 0L, 400_000L, 300_000L, 0L);
        assertEquals(100_000L, rec.cacheReadTokens());
        assertEquals(0L, rec.cacheWriteTokens());
        assertEquals(100_000L, rec.promptTokens());
    }

    @Test
    public void imageTokensCappedByRemainingAfterCache() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setImageInputPerMillion(100d);
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        // 图片估算值超出 (prompt - cache) 时按剩余封顶, 不与缓存重复计价.
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                500_000L, 0L, 0L, 0L, 600_000L);
        assertEquals(50.0d, rec.cost(), 1e-9);
    }

    @Test
    public void cacheAndImageSplitTogether() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setCacheReadPerMillion(4d);
        p.setImageInputPerMillion(100d);
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        // plain 500k×10 + image 200k×100 + cacheRead 300k×4 = 26.2.
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 300_000L, 0L, 200_000L);
        assertEquals(26.2d, rec.cost(), 1e-9);
    }

    // ---- 忙闲分档 ----

    @Test
    public void peakWindowAppliesPeakPrices() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setPeakInputPerMillion(20d);
        p.setPeakOutputPerMillion(40d);
        UsageLedger ledger = new UsageLedger(propsAlwaysPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 500_000L, 0L, 0L, 0L);
        assertEquals(40.0d, rec.cost(), 1e-9);
        assertEquals("PEAK", rec.priceTier());
    }

    @Test
    public void offPeakOutsideWindow() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setPeakInputPerMillion(20d);
        p.setPeakOutputPerMillion(40d);
        UsageLedger ledger = new UsageLedger(propsNeverPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 500_000L, 0L, 0L, 0L);
        assertEquals(20.0d, rec.cost(), 1e-9);
        assertEquals("OFF_PEAK", rec.priceTier());
    }

    @Test
    public void missingPeakFieldFallsBackPerField() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setPeakOutputPerMillion(40d);
        UsageLedger ledger = new UsageLedger(propsAlwaysPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        // 输入回落基础价 10, 输出走忙时 40: 10 + 20 = 30.
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 500_000L, 0L, 0L, 0L);
        assertEquals(30.0d, rec.cost(), 1e-9);
        assertEquals("PEAK", rec.priceTier());
    }

    @Test
    public void peakCachePricesApplyInPeakWindow() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setCacheReadPerMillion(4d);
        p.setCacheWritePerMillion(12d);
        p.setPeakInputPerMillion(20d);
        p.setPeakCacheReadPerMillion(2d);
        p.setPeakCacheWritePerMillion(6d);
        UsageLedger ledger = new UsageLedger(propsAlwaysPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        // plain 600k×20 + cacheRead 300k×2 + cacheWrite 100k×6 = 12 + 0.6 + 0.6 = 13.2.
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 300_000L, 100_000L, 0L);
        assertEquals(13.2d, rec.cost(), 1e-9);
        assertEquals("PEAK", rec.priceTier());
    }

    @Test
    public void noTierWhenModelNotTiered() {
        UsageLedger ledger = new UsageLedger(propsAlwaysPeak(pricing(10d, 20d)));
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 0L, 0L, 0L);
        assertEquals(10.0d, rec.cost(), 1e-9);
        assertNull(rec.priceTier());
    }

    @Test
    public void unpricedModelStaysUnpriced() {
        UsageLedger ledger = new UsageLedger(propsAlwaysPeak(pricing(10d, 20d)));
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "unknown-model",
                1_000_000L, 0L, 100_000L, 0L, 0L);
        assertEquals(0.0d, rec.cost(), 1e-9);
        assertNull(rec.priceTier());
    }

    @Test
    public void snapshotExposesCacheAndPeakCounters() {
        GatewayProperties.Price p = pricing(10d, 20d).get("openai/gpt-4o");
        p.setPeakInputPerMillion(20d);
        UsageLedger ledger = new UsageLedger(propsAlwaysPeak(pricing(10d, 20d)));
        ledger.setPriceResolver((v, m) -> resolved(p));
        ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o", 1000L, 0L, 300L, 200L, 0L);
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> byKey =
                (java.util.List<Map<String, Object>>) ledger.snapshot().get("byKey");
        Map<String, Object> row = byKey.get(0);
        assertEquals(300L, row.get("cacheReadTokens"));
        assertEquals(200L, row.get("cacheWriteTokens"));
        assertEquals(1L, row.get("peakRequests"));
    }
}
