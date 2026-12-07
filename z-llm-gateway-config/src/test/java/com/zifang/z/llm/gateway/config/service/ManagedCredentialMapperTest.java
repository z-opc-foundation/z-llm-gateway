package com.zifang.z.llm.gateway.config.service;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.LlmModelCard;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.config.entity.LlmModel;
import com.zifang.z.llm.gateway.config.entity.LlmProvider;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * DB 的 Provider/Model → 运行时 LlmCredential 的映射.
 */
public class ManagedCredentialMapperTest {

    private LlmProvider provider(String code, String type, Integer enabled) {
        LlmProvider p = new LlmProvider();
        p.setProviderCode(code);
        p.setProviderName(code);
        p.setProviderType(type);
        p.setBaseUrl("https://" + code + ".example.com/v1");
        p.setApiKey("ak-" + code);
        p.setEnabled(enabled);
        p.setPriority(10);
        return p;
    }

    private LlmModel model(String code, String providerCode, Integer enabled) {
        LlmModel m = new LlmModel();
        m.setModelCode(code);
        m.setModelName(code);
        m.setProviderCode(providerCode);
        m.setEnabled(enabled);
        return m;
    }

    @Test
    public void mapsProviderAndEnabledModels() {
        List<LlmProvider> providers = List.of(provider("deepseek-main", "deepseek", 1));
        List<LlmModel> models = Arrays.asList(
                model("deepseek-chat", "deepseek-main", 1),
                model("deepseek-reasoner", "deepseek-main", 1),
                model("deepseek-disabled-model", "deepseek-main", 0)); // disabled 不进白名单

        List<LlmCredential> out = ManagedCredentialMapper.toCredentials(providers, models);

        assertEquals(1, out.size());
        LlmCredential c = out.get(0);
        assertEquals("deepseek-main", c.getAlias());
        assertEquals(Vendor.DEEPSEEK, c.getVendor());
        assertEquals("ak-deepseek-main", c.getApiKey());
        assertEquals("active", c.getStatus());
        assertNotNull(c.getAllowedModels());
        assertEquals(2, c.getAllowedModels().size());
        assertTrue(c.getAllowedModels().contains("deepseek-chat"));
        assertTrue(c.getAllowedModels().contains("deepseek-reasoner"));
        // 模型卡与白名单同源: enabled 的进, disabled 的不进
        assertNotNull(c.getModelCatalog());
        assertEquals(2, c.getModelCatalog().size());
        assertEquals("deepseek-chat", c.getModelCatalog().get(0).getId());
    }

    /** 模型卡要带上展示名 / 上下文 / 能力位 (vision/tools 按 DB 标志位映射). */
    @Test
    public void modelCardCarriesMetadataAndCapabilities() {
        List<LlmProvider> providers = List.of(provider("macmini", "openai", 1));

        LlmModel text = model("zBiz-Text-35B", "macmini", 1);
        text.setModelName("Qwen4-35B-A3B (Mac mini)");
        text.setModelType("chat");
        text.setContextWindow(65536);
        text.setMaxOutputTokens(8192);
        text.setSupportsFunctionCall(1);

        LlmModel vision = model("zBiz-Vision-35B", "macmini", 1);
        vision.setModelName("Qwen4-35B-A3B Vision");
        vision.setModelType("chat");
        vision.setSupportsVision(1);
        vision.setSupportsFunctionCall(1);

        LlmModel embedding = model("test-embedding", "macmini", 1);
        embedding.setModelType("embedding");

        List<LlmCredential> out = ManagedCredentialMapper.toCredentials(providers, Arrays.asList(text, vision, embedding));

        assertEquals(1, out.size());
        List<LlmModelCard> catalog = out.get(0).getModelCatalog();
        assertEquals(3, catalog.size());

        LlmModelCard textCard = catalog.get(0);
        assertEquals("zBiz-Text-35B", textCard.getId());
        assertEquals("Qwen4-35B-A3B (Mac mini)", textCard.getDisplayName());
        assertEquals(Long.valueOf(65536L), textCard.getContextWindow());
        assertEquals(Long.valueOf(8192L), textCard.getMaxOutputTokens());
        assertTrue(textCard.getCapabilities().contains("chat"));
        assertTrue(textCard.getCapabilities().contains("stream"));
        assertTrue(textCard.getCapabilities().contains("tools"));
        assertTrue("没开视觉就不该有 vision 位", !textCard.getCapabilities().contains("vision"));

        LlmModelCard visionCard = catalog.get(1);
        assertTrue(visionCard.getCapabilities().contains("vision"));
        assertTrue(visionCard.getCapabilities().contains("tools"));

        assertTrue("非 chat 型不带 chat/stream 位", catalog.get(2).getCapabilities().isEmpty());
    }

