package com.zifang.z.llm.gateway.core.usage;

import org.junit.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 忙闲窗口: 左闭右开 [start, end), 结算时刻换算东八区后判定;
 * 任一端缺失或时刻为空一律按闲时 (忙闲价是"可能多收钱"的档位, 配置不全宁可少记).
 */
public class PeakWindowTest {

    private static Instant at(int hour, int minute) {
        return ZonedDateTime.of(2026, 12, 8, hour, minute, 0, 0, ZoneOffset.ofHours(8)).toInstant();
    }

    @Test
    public void defaultWindowIsEightToTwentyTwo() {
        PeakWindow w = PeakWindow.DEFAULT;
        assertFalse(w.isPeak(at(7, 59)));
        assertTrue(w.isPeak(at(8, 0)));
        assertTrue(w.isPeak(at(12, 30)));
        assertFalse(w.isPeak(at(22, 0)));
        assertFalse(w.isPeak(at(23, 0)));
    }

    @Test
    public void judgementUsesEastEightZoneNotLocalZone() {
        PeakWindow w = PeakWindow.DEFAULT;
        // 09:00+08:00 = 01:00Z — UTC 视角在夜里, 但东八区视角在忙时.
        Instant nineBeijing = ZonedDateTime.of(2026, 12, 8, 9, 0, 0, 0, ZoneOffset.ofHours(8)).toInstant();
        assertTrue(w.isPeak(nineBeijing));
    }

    @Test
    public void incompleteWindowTreatsAsOffPeak() {
        assertFalse(new PeakWindow(null, LocalTime.of(22, 0)).isPeak(Instant.now()));
        assertFalse(new PeakWindow(LocalTime.of(8, 0), null).isPeak(Instant.now()));
        assertFalse(PeakWindow.DEFAULT.isPeak(null));
    }

    @Test
    public void emptyWindowIsNeverPeak() {
        assertFalse(new PeakWindow(LocalTime.of(8, 0), LocalTime.of(8, 0)).isPeak(Instant.now()));
    }

    @Test
    public void fullDayWindowIsAlwaysPeak() {
        PeakWindow w = new PeakWindow(LocalTime.of(0, 0), LocalTime.MAX);
        assertTrue(w.isPeak(at(0, 0)));
        assertTrue(w.isPeak(at(12, 0)));
        assertTrue(w.isPeak(at(23, 59)));
    }
}
