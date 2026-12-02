package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 有效价解析: 受管价 (PriceResolver) 优先于静态配置; 折扣与图片输入价参与计费;
 * 标价版本进入记账 Record 供调价对账.
 */
public class UsageLedgerPricingTest {

    private static ApiKey key(String id) {
        ApiKey k = new ApiKey();
        k.setId(id);
        k.setKey("sk-" + id);
        k.setStatus("active");
        return k;
    }

    @Test
    public void managedPriceTakesPriorityOverStaticPricing() {
        GatewayProperties props = new GatewayProperties();
        Map<String, GatewayProperties.Price> pricing = new HashMap<>();
        pricing.put("openai/gpt-4o", new GatewayProperties.Price(10d, 20d));
        props.setPricing(pricing);

        UsageLedger ledger = new UsageLedger(props);
        UsageLedger.Record staticHit = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o", 1_000_000L, 0L);
        assertEquals(10d, staticHit.cost(), 1e-9);
        assertEquals(0L, staticHit.priceVersion());

        ledger.setPriceResolver((vendor, bare) ->
                new ResolvedPrice(30d, 60d, null, null, 7L));
        UsageLedger.Record managedHit = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o", 1_000_000L, 0L);
        assertEquals(30d, managedHit.cost(), 1e-9);
        assertEquals(7L, managedHit.priceVersion());
    }

    @Test
    public void staticPricingFallsBackWhenResolverMisses() {
        GatewayProperties props = new GatewayProperties();
        Map<String, GatewayProperties.Price> pricing = new HashMap<>();
        pricing.put("openai/gpt-4o", new GatewayProperties.Price(10d, 20d));
        props.setPricing(pricing);

        UsageLedger ledger = new UsageLedger(props);
        // 受管价里没有这台模型 → 回落静态配置.
        ledger.setPriceResolver((vendor, bare) ->
                "other-model".equals(bare) ? ResolvedPrice.flat(99d, 99d) : null);
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o", 1_000_000L, 0L);
        assertEquals(10d, rec.cost(), 1e-9);
        assertEquals(0L, rec.priceVersion());
    }

    @Test
    public void discountAppliesToAllThreePrices() {
        GatewayProperties props = new GatewayProperties();
        UsageLedger ledger = new UsageLedger(props);
        // 标价 输入10 / 输出20 / 图片50, 折扣 0.8 → 有效 8/16/40.
        ledger.setPriceResolver((vendor, bare) ->
                new ResolvedPrice(10d, 20d, 50d, 0.8d, 3L));

        UsageLedger.Record plain = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 1_000_000L, 0L);
        assertEquals(8d + 16d, plain.cost(), 1e-9);

        UsageLedger.Record withImage = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 1_000_000L, 500_000L);
        // 50 万图片 token + 50 万普通输入 + 100 万输出, 全部 8 折.
        assertEquals(0.5 * 40d + 0.5 * 8d + 1.0 * 16d, withImage.cost(), 1e-9);
        assertEquals(3L, withImage.priceVersion());
    }

    @Test
    public void imagePriceDefaultsToPromptPrice() {
        GatewayProperties props = new GatewayProperties();
        UsageLedger ledger = new UsageLedger(props);
        ledger.setPriceResolver((vendor, bare) ->
                new ResolvedPrice(10d, 20d, null, null, 1L));

        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                1_000_000L, 0L, 400_000L);
        // 未单列图片价: 图片 token 也按输入价, 与不拆分等价.
        assertEquals(10d, rec.cost(), 1e-9);
    }

    @Test
    public void imageTokensAreCappedAtPromptTokens() {
        GatewayProperties props = new GatewayProperties();
        UsageLedger ledger = new UsageLedger(props);
        ledger.setPriceResolver((vendor, bare) ->
                new ResolvedPrice(10d, 20d, 1000d, null, 1L));

        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o",
                100L, 0L, 999_999L);
        // imageTokens 超出 promptTokens 时封顶: 全部按图片价.
        assertEquals(100L / 1_000_000d * 1000d, rec.cost(), 1e-9);
    }

    @Test
    public void unpricedRecordCarriesSentinelVersion() {
        GatewayProperties props = new GatewayProperties();
        UsageLedger ledger = new UsageLedger(props);
        UsageLedger.Record rec = ledger.record(key("k1"), Vendor.OPENAI, "gpt-4o", 100L, 0L);
        assertTrue(rec.estimated());
        assertEquals(-1L, rec.priceVersion());
    }

    @Test
    public void hasPriceReflectsResolverThenStatic() {
        GatewayProperties props = new GatewayProperties();
        UsageLedger ledger = new UsageLedger(props);
        assertFalse(ledger.hasPrice(Vendor.OPENAI, "gpt-4o"));

        Map<String, GatewayProperties.Price> pricing = new HashMap<>();
        pricing.put("openai/gpt-4o", new GatewayProperties.Price(10d, 20d));
        props.setPricing(pricing);
        assertTrue(ledger.hasPrice(Vendor.OPENAI, "gpt-4o"));

        // 受管价未命中时回落静态配置: gpt-4o 仍算有价.
        ledger.setPriceResolver((vendor, bare) ->
                "other".equals(bare) ? ResolvedPrice.flat(1d, 1d) : null);
        assertTrue(ledger.hasPrice(Vendor.OPENAI, "gpt-4o"));
        assertTrue(ledger.hasPrice(Vendor.OPENAI, "other"));
    }
}
