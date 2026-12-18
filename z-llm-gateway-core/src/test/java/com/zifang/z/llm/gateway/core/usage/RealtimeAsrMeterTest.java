package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTarget;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RealtimeAsrMeterTest {

    @Test
    @SuppressWarnings("unchecked")
    public void settleChargesDurationPerMinuteAndEmitsCallRecord() {
        GatewayProperties props = new GatewayProperties();
        UsageLedger ledger = new UsageLedger(props);
        List<CallRecord> emitted = new ArrayList<>();
        RealtimeAsrMeter meter = new RealtimeAsrMeter(ledger, emitted::add);
        ApiKey key = TestFixtures.key("k-asr", "sk-asr", null, null);
        key.setTenantCode("tenant-asr");
        RealtimeAsrTarget target = new RealtimeAsrTarget("qwen-asr", "real-qwen-asr",
                "wss://asr.example.com/v1/realtime", "sk-upstream", 60_000d);

        RealtimeAsrMeter.Session session = meter.start(key, target);
        session.addAudioBytes(6400);
        CallRecord rec = session.settle(false, null);

        assertNotNull(rec);
        assertEquals(CallRecord.PROTOCOL_REALTIME_ASR, rec.getProtocol());
        assertEquals("qwen-asr", rec.getServedModel());
        assertEquals(CallRecord.STATUS_SUCCESS, rec.getStatus());
        assertNull(rec.getErrorCode());
        assertEquals(RealtimeAsrMeter.RESOURCE_TYPE_AUDIO, rec.getResourceType());
        assertEquals(Long.valueOf(rec.getDurationMs()), rec.getResourceUnits());
        assertEquals(RealtimeAsrMeter.RESOURCE_UNIT_MS, rec.getResourceUnit());
        assertFalse(rec.isUnpriced());
        // 单价 60000/分钟 => 每毫秒 1 个币种单位，成本应等于会话毫秒数.
        assertEquals(rec.getDurationMs(), rec.getCost(), 1e-6);
        assertEquals(rec.getCost(), ledger.totalCost(key), 1e-9);
        assertEquals(1, emitted.size());
        assertEquals(rec.getRequestId(), emitted.get(0).getRequestId());

        Map<String, Object> snap = ledger.snapshot();
        List<Map<String, Object>> byKey = (List<Map<String, Object>>) snap.get("byKey");
        assertEquals(1, byKey.size());
        assertEquals(1L, byKey.get(0).get("requests"));
        assertEquals(rec.getDurationMs(), byKey.get(0).get("resourceMillis"));
        assertEquals(6400L, session.audioBytes());

        // 幂等: 多次关闭路径只结算一次.
        assertNull(session.settle(true, "upstream_error"));
        assertEquals(1, emitted.size());
        assertEquals(1L, ledger.snapshot().get("byKey") instanceof List<?> l
                ? ((List<Map<String, Object>>) l).get(0).get("requests") : null);
    }

    @Test
    public void unpricedAsrIsFlaggedAndFailureRecorded() {
        UsageLedger ledger = new UsageLedger(new GatewayProperties());
        List<CallRecord> emitted = new ArrayList<>();
        RealtimeAsrMeter meter = new RealtimeAsrMeter(ledger, emitted::add);
        ApiKey key = TestFixtures.key("k-asr2", "sk-asr2", null, null);
        RealtimeAsrTarget target = new RealtimeAsrTarget("qwen-asr", "qwen-asr",
                "wss://asr.example.com/v1/realtime", "sk-upstream");

        CallRecord rec = meter.start(key, target).settle(true, "upstream_connect_failed");

        assertEquals(CallRecord.STATUS_FAILED, rec.getStatus());
        assertEquals("upstream_connect_failed", rec.getErrorCode());
        assertTrue(rec.isUnpriced());
        assertEquals(-1L, rec.getPriceVersion());
        assertEquals(0d, rec.getCost(), 1e-9);
        assertEquals(1, emitted.size());
        assertEquals(0d, ledger.totalCost(key), 1e-9);
    }
}
