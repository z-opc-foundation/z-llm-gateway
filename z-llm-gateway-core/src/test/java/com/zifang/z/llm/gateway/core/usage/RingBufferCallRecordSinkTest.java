package com.zifang.z.llm.gateway.core.usage;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class RingBufferCallRecordSinkTest {

    private static CallRecord rec(String keyId, String status) {
        return new CallRecord().setApiKeyId(keyId).setStatus(status);
    }

    @Test
    public void keepsNewestFirstAndCapsCapacity() {
        RingBufferCallRecordSink sink = new RingBufferCallRecordSink(3);
        sink.record(rec("k1", "success"));
        sink.record(rec("k2", "success"));
        sink.record(rec("k3", "failed"));
        sink.record(rec("k4", "success"));

        assertEquals(3, sink.size());
        assertEquals(1, sink.droppedCount());
        List<CallRecord> latest = sink.latest(0, null);
        assertEquals("k4", latest.get(0).getApiKeyId());
        assertEquals("k2", latest.get(latest.size() - 1).getApiKeyId());
    }

    @Test
    public void limitBoundsTheQueryOnly() {
        RingBufferCallRecordSink sink = new RingBufferCallRecordSink(10);
        for (int i = 0; i < 5; i++) {
            sink.record(rec("k" + i, "success"));
        }
        assertEquals(3, sink.latest(3, null).size());
        assertEquals(5, sink.latest(0, null).size());
    }

    @Test
    public void filterAppliesBeforeLimit() {
        RingBufferCallRecordSink sink = new RingBufferCallRecordSink(10);
        sink.record(rec("a", "failed"));
        sink.record(rec("b", "success"));
        sink.record(rec("c", "failed"));
        List<CallRecord> failed = sink.latest(10, r -> "failed".equals(r.getStatus()));
        assertEquals(2, failed.size());
        assertEquals("c", failed.get(0).getApiKeyId());
        assertEquals("a", failed.get(1).getApiKeyId());
    }

    @Test
    public void nullRecordIsIgnored() {
        RingBufferCallRecordSink sink = new RingBufferCallRecordSink(2);
        sink.record(null);
        assertEquals(0, sink.size());
    }
}
