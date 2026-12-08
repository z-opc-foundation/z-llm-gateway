package com.zifang.z.llm.gateway.core.usage;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;

/**
 * 忙闲价窗口 — 左闭右开 {@code [start, end)}，按结算时刻换算到东八区后判定.
 *
 * <p>窗口未配置完整（任一端为 null）或时刻为空时一律按闲时处理 — 忙闲价是"可能多收钱"的
 * 档位，配置不全时宁可少记档位也不能错标忙时。
 */
public final class PeakWindow {

    /** 默认口径：忙时 08:00–22:00（东八区）. */
    public static final PeakWindow DEFAULT = new PeakWindow(LocalTime.of(8, 0), LocalTime.of(22, 0));

    private static final ZoneOffset ZONE = ZoneOffset.ofHours(8);

    private final LocalTime start;
    private final LocalTime end;

    public PeakWindow(LocalTime start, LocalTime end) {
        this.start = start;
        this.end = end;
    }

    /** 时刻是否落在忙时窗口（左闭右开）. */
    public boolean isPeak(Instant instant) {
        if (instant == null || start == null || end == null) {
            return false;
        }
        LocalTime local = instant.atZone(ZONE).toLocalTime();
        return !local.isBefore(start) && local.isBefore(end);
    }

    public LocalTime start() {
        return start;
    }

    public LocalTime end() {
        return end;
    }

    @Override
    public String toString() {
        return "PeakWindow{" + start + "-" + end + "+08:00}";
    }
}
