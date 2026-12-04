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

    /**
     * 运维在控制面直接改的凭据 (覆盖层), 优先级高于静态配置与受管凭据.
     *
     * <p>存在的理由: 上游 apiKey 轮换、临时加一条兜底上游, 都不该要求重启进程 ——
     * 容器里的环境变量是启动时注入的, 改 yml 也要重启; 这层给运维一条运行时可改、
     * 可持久化的旁路。空 = 不参与。
     */
    private volatile List<LlmCredential> overrideCredentials = java.util.Collections.emptyList();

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
     * 瞬间 404 安全.
     *
     * @return 是否已应用; false = 被防呆闸拒绝, 运行时保持原快照
     */
    public synchronized boolean applyManaged(List<LlmCredential> managed) {
        return applyManaged(managed, false);
    }

    /**
     * 应用受管凭据, {@code explicitWipe} 表达"这次清空是用户明确要的".
     *
     * <p>只有用户显式删光供应商 (配置面在删除后确认 DB 里已无供应商) 才传 true ——
     * 那时"受管凭据为空"是真实状态而不是查询故障, 不该被防呆闸拦下, 否则删完还得重启进程。
     * 任何非显式来源的清空 (定时对账、查询异常) 一律走 false, 保持旧快照。
     *
     * @return 是否已应用; false = 被防呆闸拒绝, 运行时保持原快照
     */
    public synchronized boolean applyManaged(List<LlmCredential> managed, boolean explicitWipe) {
        List<LlmCredential> incoming = managed == null
                ? java.util.Collections.emptyList()
                : new ArrayList<>(managed);
        if (incoming.isEmpty() && !managedCredentials.isEmpty() && !explicitWipe) {
            log.error("managed credential push would clear the managed set (previous {} credentials) "
                    + "- rejected to protect the running snapshot; restart to apply an intentional wipe",
                    managedCredentials.size());
            return false;
        }
        if (incoming.isEmpty() && explicitWipe && !managedCredentials.isEmpty()) {
            log.warn("managed credential set wiped explicitly ({} credentials dropped) "
                    + "- the gateway will stop serving those models", managedCredentials.size());
        }
        this.managedCredentials = incoming;
        rebuild();
        return true;
    }

    private void rebuild() {
        // 先按 alias 归集: 静态配置为底, 受管凭据按 alias 覆盖, 运维覆盖层最后压顶.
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
        for (LlmCredential cred : overrideCredentials) {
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
        log.info("LlmCredentialStore reloaded: vendors={}, total={}, managed={}, overrides={}",
                newByVendor.size(), newByAlias.size(), managedCredentials.size(),
                overrideCredentials.size());
    }

    /**
     * 应用运维覆盖层的凭据 (控制面直接改的那批), 与静态配置、受管凭据合并后重建.
     *
     * <p>与 {@link #applyManaged} 的差别: 这里<b>没有</b>"从有变全空"的防呆闸 ——
     * 运维在控制面上明确点的操作, 空就是"把这些覆盖撤掉", 不该被当成故障拦下。
     *
     * @return 覆盖层当前生效的凭据条数
     */
    public synchronized int applyOverrides(List<LlmCredential> overrides) {
        this.overrideCredentials = overrides == null
                ? java.util.Collections.emptyList()
                : new ArrayList<>(overrides);
        rebuild();
        return this.overrideCredentials.size();
    }

    /** 当前运维覆盖层的凭据. */
    public List<LlmCredential> overrides() {
        return java.util.Collections.unmodifiableList(new ArrayList<>(overrideCredentials));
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
     * <p>两个 OpenAI 兼容上游 (如官方与本地 Ollama/OpenAI 代理) 共用 {@code vendor=OPENAI} 时,
     * 这个白名单是唯一的区分手段 —— 否则按 priority 取第一个凭据, 两个上游会被当成同一个。
     *
     * <p>三种语义, 靠 {@code allowedModels} 是否为 null 区分:
     * <ul>
     *   <li>null — 未声明白名单, 不限制 (静态配置的常规形态)</li>
     *   <li>空列表 — 显式声明"不服务任何模型" (该供应商的模型被全部禁用)</li>
     *   <li>非空 — 按名单精确匹配 (大小写不敏感); 单条 {@code "*"} 视为不限制</li>
     * </ul>
     *
     * <p>空列表必须与 null 区分开: 受管凭据的白名单来自 DB 里该供应商的启用模型集合,
     * 集合为空意味着"这个供应商当前一个模型都没开", 若按"不限制"处理, 它会认领
     * 网关上所有模型 —— 把请求路由到一台没有对应模型的机器上。
     */
    public boolean serves(LlmCredential cred, String model) {
        if (cred == null || model == null) {
            return false;
        }
        List<String> allowed = cred.getAllowedModels();
        if (allowed == null) {
            return true;
        }
        if (allowed.isEmpty()) {
            return false;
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