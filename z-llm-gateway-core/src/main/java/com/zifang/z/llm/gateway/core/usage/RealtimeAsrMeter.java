package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实时 ASR 会话计量：会话关闭时按会话时长（毫秒）与每分钟单价结算，
 * 同时写 {@link UsageLedger} 与 {@link CallRecord}（若注入了 sink）。
 */
public final class RealtimeAsrMeter {

    private static final Logger log = LoggerFactory.getLogger(RealtimeAsrMeter.class);

    public static final String RESOURCE_TYPE_AUDIO = "audio";
    public static final String RESOURCE_UNIT_MS = "ms";

    private final UsageLedger usageLedger;
    private final CallRecordSink callRecordSink;

    public RealtimeAsrMeter(UsageLedger usageLedger, CallRecordSink callRecordSink) {
        this.usageLedger = usageLedger;
        this.callRecordSink = callRecordSink;
    }

    public Session start(ApiKey key, RealtimeAsrTarget target) {
        return new Session(key, target);
    }

    public final class Session {
        private final String requestId = UUID.randomUUID().toString();
        private final long startedAtMs = System.currentTimeMillis();
        private final ApiKey key;
        private final RealtimeAsrTarget target;
        private final AtomicLong audioBytes = new AtomicLong();
        private final AtomicBoolean settled = new AtomicBoolean();
        private volatile long lastActivityMs = startedAtMs;

        Session(ApiKey key, RealtimeAsrTarget target) {
            this.key = key;
            this.target = target;
        }

        public String requestId() {
            return requestId;
        }

        public void addAudioBytes(long bytes) {
            if (bytes > 0) {
                audioBytes.addAndGet(bytes);
                lastActivityMs = System.currentTimeMillis();
            }
        }

        public long audioBytes() {
            return audioBytes.get();
        }

        /**
         * 结算会话，幂等（多次关闭路径只有第一次生效）。
         *
         * @return 写入的明细；已结算过返回 null
         */
        public CallRecord settle(boolean failed, String errorCode) {
            if (!settled.compareAndSet(false, true)) {
                return null;
            }
            long durationMs = Math.max(0L, System.currentTimeMillis() - startedAtMs);
            Double pricePerMinute = target == null ? null : target.getPricePerMinute();
            UsageLedger.Record rec = usageLedger == null ? null
                    : usageLedger.recordResource(key, target == null ? "realtime-asr" : target.getModel(),
                            durationMs, pricePerMinute);
            CallRecord record = new CallRecord()
                    .setRequestId(requestId)
                    .setStartedAtMs(startedAtMs)
                    .setDurationMs(durationMs)
                    .setApiKeyId(key == null ? "internal" : key.getId())
                    .setTenantCode(key == null ? null : key.getTenantCode())
                    .setRequestedModel(target == null ? null : target.getModel())
                    .setServedModel(target == null ? null : target.getModel())
                    .setProtocol(CallRecord.PROTOCOL_REALTIME_ASR)
                    .setStream(true)
                    .setCost(rec == null ? 0d : rec.cost())
                    .setUnpriced(rec != null && rec.estimated())
                    .setPriceVersion(rec == null ? -1L : rec.priceVersion())
                    .setResourceType(RESOURCE_TYPE_AUDIO)
                    .setResourceUnits(durationMs)
                    .setResourceUnit(RESOURCE_UNIT_MS)
                    .setStatus(failed ? CallRecord.STATUS_FAILED : CallRecord.STATUS_SUCCESS)
                    .setErrorCode(failed ? errorCode : null)
                    .setAttempts(-1);
            if (callRecordSink != null) {
                try {
                    callRecordSink.record(record);
                } catch (Throwable t) {
                    log.warn("call-record sink rejected realtime ASR record: {}", t.getMessage());
                }
            }
            return record;
        }
    }
}
