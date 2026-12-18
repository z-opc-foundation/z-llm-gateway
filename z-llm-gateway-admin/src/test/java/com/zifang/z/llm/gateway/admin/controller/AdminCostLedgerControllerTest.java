package com.zifang.z.llm.gateway.admin.controller;

import com.zifang.z.llm.gateway.api.exception.GatewayException;
import com.zifang.z.llm.gateway.core.properties.GatewayProperties;
import com.zifang.z.llm.gateway.core.usage.UsageCostLedger;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import com.zifang.z.llm.gateway.core.usage.UsageLedgerQuery;
import org.junit.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** /usage/ledger 持久化成本账本端点: 参数解析、委派与无实现降级. */
public class AdminCostLedgerControllerTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static long startOf(String date) {
        return LocalDate.parse(date).atStartOfDay(ZONE).toInstant().toEpochMilli();
    }

    private static AdminController controller(UsageCostLedger ledger) {
        AdminController ctl = new AdminController(null, null, null, null, null,
                new UsageLedger(new GatewayProperties()));
        if (ledger != null) {
            ctl.setUsageCostLedger(ledger);
        }
        return ctl;
    }

    @Test
    public void ledgerDelegatesParsedQueryAndDateBoundsAreInclusive() {
        AtomicReference<UsageLedgerQuery> seen = new AtomicReference<>();
        UsageCostLedger ledger = q -> {
            seen.set(q);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("currency", "USD");
            out.put("totals", Map.of("requests", 2L));
            return out;
        };
        AdminController ctl = controller(ledger);

        Map<String, Object> out = ctl.usageLedger("2026-12-17", "2026-12-18", "model",
                "t1", "k1", "openai/gpt-4o", "success", "openai", "chat");

        assertEquals(2L, ((Map<?, ?>) out.get("totals")).get("requests"));
        UsageLedgerQuery q = seen.get();
        assertNotNull(q);
        assertEquals(Long.valueOf(startOf("2026-12-17")), q.getFromMs());
        // 日期型 to 取次日 00:00，使 12-18 当天包含在 [from, to) 内.
        assertEquals(Long.valueOf(startOf("2026-12-19")), q.getToMs());
        assertEquals("model", q.getGroupBy());
        assertEquals("t1", q.getTenantCode());
        assertEquals("k1", q.getApiKeyId());
        assertEquals("openai/gpt-4o", q.getModel());
        assertEquals("success", q.getStatus());
        assertEquals("openai", q.getVendor());
        assertEquals("chat", q.getProtocol());
    }

    @Test
    public void ledgerAcceptsEpochMillisAndIsoTimestamp() {
        AtomicReference<UsageLedgerQuery> seen = new AtomicReference<>();
        AdminController ctl = controller(q -> {
            seen.set(q);
            return new LinkedHashMap<>();
        });
        ctl.usageLedger("1700000000000", "2026-12-18T10:00:00+08:00", "day",
                null, null, null, null, null, null);
        UsageLedgerQuery q = seen.get();
        assertEquals(Long.valueOf(1700000000000L), q.getFromMs());
        assertEquals(Long.valueOf(startOf("2026-12-18") + 10 * 3600_000L), q.getToMs());
    }

    @Test
    public void ledgerDegradesWhenCostLedgerNotWired() {
        AdminController ctl = controller(null);
        Map<String, Object> out = ctl.usageLedger();
        assertEquals("USD", out.get("currency"));
        assertEquals(0, out.get("recordCount"));
        assertTrue(out.containsKey("note"));
        assertTrue(((Map<?, ?>) out.get("totals")).isEmpty());
    }

    @Test
    public void ledgerRejectsInvalidBoundsAndBadRange() {
        AdminController ctl = controller(q -> new LinkedHashMap<>());
        assertThrows(GatewayException.class,
                () -> ctl.usageLedger("not-a-date", null, null, null, null, null, null, null, null));
        GatewayException ex = assertThrows(GatewayException.class,
                () -> ctl.usageLedger("2026-12-18", "2026-12-17", null,
                        null, null, null, null, null, null));
        assertEquals(400, ex.getHttpStatus());
    }
}
