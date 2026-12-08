package com.zifang.z.llm.gateway.core.usage;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 档位视图与缓存价语义: 忙时档逐字段回落 (缺哪档落回基础价);
 * 缓存命中缺价 = 免费 (回落输入价会让缓存优化反而更贵), 缓存写回缺价 = 回落输入价.
 */
public class ResolvedPriceTierTest {

    @Test
    public void tieringRequiresAtLeastOnePeakField() {
        assertFalse(ResolvedPrice.flat(10d, 20d).isTiered());
        assertFalse(new ResolvedPrice(10d, 20d, null, null, 0L).isTiered());
        assertTrue(new ResolvedPrice(10d, 20d, null, null, null, null, 40d, null, null, null, 0L).isTiered());
        assertTrue(new ResolvedPrice(10d, 20d, null, null, null, 20d, null, null, null, null, 0L).isTiered());
    }

    @Test
    public void offPeakViewReturnsSameInstance() {
        ResolvedPrice p = new ResolvedPrice(10d, 20d, null, 4d, 12d, 20d, 40d, 2d, 6d, null, 5L);
        assertEquals(p, p.tierView(PriceTier.OFF_PEAK));
        assertEquals(p, p.tierView(PriceTier.NONE));
    }

    @Test
    public void peakViewUsesPeakPricesWherePresent() {
        ResolvedPrice p = new ResolvedPrice(10d, 20d, null, 4d, 12d, 20d, 40d, 2d, 6d, null, 5L);
        ResolvedPrice peak = p.tierView(PriceTier.PEAK);
        assertEquals(20d, peak.effectivePromptPerMillion(), 1e-9);
        assertEquals(40d, peak.effectiveCompletionPerMillion(), 1e-9);
        assertEquals(2d, peak.effectiveCacheReadPerMillion(), 1e-9);
        assertEquals(6d, peak.effectiveCacheWritePerMillion(), 1e-9);
    }

    @Test
    public void peakViewFallsBackPerFieldToBasePrice() {
        // 只配了忙时输出价: 输入/缓存回落基础价, 输出走忙时价.
        ResolvedPrice p = new ResolvedPrice(10d, 20d, null, null, null, null, 40d, null, null, null, 3L);
        ResolvedPrice peak = p.tierView(PriceTier.PEAK);
        assertEquals(10d, peak.effectivePromptPerMillion(), 1e-9);
        assertEquals(40d, peak.effectiveCompletionPerMillion(), 1e-9);
        assertNull(peak.effectiveCacheReadPerMillion());
        assertEquals(10d, peak.effectiveCacheWritePerMillion(), 1e-9);
        assertEquals(3L, peak.version());
    }

    @Test
    public void cacheReadUnpricedMeansFreeNotInputPrice() {
        ResolvedPrice p = new ResolvedPrice(10d, 20d, null, null, null, null, null, null, null, null, 0L);
        assertNull(p.effectiveCacheReadPerMillion());
    }

    @Test
    public void discountAppliesToCachePrices() {
        ResolvedPrice p = new ResolvedPrice(10d, 20d, null, 4d, 12d, null, null, null, null, 0.5d, 0L);
        assertEquals(2d, p.effectiveCacheReadPerMillion(), 1e-9);
        assertEquals(6d, p.effectiveCacheWritePerMillion(), 1e-9);
    }
}
