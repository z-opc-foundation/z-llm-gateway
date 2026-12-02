package com.zifang.z.llm.gateway.config.service;


import com.zifang.z.llm.gateway.api.dto.Vendor;
import com.zifang.z.llm.gateway.config.entity.LlmGatewayPrice;
import com.zifang.z.llm.gateway.config.mapper.LlmGatewayPriceMapper;
import com.zifang.z.llm.gateway.core.usage.PriceRegistry;
import com.zifang.z.llm.gateway.core.usage.ResolvedPrice;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * DB 标价管理面: 调价换版 (旧行废弃保留为调价记录) + 启动装载 + 推送运行时.
 * mapper 用 JDK 代理伪造 (config 模块测试不引 Mockito), 按 QueryWrapper 的参数值做内存过滤.
 */
public class LlmPriceServiceTest {

    /** 内存行存储: selectList 按 wrapper 里的参数值 (String=model_key, Integer=status) 过滤. */
    private static final class FakePriceMapper implements InvocationHandlerAdapter {
        final List<LlmGatewayPrice> store = new ArrayList<>();
        final AtomicLong ids = new AtomicLong(100L);

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            switch (method.getName()) {
                case "insert": {
                    LlmGatewayPrice row = (LlmGatewayPrice) args[0];
                    row.setId(ids.incrementAndGet());
                    store.add(row);
                    return 1;
                }
                case "updateById": {
                    LlmGatewayPrice row = (LlmGatewayPrice) args[0];
                    for (int i = 0; i < store.size(); i++) {
                        if (store.get(i).getId().equals(row.getId())) {
                            store.set(i, row);
                        }
                    }
                    return 1;
                }
                case "selectList": {
                    com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?> w =
                            args.length > 0 && args[0] instanceof com.baomidou.mybatisplus.core.conditions.AbstractWrapper
                                    ? (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) args[0]
                                    : null;
                    String modelKey = null;
                    Integer status = null;
                    if (w != null) {
                        // MP 的参数值在生成 SQL 片段时才物化, 先触发一次.
                        w.getSqlSegment();
                        for (Object v : w.getParamNameValuePairs().values()) {
                            if (v instanceof String) {
                                modelKey = (String) v;
                            } else if (v instanceof Integer) {
                                status = (Integer) v;
                            }
                        }
                    }
                    List<LlmGatewayPrice> out = new ArrayList<>();
                    for (LlmGatewayPrice r : store) {
                        if (modelKey != null && !r.getModelKey().equals(modelKey)) {
                            continue;
                        }
                        if (status != null
                                && (r.getStatus() == null || !status.equals(r.getStatus()))) {
                            continue;
                        }
                        out.add(r);
                    }
                    // 本仓两处查询分别按 id desc (history) 与 model_key asc (listCurrent);
                    // 内存 fake 统一按 id 降序即可同时满足断言.
                    out.sort((a, b) -> Long.compare(b.getId(), a.getId()));
                    return out;
                }
                case "toString":
                    return "fake-price-mapper";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }

    private interface InvocationHandlerAdapter extends java.lang.reflect.InvocationHandler {
    }

    private LlmPriceService service;
    private FakePriceMapper fake;
    private LlmGatewayPriceMapper mapper;
    private PriceRegistry registry;

    @Before
    public void setUp() {
        service = new LlmPriceService();
        fake = new FakePriceMapper();
        mapper = (LlmGatewayPriceMapper) Proxy.newProxyInstance(
                LlmGatewayPriceMapper.class.getClassLoader(),
                new Class<?>[]{LlmGatewayPriceMapper.class}, fake);
        registry = new PriceRegistry();
        inject("priceMapper", mapper);
        inject("priceRegistry", registry);
    }

