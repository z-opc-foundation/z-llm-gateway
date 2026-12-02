package com.zifang.z.llm.gateway.admin.controller;

import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.RingBufferCallRecordSink;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * /records 调用明细查询端点 — 直调 controller 方法 (不启容器), 数据源为内存环形缓冲.
 */
public class AdminRecordsControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    public void recordsReturnsNewestFirstWithFilters() {
        RingBufferCallRecordSink ring = new RingBufferCallRecordSink(8);
        ring.record(new CallRecord()
                .setRequestId("r1").setApiKeyId("k1").setStatus(CallRecord.STATUS_SUCCESS)
                .setProtocol(CallRecord.PROTOCOL_CHAT).setTotalTokens(18L));
        ring.record(new CallRecord()
                .setRequestId("r2").setApiKeyId("k2").setStatus(CallRecord.STATUS_FAILED)
                .setErrorCode("upstream_failed").setProtocol(CallRecord.PROTOCOL_CHAT));

        AdminController ctl = new AdminController(null, null, null, null, null, null);
        ctl.setCallRecords(ring);

        Map<String, Object> all = ctl.records(null, null, null);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) all.get("records");
        assertEquals(2, rows.size());
        // latest 语义: 新的在前.
        assertEquals("r2", rows.get(0).get("requestId"));
        assertEquals(2, all.get("bufferSize"));
        assertEquals(0L, all.get("dropped"));

        Map<String, Object> onlyFailed = ctl.records(null, "failed", null);
        List<Map<String, Object>> failedRows = (List<Map<String, Object>>) onlyFailed.get("records");
        assertEquals(1, failedRows.size());
        assertEquals("r2", failedRows.get(0).get("requestId"));
        assertEquals("upstream_failed", failedRows.get(0).get("errorCode"));

        Map<String, Object> onlyK1 = ctl.records("k1", null, null);
        List<Map<String, Object>> k1Rows = (List<Map<String, Object>>) onlyK1.get("records");
        assertEquals(1, k1Rows.size());
        assertEquals("r1", k1Rows.get(0).get("requestId"));
        assertEquals(18L, k1Rows.get(0).get("totalTokens"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void recordsWithoutRingBufferDegradesGracefully() {
        AdminController ctl = new AdminController(null, null, null, null, null, null);
        Map<String, Object> out = ctl.records(null, null, null);
        assertEquals(0, ((List<?>) out.get("records")).size());
        assertNull(out.get("bufferSize"));
        assertTrue(out.containsKey("note"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void recordsLimitIsCapped() {
        RingBufferCallRecordSink ring = new RingBufferCallRecordSink(8);
        for (int i = 0; i < 5; i++) {
            ring.record(new CallRecord().setRequestId("r" + i)
                    .setStatus(CallRecord.STATUS_SUCCESS));
        }
        AdminController ctl = new AdminController(null, null, null, null, null, null);
        ctl.setCallRecords(ring);

        assertEquals(2, ((List<?>) ctl.records(null, null, 2).get("records")).size());
        // limit 非法时回落默认 100 (缓冲只有 5 条, 全量返回).
        assertEquals(5, ((List<?>) ctl.records(null, null, -1).get("records")).size());
    }
}
