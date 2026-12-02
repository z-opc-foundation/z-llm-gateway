package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.Vendor;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * 受管价注册表: 覆盖式快照 + 与静态 pricing 同形的四段匹配链.
 */
public class PriceRegistryTest {

    @Test
    public void resolveMatchesExactBareVendorDefaultAndSuffix() {
        PriceRegistry registry = new PriceRegistry();
        assertNull(registry.resolve(Vendor.OPENAI, "gpt-4o"));

        Map<String, ResolvedPrice> snapshot = new HashMap<>();
        snapshot.put("openai/gpt-4o", ResolvedPrice.flat(1d, 2d));
        snapshot.put("gpt-3.5-turbo", ResolvedPrice.flat(3d, 4d));
        snapshot.put("openai", ResolvedPrice.flat(5d, 6d));
        snapshot.put("anthropic/claude-3-5-sonnet-20241022", ResolvedPrice.flat(7d, 8d));
        registry.apply(snapshot);

        assertEquals(1d, registry.resolve(Vendor.OPENAI, "gpt-4o").effectivePromptPerMillion(), 1e-9);
        assertEquals(3d, registry.resolve(Vendor.OPENAI, "gpt-3.5-turbo").effectivePromptPerMillion(), 1e-9);
        assertEquals(5d, registry.resolve(Vendor.OPENAI, "unknown-model").effectivePromptPerMillion(), 1e-9);
        // 后缀匹配: 裸名命中带 vendor 前缀的键.
        assertEquals(7d, registry.resolve(Vendor.ANTHROPIC, "claude-3-5-sonnet-20241022")
                .effectivePromptPerMillion(), 1e-9);
        assertNull(registry.resolve(Vendor.DEEPSEEK, "deepseek-chat"));
    }

    @Test
    public void applyIsOverwriteStyleSnapshot() {
        PriceRegistry registry = new PriceRegistry();
        Map<String, ResolvedPrice> first = new HashMap<>();
        first.put("openai/gpt-4o", ResolvedPrice.flat(1d, 2d));
        registry.apply(first);
        assertEquals(1, registry.size());

        Map<String, ResolvedPrice> second = new HashMap<>();
        second.put("openai/gpt-4o-mini", ResolvedPrice.flat(9d, 9d));
        registry.apply(second);
        assertEquals(1, registry.size());
        assertNull("旧快照的键不应残留", registry.resolve(Vendor.OPENAI, "gpt-4o"));
        assertEquals(9d, registry.resolve(Vendor.OPENAI, "gpt-4o-mini").effectivePromptPerMillion(), 1e-9);
    }

    @Test
    public void emptyApplyClearsManagedPrices() {
        PriceRegistry registry = new PriceRegistry();
        Map<String, ResolvedPrice> first = new HashMap<>();
        first.put("openai/gpt-4o", ResolvedPrice.flat(1d, 2d));
        registry.apply(first);
        registry.apply(null);
        assertEquals(0, registry.size());
        assertNull(registry.resolve(Vendor.OPENAI, "gpt-4o"));
    }
}