    /** modelName 缺省时展示名回落 modelCode, 数值缺省时保持 null. */
    @Test
    public void modelCardFallsBackWhenMetadataMissing() {
        List<LlmProvider> providers = List.of(provider("openai-idle", "openai", 1));
        LlmModel bare = model("some-model", "openai-idle", 1);
        List<LlmCredential> out = ManagedCredentialMapper.toCredentials(providers, List.of(bare));

        LlmModelCard card = out.get(0).getModelCatalog().get(0);
        assertEquals("some-model", card.getDisplayName());
        assertNull(card.getContextWindow());
        assertNull(card.getMaxOutputTokens());
        assertTrue("modelType 为空按 chat 处理", card.getCapabilities().contains("chat"));
    }

    @Test
    public void providerWithoutEnabledModelsGetsEmptyWhitelist() {
        // 模型全被禁用的供应商: 白名单必须是空集合而不是 null ——
        // null 在运行时表示"不限制", 会让它认领网关上所有模型.
        List<LlmProvider> providers = List.of(provider("openai-idle", "openai", 1));
        List<LlmModel> models = List.of(model("gpt-4o", "openai-idle", 0));

        List<LlmCredential> out = ManagedCredentialMapper.toCredentials(providers, models);

        assertEquals(1, out.size());
        LlmCredential c = out.get(0);
        assertNotNull("白名单恒非 null", c.getAllowedModels());
        assertTrue("模型全禁用时白名单为空集合", c.getAllowedModels().isEmpty());
    }

    @Test
    public void providerWithoutAnyModelRowGetsEmptyWhitelist() {
        List<LlmProvider> providers = List.of(provider("openai-fresh", "openai", 1));
        List<LlmCredential> out = ManagedCredentialMapper.toCredentials(providers, List.of());
        assertNotNull(out.get(0).getAllowedModels());
        assertTrue(out.get(0).getAllowedModels().isEmpty());
    }

    @Test
    public void disabledProviderHasDisabledStatus() {
        LlmProvider p = provider("openai-old", "openai", 0);
        List<LlmCredential> out = ManagedCredentialMapper.toCredentials(List.of(p), List.of());
        assertEquals(1, out.size());
        assertEquals("disabled", out.get(0).getStatus());
    }

    @Test
    public void unknownVendorIsSkipped() {
        LlmProvider p = provider("mystery", "mystery-vendor", 1);
        List<LlmCredential> out = ManagedCredentialMapper.toCredentials(List.of(p), List.of());
        assertTrue(out.isEmpty());
    }

    @Test
    public void resolveVendorIsCaseInsensitiveAndRejectsUnknown() {
        assertEquals(Vendor.OPENAI, ManagedCredentialMapper.resolveVendor("openai"));
        assertEquals(Vendor.QWEN, ManagedCredentialMapper.resolveVendor("QWEN"));
        assertNull(ManagedCredentialMapper.resolveVendor("not-a-vendor"));
        assertNull(ManagedCredentialMapper.resolveVendor(null));
    }

    @Test
    public void nullProviderListYieldsEmpty() {
        assertTrue(ManagedCredentialMapper.toCredentials(null, List.of()).isEmpty());
    }
}