    private void inject(String fieldName, Object value) {
        try {
            Field f = LlmPriceService.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            f.set(service, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void firstChangePriceInsertsActiveRowAndPushesRuntime() {
        LlmGatewayPrice row = service.changePrice("openai/gpt-4o", 10d, 20d, null, null, "initial");
        assertNotNull(row.getId());
        assertEquals(Integer.valueOf(LlmGatewayPrice.STATUS_ACTIVE), row.getStatus());
        assertEquals(1, fake.store.size());
        // 运行时立即可命中.
        assertEquals(10d, registry.resolve(Vendor.OPENAI, "gpt-4o")
                .effectivePromptPerMillion(), 1e-9);
    }

    @Test
    public void changePriceSupersedesOldVersionAndKeepsHistory() {
        service.changePrice("openai/gpt-4o", 10d, 20d, null, null, "v1");
        Long v1 = fake.store.get(0).getId();
        LlmGatewayPrice v2 = service.changePrice("openai/gpt-4o", 12d, 24d, 50d, 0.9d, "v2 调价");

        // 旧版本被置为已废弃, 保留作调价记录.
        assertEquals(Integer.valueOf(LlmGatewayPrice.STATUS_SUPERSEDED), fake.store.get(0).getStatus());
        assertEquals(v1, fake.store.get(0).getId());
        assertEquals(Integer.valueOf(LlmGatewayPrice.STATUS_ACTIVE), v2.getStatus());
        assertEquals(2, fake.store.size());

        // 生效价清单只有新版本; 历史有两条且新版本在前.
        assertEquals(1, service.listCurrent().size());
        assertEquals(12d, service.listCurrent().get(0).getPromptPerMillion(), 1e-9);
        List<LlmGatewayPrice> history = service.history("openai/gpt-4o");
        assertEquals(2, history.size());
        assertEquals(v2.getId(), history.get(0).getId());

        // 运行时命中新版本 (折扣 0.9: 标价 12 → 有效 10.8).
        ResolvedPrice p = registry.resolve(Vendor.OPENAI, "gpt-4o");
        assertEquals(10.8d, p.effectivePromptPerMillion(), 1e-9);
        assertEquals(v2.getId().longValue(), p.version());
    }

    @Test
    public void changePriceValidatesInput() {
        assertThrows(IllegalArgumentException.class,
                () -> service.changePrice(" ", 1d, 1d, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.changePrice("openai/gpt-4o", -1d, 1d, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.changePrice("openai/gpt-4o", 1d, null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.changePrice("openai/gpt-4o", 1d, 1d, -5d, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.changePrice("openai/gpt-4o", 1d, 1d, null, 1.5d, null));
        assertEquals(0, fake.store.size());
    }

    @Test
    public void loadOnStartupPushesDbPricesIntoRuntime() {
        LlmGatewayPrice seeded = new LlmGatewayPrice();
        seeded.setModelKey("deepseek/deepseek-chat");
        seeded.setPromptPerMillion(1d);
        seeded.setCompletionPerMillion(2d);
        seeded.setStatus(LlmGatewayPrice.STATUS_ACTIVE);
        fake.store.add(seeded);

        PriceRegistry fresh = new PriceRegistry();
        inject("priceRegistry", fresh);
        assertNull(fresh.resolve(Vendor.DEEPSEEK, "deepseek-chat"));

        service.loadOnStartup();
        assertNotNull(fresh.resolve(Vendor.DEEPSEEK, "deepseek-chat"));
    }

    @Test
    public void withoutMapperOrRegistryEverythingDegrades() {
        LlmPriceService bare = new LlmPriceService();
        assertEquals(0, bare.listCurrent().size());
        assertEquals(0, bare.history("openai/gpt-4o").size());
        assertEquals(0, bare.pushCurrentToRuntime());
        assertThrows(IllegalStateException.class, () -> bare.changePrice("openai/gpt-4o", 1d, 1d, null, null, null));

        LlmPriceService mapperOnly = new LlmPriceService();
        inject("priceMapper", mapper);
        assertEquals(0, mapperOnly.pushCurrentToRuntime());
    }
}
