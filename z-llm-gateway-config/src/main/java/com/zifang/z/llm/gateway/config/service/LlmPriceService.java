package com.zifang.z.llm.gateway.config.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zifang.util.core.lang.StringUtil;
import com.zifang.z.llm.gateway.config.entity.LlmGatewayPrice;
import com.zifang.z.llm.gateway.config.mapper.LlmGatewayPriceMapper;
import com.zifang.z.llm.gateway.core.usage.PriceRegistry;
import com.zifang.z.llm.gateway.core.usage.ResolvedPrice;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型标价的 DB 管理面 — 版本化标价 + 调价记录 + 推送网关运行时.
 *
 * <p>每次调价插入新行 (id 即版本号), 旧行置 superseded 保留 — 调价记录就是表的历史行.
 * 生效价推入 core 的 {@link PriceRegistry} 后立即被计费命中, 不用重启.
 *
 * <p>多实例部署注意: 调价只推本实例的注册表, 其它实例需重启或调用 {@link #pushCurrentToRuntime()}
 * (经 admin /z-llm/admin/prices/sync 或 z-config 触发) 重载 — 与受管凭据推送同一边界.
 */
@Service
public class LlmPriceService {

    private static final Logger log = LoggerFactory.getLogger(LlmPriceService.class);

    @Autowired(required = false)
    private LlmGatewayPriceMapper priceMapper;

    @Autowired(required = false)
    private PriceRegistry priceRegistry;

    /** 启动时把 DB 生效价装载进网关运行时 (纯配置面板 / 无数据源时静默跳过). */
    @PostConstruct
    public void loadOnStartup() {
        if (priceMapper == null || priceRegistry == null) {
            return;
        }
        try {
            pushCurrentToRuntime();
        } catch (Throwable t) {
            log.error("failed to load managed prices on startup: {}", t.getMessage(), t);
        }
    }

    /** 当前生效价清单 (每个 modelKey 一行). */
    public List<LlmGatewayPrice> listCurrent() {
        if (priceMapper == null) {
            return new ArrayList<>();
        }
        return priceMapper.selectList(new QueryWrapper<LlmGatewayPrice>()
                .eq("status", LlmGatewayPrice.STATUS_ACTIVE)
                .orderByAsc("model_key"));
    }

    /** 某模型的调价记录 (含已废弃版本), 新版本在前. */
    public List<LlmGatewayPrice> history(String modelKey) {
        if (priceMapper == null || modelKey == null || modelKey.trim().isEmpty()) {
            return new ArrayList<>();
        }
        return priceMapper.selectList(new QueryWrapper<LlmGatewayPrice>()
                .eq("model_key", modelKey.trim())
                .orderByDesc("id"));
    }

    /**
     * 调价: 旧生效价置 superseded, 插入新版本并立即推运行时.
     *
     * @return 新生效价行 (含版本 id)
     * @throws IllegalArgumentException modelKey 为空 / 价格为负 / 折扣超出 (0,1]
     */
    public LlmGatewayPrice changePrice(String modelKey,
                                       Double promptPerMillion,
                                       Double completionPerMillion,
                                       Double imageInputPerMillion,
                                       Double discount,
                                       String remark) {
        LlmGatewayPrice row = new LlmGatewayPrice();
        row.setModelKey(modelKey);
        row.setPromptPerMillion(promptPerMillion);
        row.setCompletionPerMillion(completionPerMillion);
        row.setImageInputPerMillion(imageInputPerMillion);
        row.setDiscount(discount);
        row.setRemark(remark);
        return changePrice(row);
    }

    /**
     * 调价 (全字段): 旧生效价置 superseded, 插入新版本并立即推运行时.
     *
     * @throws IllegalArgumentException modelKey 为空 / 任一价格为负 / 折扣超出 (0,1]
     */
    public LlmGatewayPrice changePrice(LlmGatewayPrice row) {
        if (priceMapper == null) {
            throw new IllegalStateException("price mapper not available (no datasource)");
        }
        String key = StringUtil.trim(row.getModelKey());
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("modelKey is required");
        }
        if (row.getPromptPerMillion() == null || row.getCompletionPerMillion() == null
                || row.getPromptPerMillion() < 0 || row.getCompletionPerMillion() < 0) {
            throw new IllegalArgumentException("promptPerMillion / completionPerMillion must be non-negative");
        }
        Double[] prices = { row.getImageInputPerMillion(), row.getCacheReadPerMillion(),
                row.getCacheWritePerMillion(), row.getPeakInputPerMillion(),
                row.getPeakOutputPerMillion(), row.getPeakCacheReadPerMillion(),
                row.getPeakCacheWritePerMillion() };
        for (Double v : prices) {
            if (v != null && v < 0) {
                throw new IllegalArgumentException("prices must be non-negative");
            }
        }
        if (row.getDiscount() != null && (row.getDiscount() <= 0 || row.getDiscount() > 1)) {
            throw new IllegalArgumentException("discount must be in (0, 1]");
        }
        LocalDateTime now = LocalDateTime.now();
        for (LlmGatewayPrice old : priceMapper.selectList(new QueryWrapper<LlmGatewayPrice>()
                .eq("model_key", key)
                .eq("status", LlmGatewayPrice.STATUS_ACTIVE))) {
            old.setStatus(LlmGatewayPrice.STATUS_SUPERSEDED);
            old.setGmtModified(now);
            priceMapper.updateById(old);
        }
        row.setModelKey(key);
        row.setStatus(LlmGatewayPrice.STATUS_ACTIVE);
        row.setGmtCreate(now);
        row.setGmtModified(now);
        priceMapper.insert(row);
        pushCurrentToRuntime();
        log.info("price changed: {} -> v{} (prompt={}, completion={}, image={}, cacheRead={}, cacheWrite={}, discount={})",
                key, row.getId(), row.getPromptPerMillion(), row.getCompletionPerMillion(),
                row.getImageInputPerMillion(), row.getCacheReadPerMillion(),
                row.getCacheWritePerMillion(), row.getDiscount());
        return row;
    }

    /**
     * 把 DB 生效价全量推入网关运行时.
     *
     * @return 推送的价目条数; 无运行时或无数据源时为 0
     */
    public int pushCurrentToRuntime() {
        if (priceMapper == null || priceRegistry == null) {
            return 0;
        }
        Map<String, ResolvedPrice> snapshot = new LinkedHashMap<>();
        for (LlmGatewayPrice row : listCurrent()) {
            snapshot.put(row.getModelKey(), new ResolvedPrice(
                    row.getPromptPerMillion() == null ? 0d : row.getPromptPerMillion(),
                    row.getCompletionPerMillion() == null ? 0d : row.getCompletionPerMillion(),
                    row.getImageInputPerMillion(),
                    row.getCacheReadPerMillion(),
                    row.getCacheWritePerMillion(),
                    row.getPeakInputPerMillion(),
                    row.getPeakOutputPerMillion(),
                    row.getPeakCacheReadPerMillion(),
                    row.getPeakCacheWritePerMillion(),
                    row.getDiscount(),
                    row.getId() == null ? 0L : row.getId()));
        }
        priceRegistry.apply(snapshot);
        return snapshot.size();
    }
}
