package com.zifang.z.llm.gateway.core.usage;

import com.zifang.z.llm.gateway.api.dto.Vendor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 受管价的运行时持有者 — 配置面 (DB) 把标价推给网关计费的唯一通道, 实现 {@link PriceResolver}.
 *
 * <p>key 与静态 pricing 同形: {@code "vendor/model"} 精确键或裸 model 键; 解析顺序
 * 精确 → 裸名 → vendor 默认 → 后缀匹配. 推送是覆盖式: 每次全量替换快照, 单线程写、
 * 请求线程只读, 不需要锁.
 *
 * <p>纯 core 部署没有该 bean, 计费自然回落到 {@code z.llm.pricing} 静态配置.
 */
public class PriceRegistry implements PriceResolver {

    private static final Logger log = LoggerFactory.getLogger(PriceRegistry.class);

    private volatile Map<String, ResolvedPrice> prices = Collections.emptyMap();

    /**
     * 覆盖式应用一批受管价.
     *
     * @return 本批条数 (空批合法 = 显式清空受管价, 回落静态配置)
     */
    public synchronized int apply(Map<String, ResolvedPrice> managed) {
        Map<String, ResolvedPrice> incoming = managed == null
                ? Collections.emptyMap()
                : new ConcurrentHashMap<>(managed);
        this.prices = incoming;
        log.info("managed price snapshot applied: {} entries", incoming.size());
        return incoming.size();
    }

    public int size() {
        return prices.size();
    }

    @Override
    public ResolvedPrice resolve(Vendor vendor, String bareModel) {
        Map<String, ResolvedPrice> snapshot = prices;
        if (snapshot.isEmpty()) {
            return null;
        }
        String canonical = (vendor == null ? "" : vendor.code()) + "/" + bareModel;
        ResolvedPrice p = snapshot.get(canonical);
        if (p == null && bareModel != null) {
            p = snapshot.get(bareModel);
        }
        if (p == null && vendor != null) {
            p = snapshot.get(vendor.code());
        }
        if (p == null && bareModel != null) {
            String lower = bareModel.toLowerCase(Locale.ROOT);
            for (Map.Entry<String, ResolvedPrice> e : snapshot.entrySet()) {
                if (e.getKey() != null && e.getKey().toLowerCase(Locale.ROOT).endsWith("/" + lower)) {
                    return e.getValue();
                }
            }
        }
        return p;
    }
}
