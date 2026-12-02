package com.zifang.z.llm.gateway.core.registry;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 凭据仓库 — 持有所有 LlmCredential, 提供按 vendor + alias 查询.
 *
 * <p>本类是网关 AK 集中地. 由 z-llm-admin 通过 refresh() 刷新 (配置中心场景).
 * <p>线程安全: 用 ConcurrentHashMap + 不可变快照避免读写竞争.
 *
 * <p>实现 InitializingBean 是因为 @ConfigurationProperties 的字段绑定发生在
 * <p>bean 构造之后, 必须在 afterPropertiesSet() 才能读到 yml 真实值.
 */
public class LlmCredentialStore implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(LlmCredentialStore.class);

    /** vendor → 该 vendor 的凭据列表 (按 priority 升序). */
    private final Map<Vendor, List<LlmCredential>> byVendor = new ConcurrentHashMap<>();

    /** alias → 凭据 (单一映射, 假设 alias 全局唯一). */
    private final Map<String, LlmCredential> byAlias = new ConcurrentHashMap<>();

    private final GatewayProperties properties;

    public LlmCredentialStore(GatewayProperties properties) {
        this.properties = properties;
    }

    /** 由配置面 (DB) 下发的受管凭据; 按 alias 覆盖同名的静态配置凭据. 空 = 不参与. */
    private volatile List<LlmCredential> managedCredentials = java.util.Collections.emptyList();

    @Override
    public void afterPropertiesSet() {
        reload();
    }

    /** 从配置重新加载 (保留已下发的受管凭据). */
    public synchronized void reload() {
        rebuild();
    }

    /**
     * 应用配置面 (DB) 下发的受管凭据, 与静态配置合并后重建.
     *
     * <p>这是"UI/DB 里写的供应商+模型 → 网关运行时"的桥: 配置模块在 CRUD 后调用它,
     * 使新增或修改的 provider 立即进入凭据池, 从而被 {@code ModelRouter} 路由消费 ——
     * 否则前端配置的模型在网关运行时不可见, 请求必然 model not found.
     *
     * <p>按 alias 去重: 受管凭据覆盖同 alias 的静态配置凭据 (DB 是配置面的权威).
     *
     * <p>防呆: 上一份受管凭据非空而本次推送为空时<b>拒绝替换</b>并返回 false.
     * "从有变全空"几乎总是连错库 / 查询故障 / 清表事故, 而不是用户真的一次删光了所有
     * 供应商; 此时保持旧快照继续服务 (被撤回的凭据至多多活到重启) 远比让全部模型
     * 瞬间 404 安全. 确要清空时, 重启进程即可 (启动装载不受此闸约束).
     *
     * @return 是否已应用; false = 被防呆闸拒绝, 运行时保持原快照
     */
    public synchronized boolean applyManaged(List<LlmCredential> managed) {
        List<LlmCredential> incoming = managed == null
                ? java.util.Collections.emptyList()
                : new ArrayList<>(managed);
        if (incoming.isEmpty() && !managedCredentials.isEmpty()) {
            log.error("managed credential push would clear the managed set (previous {} credentials) "
                    + "- rejected to protect the running snapshot; restart to apply an intentional wipe",
                    managedCredentials.size());
            return false;
        }
        this.managedCredentials = incoming;
        rebuild();
        return true;
    }

    private void rebuild() {
        // 先按 alias 归集: 静态配置为底, 受管凭据按 alias 覆盖.
        Map<String, LlmCredential> byAliasMap = new java.util.LinkedHashMap<>();
        for (LlmCredential cred : properties.getCredentials()) {
            if (cred.getAlias() == null || cred.getAlias().isEmpty()) {
                continue;
            }
            byAliasMap.put(cred.getAlias(), cred);
        }
        for (LlmCredential cred : managedCredentials) {
            if (cred.getAlias() == null || cred.getAlias().isEmpty()) {
                continue;
            }
            byAliasMap.put(cred.getAlias(), cred);
        }

        Map<Vendor, List<LlmCredential>> newByVendor = new EnumMap<>(Vendor.class);
        Map<String, LlmCredential> newByAlias = new ConcurrentHashMap<>();
        for (LlmCredential cred : byAliasMap.values()) {
            if (cred.getVendor() == null) {
                log.warn("Skip credential without vendor: alias={}", cred.getAlias());
                continue;
            }
            newByVendor.computeIfAbsent(cred.getVendor(), v -> new ArrayList<>()).add(cred);
            newByAlias.put(cred.getAlias(), cred);
        }

        // 按 priority 升序
        for (List<LlmCredential> list : newByVendor.values()) {
            list.sort((a, b) -> {
                Integer pa = a.getPriority() == null ? 100 : a.getPriority();
                Integer pb = b.getPriority() == null ? 100 : b.getPriority();
                return pa.compareTo(pb);
            });
        }

        this.byVendor.clear();
        this.byVendor.putAll(newByVendor);
        this.byAlias.clear();
        this.byAlias.putAll(newByAlias);
        log.info("LlmCredentialStore reloaded: vendors={}, total={}, managed={}",
                newByVendor.size(), newByAlias.size(), managedCredentials.size());
    }

    /** 按 vendor 列出所有可用凭据 (已按 priority 排序). */
    public List<LlmCredential> findByVendor(Vendor vendor) {
        if (vendor == null) {
            return java.util.Collections.emptyList();
        }
        List<LlmCredential> list = byVendor.get(vendor);
        if (list == null) {
            return java.util.Collections.emptyList();
        }
        // 过滤掉非 active 的
        List<LlmCredential> active = new ArrayList<>();
        for (LlmCredential c : list) {
            String status = c.getStatus();
            if (status == null || "active".equalsIgnoreCase(status)) {
                active.add(c);
            }
        }
        return active;
    }

    /** 按 alias 查找. */
    public LlmCredential findByAlias(String alias) {
        if (alias == null) {
            return null;
        }
        return byAlias.get(alias);
    }

    /**
     * 该凭据是否声明自己服务这个 model.
     *
     * <p>{@code allowedModels} 为空 = 不限制; 否则按大小写不敏感的精确名匹配,
     * 单条 {@code "*"} 同样视为不限制。两个 OpenAI 兼容上游 (如官方与本地
     * Ollama/OpenAI 代理) 共用 {@code vendor=OPENAI} 时, 这个白名单是唯一的
     * 区分手段 —— 否则按 priority 取第一个凭据, 两个上游会被当成同一个。
     */
    public boolean serves(LlmCredential cred, String model) {
        if (cred == null || model == null) {
            return false;
        }
        List<String> allowed = cred.getAllowedModels();
        if (allowed == null || allowed.isEmpty()) {
            return true;
        }
        for (String a : allowed) {
            if (a == null) {
                continue;
            }
            String t = a.trim();
            if (t.isEmpty() || "*".equals(t)) {
                return true;
            }
            if (t.equalsIgnoreCase(model)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该 vendor 下声明服务此 model 的凭据 (按 priority 升序).
     *
     * <p>与 {@link #findByVendor} 的区别只在于多一道 {@code allowedModels} 过滤,
     * 所以结果里 priority 最低的那条才是这次请求该用的凭据。
     */
    public List<LlmCredential> findByVendorAndModel(Vendor vendor, String model) {
        List<LlmCredential> out = new ArrayList<>();
        for (LlmCredential c : findByVendor(vendor)) {
            if (serves(c, model)) {
                out.add(c);
            }
        }
        return out;
    }

    /** 取该 vendor 的最优凭据 (priority 最低的 active 凭据). */
    public LlmCredential pick(Vendor vendor) {
        List<LlmCredential> list = findByVendor(vendor);
        if (list.isEmpty()) {
            throw GatewayException.internal("No active credential for vendor " + vendor, null);
        }
        return list.get(0);
    }

    public int size() {
        return byAlias.size();
    }
}