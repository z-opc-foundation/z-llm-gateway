package com.zifang.z.llm.gateway.config.service;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.util.core.lang.StringUtil;
import com.zifang.z.llm.gateway.api.dto.LlmModelCard;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.config.entity.LlmModel;
import com.zifang.z.llm.gateway.config.entity.LlmProvider;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * DB 里的 Provider/Model 元数据 → 网关运行时 {@link LlmCredential} 的映射 (纯函数, 可单测).
 *
 * <p>一条 provider 产出一条凭据:
 * <ul>
 *   <li>alias = providerCode (路由键)</li>
 *   <li>vendor = 由 providerType 解析 (openai/anthropic/deepseek/qwen/dashscope/gemini)</li>
 *   <li>apiKey / baseUrl / priority 原样透传</li>
 *   <li>allowedModels = 该 provider 下 enabled 的 modelCode 集合 (服务能力白名单);
 *       集合为空时也照样下发 (空 = 该 provider 不服务任何模型), 不能留成 null ——
 *       null 在运行时表示"不限制", 会让一个模型全被禁用的 provider 认领网关上所有模型</li>
 *   <li>modelCatalog = 同一批 enabled 模型行的模型卡 (展示名/上下文/能力位),
 *       非空时运行时用它取代 provider 静态目录 (listModels/supportsModel 以 DB 为准)</li>
 *   <li>status = enabled ? active : disabled</li>
 * </ul>
 *
 * <p>不支持/未知的 vendor 直接跳过, 不产出凭据 —— 不能让一段无效配置把整个网关弄挂.
 */
public final class ManagedCredentialMapper {

    private ManagedCredentialMapper() {
    }

    /**
     * 由 DB 的 providers + models 构造受管凭据列表.
     *
     * @param providers 全部供应商 (含 enabled=0 的, 由 status 表达禁用)
     * @param models    全部模型 (含 enabled=0 的)
     */
    public static List<LlmCredential> toCredentials(List<LlmProvider> providers, List<LlmModel> models) {
        // providerCode → enabled 模型行 (建白名单 + 模型卡, 同一集合两种投影)
        java.util.Map<String, List<LlmModel>> rowsByProvider = new LinkedHashMap<>();
        if (models != null) {
            for (LlmModel m : models) {
                if (m == null || m.getModelCode() == null || m.getProviderCode() == null) {
                    continue;
                }
                if (!isEnabled(m.getEnabled())) {
                    continue;
                }
                rowsByProvider
                        .computeIfAbsent(m.getProviderCode(), k -> new ArrayList<>())
                        .add(m);
            }
        }

        List<LlmCredential> out = new ArrayList<>();
        if (providers == null) {
            return out;
        }
        for (LlmProvider p : providers) {
            if (p == null || !StringUtils.hasText(p.getProviderCode())) {
                continue;
            }
            Vendor vendor = resolveVendor(p.getProviderType());
            if (vendor == null) {
                continue;
            }
            List<LlmModel> rows = rowsByProvider.getOrDefault(p.getProviderCode(), new ArrayList<>());
            LlmCredential c = new LlmCredential();
            c.setAlias(p.getProviderCode());
            c.setVendor(vendor);
            c.setApiKey(p.getApiKey());
            c.setBaseUrl(p.getBaseUrl());
            c.setPriority(p.getPriority());
            c.setStatus(isEnabled(p.getEnabled()) ? "active" : "disabled");
            // 白名单恒非 null: 空集合 = 该供应商当前一个启用模型都没有, 运行时不得让它认领任何模型.
            List<String> allowed = new ArrayList<>();
            List<LlmModelCard> catalog = new ArrayList<>();
            for (LlmModel m : rows) {
                allowed.add(m.getModelCode());
                catalog.add(toCard(m));
            }
            c.setAllowedModels(new ArrayList<>(new LinkedHashSet<>(allowed)));
            c.setModelCatalog(catalog);
            out.add(c);
        }
        return out;
    }

    /** LlmModel 行 → 模型卡. 能力位: chat 型默认带 chat/stream, 功能调用/视觉按标志位. */
    private static LlmModelCard toCard(LlmModel m) {
        List<String> caps = new ArrayList<>();
        String type = StringUtil.trimToEmpty(m.getModelType()).toLowerCase();
        boolean chat = type.isEmpty() || "chat".equals(type);
        if (chat) {
            caps.add("chat");
            caps.add("stream");
        }
        if (Objects.equals(m.getSupportsFunctionCall(), 1)) {
            caps.add("tools");
        }
        if (Objects.equals(m.getSupportsVision(), 1)) {
            caps.add("vision");
        }
        return new LlmModelCard(
                m.getModelCode(),
                StringUtils.hasText(m.getModelName()) ? m.getModelName() : m.getModelCode(),
                m.getContextWindow() == null ? null : m.getContextWindow().longValue(),
                m.getMaxOutputTokens() == null ? null : m.getMaxOutputTokens().longValue(),
                caps);
    }

    /** providerType → Vendor; 未知/不支持返回 null. */
    public static Vendor resolveVendor(String providerType) {
        if (!StringUtils.hasText(providerType)) {
            return null;
        }
        String t = providerType.trim();
        for (Vendor v : Vendor.values()) {
            if (v.code().equalsIgnoreCase(t)) {
                return v;
            }
        }
        return null;
    }

    private static boolean isEnabled(Integer enabled) {
        return Objects.equals(enabled, 1);
    }
}