package com.zifang.z.llm.gateway.core.registry;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.credential.persist.CredentialOverridePersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运维覆盖层服务 — 控制面直接改上游凭据, 改完立刻生效, 可选落盘.
 *
 * <p>覆盖层优先级最高: 静态配置 (yml) &lt; 受管凭据 (DB 配置面) &lt; 运维覆盖层。
 * 因此"配置面里配的 key 被轮换了"这类临时情况, 用它顶一下不必改库也不必重启。
 *
 * <p>写操作会同步落盘 (配了持久化路径时), 重启后自动恢复 —— 否则改一次 key 重启就丢,
 * 那这条旁路就没有运维价值。
 */
public class CredentialOverrideService {

    private static final Logger log = LoggerFactory.getLogger(CredentialOverrideService.class);

    private final LlmCredentialStore credentialStore;
    private final LlmProviderRegistry providerRegistry;
    private final CredentialOverridePersistence persistence;

    public CredentialOverrideService(LlmCredentialStore credentialStore,
                                     LlmProviderRegistry providerRegistry,
                                     CredentialOverridePersistence persistence) {
        this.credentialStore = credentialStore;
        this.providerRegistry = providerRegistry;
        this.persistence = persistence == null
                ? new CredentialOverridePersistence.Noop() : persistence;
    }

    /** 启动时恢复上次落盘的覆盖层. */
    public synchronized int restore() {
        List<LlmCredential> loaded = persistence.load();
        if (loaded == null || loaded.isEmpty()) {
            return 0;
        }
        apply(loaded);
        log.info("restored credential overrides: {} entries", loaded.size());
        return loaded.size();
    }

    /** 覆盖层当前内容. */
    public List<LlmCredential> list() {
        return credentialStore.overrides();
    }

    /**
     * 新增或改写一条覆盖层凭据 (按 alias).
     *
     * <p>alias 必填; vendor 必填 (决定路由与协议形状); 其余字段 (apiKey/baseUrl/priority/
     * allowedModels/status) 缺省时沿用同 alias 的既有条目 —— 改 key 时不必把整条重报一遍。
     */
    public synchronized LlmCredential upsert(LlmCredential input) {
        if (input == null || input.getAlias() == null || input.getAlias().trim().isEmpty()) {
            throw GatewayException.invalidRequest("credential alias is required");
        }
        String alias = input.getAlias().trim();
        Map<String, LlmCredential> merged = new LinkedHashMap<>();
        for (LlmCredential c : credentialStore.overrides()) {
            merged.put(c.getAlias(), c);
        }
        LlmCredential existing = merged.get(alias);
        LlmCredential target = existing == null ? new LlmCredential() : existing;
        if (input.getVendor() != null) {
            target.setVendor(input.getVendor());
        }
        if (target.getVendor() == null) {
            throw GatewayException.invalidRequest("credential vendor is required");
        }
        if (input.getApiKey() != null) {
            target.setApiKey(input.getApiKey());
        }
        if (input.getBaseUrl() != null) {
            target.setBaseUrl(input.getBaseUrl());
        }
        if (input.getPriority() != null) {
            target.setPriority(input.getPriority());
        }
        if (input.getAllowedModels() != null) {
            target.setAllowedModels(new ArrayList<>(input.getAllowedModels()));
        }
        if (input.getStatus() != null) {
            target.setStatus(input.getStatus());
        }
        target.setAlias(alias);
        if (target.getStatus() == null || target.getStatus().isEmpty()) {
            target.setStatus("active");
        }
        merged.put(alias, target);
        List<LlmCredential> next = new ArrayList<>(merged.values());
        apply(next);
        persistence.save(next);
        log.info("credential override upserted: alias={} vendor={}", alias, target.getVendor());
        return target;
    }

    /** 撤掉一条覆盖层凭据 (该 alias 回到静态配置/受管凭据的版本). */
    public synchronized boolean remove(String alias) {
        if (alias == null || alias.trim().isEmpty()) {
            return false;
        }
        String key = alias.trim();
        Map<String, LlmCredential> merged = new LinkedHashMap<>();
        for (LlmCredential c : credentialStore.overrides()) {
            merged.put(c.getAlias(), c);
        }
        if (merged.remove(key) == null) {
            return false;
        }
        List<LlmCredential> next = new ArrayList<>(merged.values());
        apply(next);
        persistence.save(next);
        log.info("credential override removed: alias={}", key);
        return true;
    }

    /** 从持久化文件重载覆盖层 (运维直接改文件后用). */
    public synchronized int reload() {
        List<LlmCredential> loaded = persistence.load();
        apply(loaded == null ? new ArrayList<>() : loaded);
        return credentialStore.overrides().size();
    }

    private void apply(List<LlmCredential> overrides) {
        credentialStore.applyOverrides(overrides);
        providerRegistry.rebuild();
    }

    /** 便捷构造 — 只给 vendor + apiKey 的最小凭据. */
    public static LlmCredential of(Vendor vendor, String alias, String apiKey) {
        LlmCredential c = new LlmCredential();
        c.setVendor(vendor);
        c.setAlias(alias);
        c.setApiKey(apiKey);
        return c;
    }
}
