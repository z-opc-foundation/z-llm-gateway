package com.zifang.z.llm.gateway.core.registry;

import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.LlmProvider;
import com.zifang.z.agent.kernel.llm.Model;
import com.zifang.z.llm.gateway.api.dto.LlmModelCard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 目录型 provider 包装 — 用凭据自带的模型卡（DB 下发）取代 kernel provider 的静态目录.
 *
 * <p>动机：kernel 的 {@code OpenAIProvider.listModels/supportsModel} 是硬编码的官方
 * 模型清单（gpt-4o / o1 / ...）。DB 里登记的自建上游（如 macmini 上的 zBiz-Text-35B）
 * 走 OpenAI 兼容协议，但裸名请求会被 {@code supportsModel} 拒认 → ModelRouter 404，
 * {@code /v1/models} 也不广播它们。
 *
 * <p>本包装只在 {@code listModels / supportsModel} 两点覆盖委托者：
 * <ul>
 *   <li>{@code supportsModel}：目录里有（忽略大小写）即认领 —— 裸名路由的关键；</li>
 *   <li>{@code listModels}：返回目录卡 —— {@code /v1/models} 广播的关键。</li>
 * </ul>
 * 其余（chat / streamChat / name / providerParams）全部原样委托，不改变任何请求行为。
 */
public final class CatalogAwareLlmProvider implements LlmProvider {

    private final LlmProvider delegate;
    private final List<Model> catalog;
    private final List<String> catalogIds;

    public CatalogAwareLlmProvider(LlmProvider delegate, List<Model> catalog) {
        this.delegate = delegate;
        this.catalog = catalog == null
                ? Collections.<Model>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(catalog));
        List<String> ids = new ArrayList<>();
        for (Model m : this.catalog) {
            if (m != null && m.getId() != null) {
                ids.add(m.getId());
            }
        }
        this.catalogIds = Collections.unmodifiableList(ids);
    }

    /** 由凭据里的模型卡构造 kernel Model（能力位字符串 → 枚举，未知忽略）。 */
    public static List<Model> toKernelModels(List<LlmModelCard> cards) {
        List<Model> out = new ArrayList<>();
        if (cards == null) {
            return out;
        }
        for (LlmModelCard card : cards) {
            if (card == null || card.getId() == null || card.getId().trim().isEmpty()) {
                continue;
            }
            out.add(new Model(
                    card.getId(),
                    card.getDisplayName() == null ? card.getId() : card.getDisplayName(),
                    "gateway",
                    capabilitiesOf(card.getCapabilities()),
                    card.getContextWindow() == null ? 0L : card.getContextWindow(),
                    card.getMaxOutputTokens() == null ? 0L : card.getMaxOutputTokens()));
        }
        return out;
    }

    private static List<Model.Capability> capabilitiesOf(List<String> caps) {
        List<Model.Capability> out = new ArrayList<>();
        if (caps == null) {
            return out;
        }
        for (String c : caps) {
            if (c == null) {
                continue;
            }
            try {
                out.add(Model.Capability.valueOf(c.trim().toUpperCase()));
            } catch (IllegalArgumentException ignore) {
                // 未知能力位忽略, 不让一个错值把整张卡弄挂
            }
        }
        return out;
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public List<Model> listModels() {
        return catalog;
    }

    @Override
    public boolean supportsModel(String modelId) {
        if (modelId == null) {
            return false;
        }
        for (String id : catalogIds) {
            if (id.equalsIgnoreCase(modelId)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ChatCompletionsResponse chat(ChatCompletionsRequest request) {
        return delegate.chat(request);
    }

    @Override
    public void streamChat(ChatCompletionsRequest request,
                           Consumer<ChatCompletionsResponse> onChunk,
                           Consumer<Throwable> onError) {
        delegate.streamChat(request, onChunk, onError);
    }

    @Override
    public void streamChat(ChatCompletionsRequest request,
                           Consumer<ChatCompletionsResponse> onChunk,
                           Consumer<Throwable> onError,
                           Runnable onComplete) {
        delegate.streamChat(request, onChunk, onError, onComplete);
    }

    @Override
    public Map<String, Object> providerParams() {
        return delegate.providerParams();
    }

    /** 包装的委托者（诊断用）。 */
    public LlmProvider delegate() {
        return delegate;
    }

    @Override
    public String toString() {
        return "catalog[" + delegate.name() + " x" + catalogIds.size() + "]";
    }
}
