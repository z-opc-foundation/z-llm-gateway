package com.zifang.z.llm.gateway.config.service;

import com.zifang.z.llm.gateway.config.entity.LlmGatewayUsageRecord;
import com.zifang.z.llm.gateway.config.mapper.LlmGatewayUsageRecordMapper;
import com.zifang.z.llm.gateway.core.usage.CallRecord;
import com.zifang.z.llm.gateway.core.usage.CallRecordListener;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 调用明细的 DB 落库实现 — 独立守护线程异步批量写, 业务调用线程只入队.
 *
 * <p>装配条件是本模块被引入且宿主数据源可用 (mapper 注入失败时退化为丢弃计数,
 * 不抛错): 落库挂了只丢明细, 不能把调用链路拖死 — 权威账在 UsageLedger.
 *
 * <p>丢弃策略: 队列满 (写入速度长期跟不上调用速率) 或批量 insert 失败时丢当前批并
 * 计数告警 — 明细是诊断数据, 堵塞时保新丢旧保运行.
 */
@Service
public class DbUsageRecordSink implements CallRecordListener {

    private static final Logger log = LoggerFactory.getLogger(DbUsageRecordSink.class);

    /** 单批最多落库条数. */
    static final int BATCH_SIZE = 200;
    /** 两批之间最长等待 (毫秒) — 低流量时也让明细及时可见. */
    static final long FLUSH_INTERVAL_MS = 2000L;
    /** 队列容量: 超过即视为写库能力跟不上, 丢弃新入队明细. */
    static final int QUEUE_CAPACITY = 10_000;

    private final LinkedBlockingQueue<CallRecord> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
    private Thread writer;
    private volatile boolean running;
    private volatile boolean writerDisabled;
    private long dropped;
    private long persisted;

    @Autowired(required = false)
    private LlmGatewayUsageRecordMapper mapper;

    @Override
    public void onRecord(CallRecord record) {
        if (record == null) {
            return;
        }
        if (mapper == null) {
            // 纯配置面板部署 (无数据源): 明细没有落库目标, 静默丢弃 (环形缓冲仍在 core).
            return;
        }
        ensureWriter();
        if (!queue.offer(record)) {
            dropped++;
            if (dropped == 1 || dropped % 500 == 0) {
                log.warn("usage-record queue full, dropped {} records total (db writes too slow)", dropped);
            }
        }
    }

    /** 累计已丢弃条数 (运维探针). */
    public long droppedCount() {
        return dropped;
    }

    /** 累计已落库条数 (运维探针). */
    public long persistedCount() {
        return persisted;
    }

    /**
     * 测试钩子: 不等 2s 周期, 立即把当前队列排空并落库. 返回落库条数.
     */
    synchronized int drainAndFlushOnce() {
        List<CallRecord> batch = new ArrayList<>(queue.size());
        queue.drainTo(batch);
        int n = batch.size();
        flush(batch);
        return n;
    }

    private synchronized void ensureWriter() {
        if (running || writerDisabled) {
            return;
        }
        running = true;
        writer = new Thread(this::drainLoop, "z-llm-usage-record-writer");
        writer.setDaemon(true);
        writer.start();
    }

    /** 测试钩子: 禁用后台写线程, 落库全靠 {@link #drainAndFlushOnce()} 手动排空 (消除竞态). */
    synchronized void disableWriterForTest() {
        this.writerDisabled = true;
    }

    private void drainLoop() {
        List<CallRecord> batch = new ArrayList<>(BATCH_SIZE);
        while (running || !queue.isEmpty()) {
            try {
                CallRecord first = queue.poll(FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch, BATCH_SIZE - 1);
                flush(batch);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                log.error("usage-record writer loop error: {}", t.getMessage(), t);
            }
        }
    }

    /** 写一批; 失败丢批计数 (明细可丢, 账本不可丢), 绝不让异常带出循环. */
    private void flush(List<CallRecord> batch) {
        try {
            for (CallRecord r : batch) {
                mapper.insert(toEntity(r));
            }
            persisted += batch.size();
        } catch (Throwable t) {
            dropped += batch.size();
            if (dropped == batch.size() || dropped % 500 < batch.size()) {
                log.error("failed to persist {} usage records (dropped total {}): {}",
                        batch.size(), dropped, t.getMessage());
            }
        } finally {
            batch.clear();
        }
    }

    static LlmGatewayUsageRecord toEntity(CallRecord r) {
        LlmGatewayUsageRecord e = new LlmGatewayUsageRecord();
        e.setRequestId(r.getRequestId());
        e.setApiKeyId(r.getApiKeyId());
        e.setTenantCode(r.getTenantCode());
        e.setProtocol(r.getProtocol());
        e.setRequestedModel(r.getRequestedModel());
        e.setServedModel(r.getServedModel());
        e.setVendor(r.getVendor());
        e.setCredentialAlias(r.getCredentialAlias());
        e.setStream(r.isStream() ? 1 : 0);
        e.setPromptTokens(r.getPromptTokens());
        e.setCompletionTokens(r.getCompletionTokens());
        e.setTotalTokens(r.getTotalTokens());
        e.setCost(r.getCost());
        e.setUnpriced(r.isUnpriced() ? 1 : 0);
        e.setPriceVersion(r.getPriceVersion());
        e.setCacheReadTokens(r.getCacheReadTokens());
        e.setCacheWriteTokens(r.getCacheWriteTokens());
        e.setPriceTier(r.getPriceTier());
        e.setStatus(r.getStatus());
        e.setErrorCode(r.getErrorCode());
        e.setHttpStatus(r.getHttpStatus());
        e.setDurationMs(r.getDurationMs());
        e.setTtftMs(r.getTtftMs());
        e.setAttempts(r.getAttempts());
        e.setStartedAtMs(r.getStartedAtMs());
        return e;
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        if (writer != null) {
            writer.interrupt();
        }
        // 退出前尽力把残余队列写完 (最多再等一轮).
        List<CallRecord> last = new ArrayList<>(queue.size());
        queue.drainTo(last);
        if (mapper != null && !last.isEmpty()) {
            try {
                for (CallRecord r : last) {
                    mapper.insert(toEntity(r));
                }
                persisted += last.size();
            } catch (Throwable t) {
                dropped += last.size();
                log.warn("usage-record final flush failed, dropped {}: {}", last.size(), t.getMessage());
            }
        }
    }
}
