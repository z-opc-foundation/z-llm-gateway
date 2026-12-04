package com.zifang.z.llm.gateway.config.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 运行时周期对账 — 定时把 DB 里的供应商/模型同步进网关运行时.
 *
 * <p>存在的理由: 配置面在 CRUD 后会立即推送一次, 但绕过 UI 直接改库 (运维 SQL、数据订正、
 * 另一个服务写同一张表) 时运行时不会知道。周期对账把这条缺口补上 —— 下一轮就把变更同步过去。
 *
 * <p>用自管的 {@link ScheduledExecutorService} 而不是 {@code @Scheduled}: 后者要求宿主
 * 打开 {@code @EnableScheduling}, 那会把"要不要开定时任务"的决定权推给每个部署方;
 * 这里自己起一条守护线程, 由配置项决定开关, 宿主什么都不用做。
 *
 * <p>开关: {@code z.llm.config.reconcile-interval-seconds}, 默认 60 秒; 设 0 关闭。
 * 对账走的是"从有变全空会被防呆闸拦下"的普通推送路径, 不会误清空运行时。
 */
@Component
public class LlmRuntimeReconciler {

    private static final Logger log = LoggerFactory.getLogger(LlmRuntimeReconciler.class);

    private final LlmConfigService configService;
    private final long intervalSeconds;

    private ScheduledExecutorService scheduler;

    public LlmRuntimeReconciler(LlmConfigService configService,
                                @Value("${z.llm.config.reconcile-interval-seconds:60}") long intervalSeconds) {
        this.configService = configService;
        this.intervalSeconds = intervalSeconds;
    }

    @PostConstruct
    public void start() {
        if (intervalSeconds <= 0) {
            log.info("llm runtime reconcile disabled (z.llm.config.reconcile-interval-seconds={})", intervalSeconds);
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "z-llm-runtime-reconciler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::reconcileOnce, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        log.info("llm runtime reconcile started: every {}s", intervalSeconds);
    }

    @PreDestroy
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** 一轮对账 — 单次失败不能打断后续轮次, 否则一次抖动就让热更永久停摆. */
    void reconcileOnce() {
        try {
            configService.syncRuntime();
        } catch (Throwable t) {
            log.warn("llm runtime reconcile failed: {}", t.getMessage());
        }
    }
}
