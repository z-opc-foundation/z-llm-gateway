package com.zifang.z.llm.gateway.core.registry;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.credential.persist.CredentialOverridePersistence;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 运维覆盖层 — 控制面直接改上游凭据, 改完立刻生效, 可落盘可重载.
 */
public class CredentialOverrideServiceTest {

    private static class MemoryPersistence implements CredentialOverridePersistence {
        private List<LlmCredential> saved = new ArrayList<>();

        @Override
        public void save(List<LlmCredential> overrides) {
            saved = new ArrayList<>(overrides);
        }

        @Override
        public List<LlmCredential> load() {
            return new ArrayList<>(saved);
        }
    }

    private LlmCredential credential(String alias, Vendor vendor, String apiKey) {
        LlmCredential c = new LlmCredential();
        c.setAlias(alias);
        c.setVendor(vendor);
        c.setApiKey(apiKey);
        return c;
    }

    @Test
    public void upsertTakesEffectImmediately() {
        GatewayProperties props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "static-ak", 10));
        LlmCredentialStore store = TestFixtures.store(props);
        LlmProviderRegistry registry = TestFixtures.registry(store);
        CredentialOverrideService service = new CredentialOverrideService(store, registry,
                new MemoryPersistence());

        LlmCredential saved = service.upsert(
                credential("runtime-ak", Vendor.OPENAI, "sk-runtime"));

        assertEquals("runtime-ak", saved.getAlias());
        assertNotNull("覆盖层凭据立刻进池", store.findByAlias("runtime-ak"));
        assertEquals("sk-runtime", store.findByAlias("runtime-ak").getApiKey());
        assertEquals("active", store.findByAlias("runtime-ak").getStatus());
    }

    @Test
    public void upsertMergesPartialUpdateIntoExistingEntry() {
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        CredentialOverrideService service = new CredentialOverrideService(store,
                TestFixtures.registry(store), new MemoryPersistence());

        LlmCredential first = credential("runtime-ak", Vendor.OPENAI, "sk-1");
        first.setBaseUrl("https://a.example.com/v1");
        first.setPriority(7);
        service.upsert(first);

        // 只改 key: vendor/baseUrl/priority 沿用原条目.
        LlmCredential patch = new LlmCredential();
        patch.setAlias("runtime-ak");
        patch.setApiKey("sk-2");
        service.upsert(patch);

        LlmCredential merged = store.findByAlias("runtime-ak");
        assertEquals("sk-2", merged.getApiKey());
        assertEquals(Vendor.OPENAI, merged.getVendor());
        assertEquals("https://a.example.com/v1", merged.getBaseUrl());
        assertEquals(Integer.valueOf(7), merged.getPriority());
    }

    @Test
    public void overrideBeatsManagedCredential() {
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        LlmProviderRegistry registry = TestFixtures.registry(store);
        CredentialOverrideService service = new CredentialOverrideService(store, registry,
                new MemoryPersistence());

        store.applyManaged(Collections.singletonList(
                credential("shared", Vendor.OPENAI, "sk-managed")));
        service.upsert(credential("shared", Vendor.OPENAI, "sk-override"));

        assertEquals("覆盖层优先级高于受管凭据", "sk-override",
                store.findByAlias("shared").getApiKey());
    }

    @Test
    public void removeFallsBackToLowerLayer() {
        GatewayProperties props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "static-ak", 10));
        LlmCredentialStore store = TestFixtures.store(props);
        CredentialOverrideService service = new CredentialOverrideService(store,
                TestFixtures.registry(store), new MemoryPersistence());

        service.upsert(credential("static-ak", Vendor.OPENAI, "sk-override"));
        assertEquals("sk-override", store.findByAlias("static-ak").getApiKey());

        assertTrue(service.remove("static-ak"));
        assertEquals("撤掉覆盖后回到静态配置的值", "sk-test-static-ak",
                store.findByAlias("static-ak").getApiKey());
        assertFalse("重复撤掉返回 false", service.remove("static-ak"));
    }

    @Test
    public void stateSurvivesRestartViaPersistence() {
        MemoryPersistence persistence = new MemoryPersistence();
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        CredentialOverrideService service = new CredentialOverrideService(store,
                TestFixtures.registry(store), persistence);
        service.upsert(credential("runtime-ak", Vendor.OPENAI, "sk-runtime"));

        // 模拟重启: 新 store + 新 service, 凭据从落盘文件恢复.
        LlmCredentialStore store2 = TestFixtures.store(TestFixtures.properties());
        CredentialOverrideService service2 = new CredentialOverrideService(store2,
                TestFixtures.registry(store2), persistence);
        assertEquals(1, service2.restore());
        assertEquals("sk-runtime", store2.findByAlias("runtime-ak").getApiKey());
    }

    @Test
    public void reloadPicksUpExternalFileChange() {
        MemoryPersistence persistence = new MemoryPersistence();
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        CredentialOverrideService service = new CredentialOverrideService(store,
                TestFixtures.registry(store), persistence);

        // 运维直接改了落盘文件.
        persistence.saved = Collections.singletonList(
                credential("file-ak", Vendor.OPENAI, "sk-from-file"));
        assertEquals(1, service.reload());
        assertEquals("sk-from-file", store.findByAlias("file-ak").getApiKey());
    }

    @Test
    public void upsertRequiresAliasAndVendor() {
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        CredentialOverrideService service = new CredentialOverrideService(store,
                TestFixtures.registry(store), new MemoryPersistence());

        try {
            service.upsert(new LlmCredential());
            fail("缺 alias 必须报错");
        } catch (GatewayException expected) {
            assertEquals(400, expected.getHttpStatus());
        }
        try {
            service.upsert(credential("no-vendor", null, "sk"));
            fail("缺 vendor 必须报错");
        } catch (GatewayException expected) {
            assertEquals(400, expected.getHttpStatus());
        }
    }

    @Test
    public void listDoesNotExposeMutableInternalState() {
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        CredentialOverrideService service = new CredentialOverrideService(store,
                TestFixtures.registry(store), new MemoryPersistence());
        service.upsert(credential("runtime-ak", Vendor.OPENAI, "sk-runtime"));

        List<LlmCredential> list = service.list();
        assertEquals(1, list.size());
        try {
            list.add(credential("x", Vendor.OPENAI, "y"));
            fail("列表必须不可变");
        } catch (UnsupportedOperationException expected) {
            // 预期: 不可变视图
        }
        assertNull(store.findByAlias("x"));
    }
}
