package com.zifang.z.llm.gateway.config.service;

import com.zifang.z.llm.gateway.config.dto.RuntimeSyncDto;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 运行时周期对账 — 定时把 DB 的供应商/模型同步进网关运行时.
 */
public class LlmRuntimeReconcilerTest {

    private static class CountingConfigService extends LlmConfigService {
        private final AtomicInteger calls = new AtomicInteger();
        private RuntimeException failure;

        @Override
        public RuntimeSyncDto syncRuntime() {
            calls.incrementAndGet();
            if (failure != null) {
                throw failure;
            }
            return new RuntimeSyncDto(true, true, 3);
        }
    }

    @Test
    public void reconcileOnceCallsSyncRuntime() {
        CountingConfigService service = new CountingConfigService();
        LlmRuntimeReconciler reconciler = new LlmRuntimeReconciler(service, 60);

        reconciler.reconcileOnce();

        assertEquals(1, service.calls.get());
    }

    @Test
    public void oneFailureDoesNotBreakTheLoop() {
        CountingConfigService service = new CountingConfigService();
        service.failure = new RuntimeException("db down");
        LlmRuntimeReconciler reconciler = new LlmRuntimeReconciler(service, 60);

        reconciler.reconcileOnce();
        reconciler.reconcileOnce();

        assertEquals("失败的一轮不能中断后续轮次", 2, service.calls.get());
    }

    @Test
    public void disabledIntervalDoesNotSchedule() throws Exception {
        CountingConfigService service = new CountingConfigService();
        LlmRuntimeReconciler reconciler = new LlmRuntimeReconciler(service, 0);

        reconciler.start();
        Thread.sleep(200);
        reconciler.stop();

        assertEquals("间隔为 0 时不该有对账", 0, service.calls.get());
    }

    @Test
    public void scheduledReconcileRuns() throws Exception {
        CountingConfigService service = new CountingConfigService();
        LlmRuntimeReconciler reconciler = new LlmRuntimeReconciler(service, 1);

        reconciler.start();
        try {
            long deadline = System.currentTimeMillis() + 3000;
            while (service.calls.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue("周期对账应当至少跑一轮", service.calls.get() > 0);
        } finally {
            reconciler.stop();
        }
    }
}
