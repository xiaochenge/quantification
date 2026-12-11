package com.quantification.astock.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.quantification.astock.AstockTestSupport;
import com.quantification.astock.entity.AstockDividend;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 除权期冻结测试（设计 6.4）。
 *
 * <p>为什么这条重要：除权日股价会自动下调约 DPS 的金额（凌霄 5 月除权时除掉 1.00 元 ≈ 6%）。
 * 如果不冻结，分子还是老 DPS、分母已经下调 → 股息率虚高 6% → 假入池，
 * 而这恰好发生在最不该买的时候（刚除权，等于你拿不到那笔分红）。
 */
class AstockDividendServiceTest {

    /** 只测纯计算，不需要真实的 mapper / client。 */
    private final AstockDividendService service =
            new AstockDividendService(null, null, AstockTestSupport.props());

    @Test
    @DisplayName("除权日当天及前后 3 个交易日：冻结")
    void freezesAroundExDate() {
        AstockDividend row = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        row.setExDate(LocalDate.of(2026, 5, 18));   // 周一

        assertThat(service.isInExDateWindow(List.of(row), LocalDate.of(2026, 5, 18))).isTrue();
        assertThat(service.isInExDateWindow(List.of(row), LocalDate.of(2026, 5, 15))).isTrue();  // 前 1 个交易日
        assertThat(service.isInExDateWindow(List.of(row), LocalDate.of(2026, 5, 21))).isTrue();  // 后 3 个交易日
    }

    @Test
    @DisplayName("离除权日超过 3 个交易日：正常判定")
    void unfreezesOutsideWindow() {
        AstockDividend row = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        row.setExDate(LocalDate.of(2026, 5, 18));

        assertThat(service.isInExDateWindow(List.of(row), LocalDate.of(2026, 5, 22))).isFalse();
        assertThat(service.isInExDateWindow(List.of(row), LocalDate.of(2026, 4, 30))).isFalse();
    }

    @Test
    @DisplayName("没有除权日的方案（预案阶段）：不冻结")
    void pendingPlanDoesNotFreeze() {
        AstockDividend row = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        row.setExDate(null);

        assertThat(service.isInExDateWindow(List.of(row), LocalDate.of(2026, 5, 18))).isFalse();
    }

    @Test
    @DisplayName("工作日计数跳过周末（周五 → 周一 = 1 个交易日）")
    void businessDaysSkipWeekend() {
        assertThat(AstockDividendService.businessDaysBetween(
                LocalDate.of(2026, 5, 15), LocalDate.of(2026, 5, 18))).isEqualTo(1);
        assertThat(AstockDividendService.businessDaysBetween(
                LocalDate.of(2026, 5, 18), LocalDate.of(2026, 5, 15))).isEqualTo(-1);
        assertThat(AstockDividendService.businessDaysBetween(
                LocalDate.of(2026, 5, 18), LocalDate.of(2026, 5, 18))).isZero();
    }
}
