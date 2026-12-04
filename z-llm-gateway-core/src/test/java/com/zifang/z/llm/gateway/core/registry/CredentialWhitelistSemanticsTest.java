package com.zifang.z.llm.gateway.core.registry;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 凭据白名单语义 — null=不限制, 空集合=不服务任何模型.
 *
 * <p>受管凭据 (来自 DB) 的白名单恒非 null: 该供应商的启用模型集合为空时下发空集合。
 * 若按"空=不限制"处理, 一个模型全被禁用的供应商会认领网关上所有模型, 请求被路由到
 * 一台根本没有对应模型的机器上。
 */
public class CredentialWhitelistSemanticsTest {

    private LlmCredential credential(String alias, java.util.List<String> allowed) {
        LlmCredential c = new LlmCredential();
        c.setVendor(Vendor.OPENAI);
        c.setAlias(alias);
        c.setApiKey("sk-" + alias);
        c.setPriority(10);
        c.setStatus("active");
        c.setAllowedModels(allowed);
        return c;
    }

    @Test
    public void nullWhitelistMeansUnrestricted() {
        LlmCredentialStore store = TestFixtures.store(TestFixtures.properties());
        LlmCredential c = credential("open", null);
        assertTrue("null 白名单 = 不限制", store.serves(c, "gpt-4o"));
        assertTrue(store.serves(c, "anything-else"));
    }

    @Test
    public void emptyWhitelistServesNoModel() {
        LlmCredentialStore store = TestFixtures.store(TestFixtures.properties());
        LlmCredential c = credential("idle", Collections.emptyList());
        assertFalse("空白名单 = 一个模型都不服务", store.serves(c, "gpt-4o"));
        assertFalse(store.serves(c, "qwen3:30b"));
    }

    @Test
    public void nonEmptyWhitelistMatchesExactly() {
        LlmCredentialStore store = TestFixtures.store(TestFixtures.properties());
        LlmCredential c = credential("scoped", Arrays.asList("gpt-4o", "qwen3:30b"));
        assertTrue(store.serves(c, "gpt-4o"));
        assertTrue("大小写不敏感", store.serves(c, "GPT-4O"));
        assertFalse(store.serves(c, "claude-3-5-sonnet"));
    }

    @Test
    public void wildcardEntryMeansUnrestricted() {
        LlmCredentialStore store = TestFixtures.store(TestFixtures.properties());
        LlmCredential c = credential("wild", Collections.singletonList("*"));
        assertTrue(store.serves(c, "whatever"));
    }

    @Test
    public void emptyWhitelistCredentialIsNotRoutable() {
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        LlmCredential managed = credential("managed-idle", Collections.emptyList());
        assertTrue(store.applyManaged(Collections.singletonList(managed)));

        // 该凭据在按 vendor 取的时候存在, 但按模型筛的时候必须落选.
        assertNotNull(store.findByAlias("managed-idle"));
        assertTrue(store.findByVendorAndModel(Vendor.OPENAI, "gpt-4o").isEmpty());
    }

    @Test
    public void explicitWipeClearsManagedSet() {
        GatewayProperties props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "static-ak", 1));
        LlmCredentialStore store = TestFixtures.store(props);
        assertTrue(store.applyManaged(Collections.singletonList(
                credential("managed-a", Collections.singletonList("gpt-4o")))));
        assertNotNull(store.findByAlias("managed-a"));

        // 显式清空 (用户删光了供应商) 必须放行, 否则删完还得重启进程.
        assertTrue("显式清空必须被接受", store.applyManaged(Collections.emptyList(), true));
        assertNull("受管凭据已清空", store.findByAlias("managed-a"));
        assertNotNull("静态凭据不受影响", store.findByAlias("static-ak"));
    }

    @Test
    public void nonExplicitWipeStillRejected() {
        GatewayProperties props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "static-ak", 1));
        LlmCredentialStore store = TestFixtures.store(props);
        assertTrue(store.applyManaged(Collections.singletonList(
                credential("managed-a", Collections.singletonList("gpt-4o")))));

        assertFalse("非显式的清空仍被防呆闸拒绝",
                store.applyManaged(Collections.emptyList(), false));
        assertNotNull(store.findByAlias("managed-a"));
    }
}
