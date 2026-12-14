package com.quantification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link FundingRateService#firstIndexAtOrBefore} 的停止条件测试。
 *
 * <p>背景（2026-11-08 实测）：增量采集原来"碰到库里已有结算点就停"，
 * 运行中一旦中间断过档，那个洞就永远补不上，只能等某次平仓时顺手补拉。
 * BTC 的 10 天窗口因此只剩 9 个样本（门槛 10）→ 被移出候选 → 11,400 USDT 的仓被平掉。
 * 现在改成"回看固定窗口、INSERT IGNORE"，停止条件只看时间，不看"库里有不有"。
 * 这个纯函数就是那条停止条件。
 */
class FundingHistoryRecheckTest {

    private static final LocalDateTime RECHECK_FROM = LocalDateTime.of(2026, 11, 2, 0, 0);

    @Test
    @DisplayName("整页都还在回看窗口内 → 返回 -1（继续翻页，不会因为『库里有』提前停）")
    void allPointsInsideWindowKeepsPaging() {
        List<LocalDateTime> times = List.of(
                LocalDateTime.of(2026, 11, 8, 16, 0),
                LocalDateTime.of(2026, 11, 8, 8, 0),
                LocalDateTime.of(2026, 11, 8, 0, 0));

        assertEquals(-1, FundingRateService.firstIndexAtOrBefore(times, RECHECK_FROM));
    }

    @Test
    @DisplayName("翻到不晚于回看起点的记录 → 从这一条开始停止插入并结束翻页")
    void stopsAtIndexAtOrBeforeWindow() {
        List<LocalDateTime> times = List.of(
                LocalDateTime.of(2026, 11, 8, 16, 0),
                LocalDateTime.of(2026, 11, 2, 0, 0),     // 正好等于起点 → 包含，停在这里
                LocalDateTime.of(2026, 11, 1, 16, 0));

        assertEquals(1, FundingRateService.firstIndexAtOrBefore(times, RECHECK_FROM));
    }

    @Test
    @DisplayName("页内出现 null 时间 → 跳过，不影响后面的判断")
    void skipsNullTimes() {
        List<LocalDateTime> times = Arrays.asList(
                null,
                LocalDateTime.of(2026, 11, 1, 16, 0));

        assertEquals(1, FundingRateService.firstIndexAtOrBefore(times, RECHECK_FROM));
    }
}
