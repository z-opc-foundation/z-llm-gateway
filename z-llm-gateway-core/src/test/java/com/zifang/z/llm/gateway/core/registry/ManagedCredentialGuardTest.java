package com.zifang.z.llm.gateway.core.registry;

import com.zifang.z.llm.gateway.api.dto.LlmCredential;
import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.support.TestFixtures;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 受管凭据推送的防呆闸: "从有变全空" 的推送几乎总是配错库/查询失败造成的,
 * 必须拒绝并保持旧快照继续服务; LlmManagedRuntime 拒绝时不得触发 registry rebuild.
 */
public class ManagedCredentialGuardTest {

    private static LlmCredential managed(String alias) {
        LlmCredential c = new LlmCredential();
        c.setVendor(Vendor.OPENAI);
        c.setAlias(alias);
        c.setApiKey("sk-managed-" + alias);
        c.setPriority(5);
        c.setStatus("active");
        return c;
    }

    @Test
    public void emptyPushOverNonEmptyManagedSetIsRejected() {
        GatewayProperties props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "ak-a", 1));
        LlmCredentialStore store = TestFixtures.store(props);

        assertTrue(store.applyManaged(Collections.singletonList(managed("managed-a"))));
        assertNotNull(store.findByAlias("managed-a"));

        assertFalse("从有变全空必须被防呆闸拒绝", store.applyManaged(Collections.emptyList()));
        // 旧快照继续服务: 受管凭据仍在.
        assertNotNull(store.findByAlias("managed-a"));
        assertNotNull(store.findByAlias("ak-a"));
        assertEquals(2, store.size());
    }

    @Test
    public void emptyPushOnEmptyManagedSetIsAccepted() {
        GatewayProperties props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "ak-a", 1));
        LlmCredentialStore store = TestFixtures.store(props);

        assertTrue("本来就是空集, 推空集是合法幂等操作",
                store.applyManaged(Collections.emptyList()));
        assertEquals(1, store.size());
    }

    @Test
    public void nullPushBehavesLikeEmpty() {
        GatewayProperties props = TestFixtures.properties();
        LlmCredentialStore store = TestFixtures.store(props);
        assertTrue(store.applyManaged(null));
        assertEquals(0, store.size());
    }

    @Test
    public void runtimeSkipsRebuildWhenGuardRejects() {
        GatewayProperties props = TestFixtures.properties(
                TestFixtures.credential(Vendor.OPENAI, "ak-a", 1));
        LlmCredentialStore store = TestFixtures.store(props);

        final AtomicInteger rebuilds = new AtomicInteger();
        LlmProviderRegistry registry = new LlmProviderRegistry(store) {
            @Override
            public synchronized void rebuild() {
                rebuilds.incrementAndGet();
                super.rebuild();
            }
        };
        LlmManagedRuntime runtime = new LlmManagedRuntime(store, registry);

        assertTrue(runtime.applyManaged(Collections.singletonList(managed("managed-a"))));
        int afterFirstPush = rebuilds.get();
        assertTrue("成功推送必须触发 rebuild", afterFirstPush > 0);

        assertFalse(runtime.applyManaged(Collections.emptyList()));
        assertEquals("被防呆闸拒绝时不得重建注册表", afterFirstPush, rebuilds.get());
        // 两边状态保持一致: 旧快照仍然可路由.
        List<LlmCredential> creds = store.findByVendor(Vendor.OPENAI);
        assertEquals(2, creds.size());
    }
}
