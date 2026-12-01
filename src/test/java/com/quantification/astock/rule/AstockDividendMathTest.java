package com.quantification.astock.rule;

import static org.assertj.core.api.Assertions.assertThat;

import com.quantification.astock.AstockTestSupport;
import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.rule.AstockDividendMath.YearDividend;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 分红口径的单元测试（设计 2.1、10.1）。
 *
 * <p>这些边界是最容易写错的地方：中期+年度要累加、送转不算 DPS、亏损年份不算连续分红、
 * LF 口径只认"已实施"。
 */
class AstockDividendMathTest {

    @Test
    @DisplayName("中期 + 年度分红按会计年度累加（DPS 1.00 + 0.20 = 1.20）")
    void mergesInterimAndAnnual() {
        AstockDividend annual = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        AstockDividend interim = AstockTestSupport.dividend(2025, 0.20, 0, 1.27);
        interim.setReportPeriod(LocalDate.of(2025, 6, 30));
        interim.setPlanType("INTERIM");

        Map<Integer, YearDividend> byYear = AstockDividendMath.byYear(List.of(annual, interim));

        assertThat(byYear.get(2025).dps()).isEqualByComparingTo(new BigDecimal("1.20"));
        assertThat(byYear.get(2025).implemented()).isTrue();
    }

    @Test
    @DisplayName("送转不计入 DPS，但会压低现金分红占比（10 派 2 元转 10 股 → 16.67%）")
    void bonusSharesDoNotCountAsCash() {
        AstockDividend row = AstockTestSupport.dividend(2025, 0.20, 10, 1.27);

        YearDividend year = AstockDividendMath.byYear(List.of(row)).get(2025);

        assertThat(year.dps()).isEqualByComparingTo("0.20");
        assertThat(year.bonusPer10()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(year.cashSharePct()).isEqualByComparingTo("16.67");
    }

    @Test
    @DisplayName("纯现金分红：现金占比 100%，分红率 = DPS / EPS")
    void pureCashDividend() {
        AstockDividend row = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);

        YearDividend year = AstockDividendMath.byYear(List.of(row)).get(2025);

        assertThat(year.cashSharePct()).isEqualByComparingTo(new BigDecimal("100.00"));
        // 1.00 / 1.27 ≈ 78.74%（文档写 78.6%，差异来自 EPS 四舍五入）
        assertThat(year.payoutPct()).isEqualByComparingTo(new BigDecimal("78.74"));
    }

    @Test
    @DisplayName("LF 口径只认已实施的年报方案：预案年度的 DPS 不能用来算股息率")
    void latestFullYearIgnoresPendingPlan() {
        AstockDividend implemented = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        AstockDividend pending = AstockTestSupport.dividend(2026, 0.70, 0, 1.10);
        pending.setPlanStatus("董事会预案");
        pending.setImplementedAt(null);
        pending.setExDate(null);

        Map<Integer, YearDividend> byYear = AstockDividendMath.byYear(List.of(implemented, pending));

        assertThat(AstockDividendMath.latestFullYear(byYear, LocalDate.of(2027, 1, 15), 15))
                .get()
                .satisfies(year -> assertThat(year.dps()).isEqualByComparingTo("1.00"));
    }

    @Test
    @DisplayName("停发多年的旧分红不算当前股息率（万科/振东制药踩过的坑）")
    void staleDividendIsExcluded() {
        // 2021 年度方案（10 派 27 元），2022-05 除权，之后不再派现
        AstockDividend old = AstockTestSupport.dividend(2021, 2.70, 0, 0.50);
        old.setExDate(LocalDate.of(2022, 5, 9));
        old.setImplementedAt(LocalDateTime.of(2022, 5, 9, 0, 0));

        Map<Integer, YearDividend> byYear = AstockDividendMath.byYear(List.of(old));

        // 2026-12 再看：距除权 4 年多，早就超出 15 个月窗口 → 视为当前不派现
        assertThat(AstockDividendMath.latestFullYear(byYear, LocalDate.of(2026, 12, 1), 15)).isEmpty();
    }

    @Test
    @DisplayName("正常公司：新一年度分红实施后，旧年度自然被替换")
    void freshYearReplacesOldOne() {
        AstockDividend y2024 = AstockTestSupport.dividend(2024, 1.00, 0, 1.24);
        y2024.setExDate(LocalDate.of(2025, 5, 19));
        y2024.setImplementedAt(LocalDateTime.of(2025, 5, 19, 0, 0));
        AstockDividend y2025 = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        y2025.setExDate(LocalDate.of(2026, 5, 18));
        y2025.setImplementedAt(LocalDateTime.of(2026, 5, 18, 0, 0));

        Map<Integer, YearDividend> byYear = AstockDividendMath.byYear(List.of(y2024, y2025));

        assertThat(AstockDividendMath.latestFullYear(byYear, LocalDate.of(2026, 12, 1), 15))
                .get()
                .satisfies(year -> assertThat(year.year()).isEqualTo(2025));
    }

    @Test
    @DisplayName("连续现金分红年数：遇到断档就停（2021、2023-2025 → 3 年）")
    void consecutiveYearsStopAtGap() {
        List<AstockDividend> rows = List.of(
                AstockTestSupport.dividend(2021, 1.00, 0, 1.20),
                AstockTestSupport.dividend(2023, 1.00, 0, 1.20),
                AstockTestSupport.dividend(2024, 1.00, 0, 1.20),
                AstockTestSupport.dividend(2025, 1.00, 0, 1.20));

        int years = AstockDividendMath.consecutiveCashYears(AstockDividendMath.byYear(rows), 2026, Set.of());

        assertThat(years).isEqualTo(3);
    }

    @Test
    @DisplayName("亏损年份仍分红：不计入连续年数（设计 10.1 建议排除）")
    void lossYearBreaksStreak() {
        List<AstockDividend> rows = List.of(
                AstockTestSupport.dividend(2023, 1.00, 0, 1.20),
                AstockTestSupport.dividend(2024, 0.10, 0, -0.50),
                AstockTestSupport.dividend(2025, 1.00, 0, 1.20));

        int years = AstockDividendMath.consecutiveCashYears(AstockDividendMath.byYear(rows), 2026, Set.of(2024));

        assertThat(years).isEqualTo(1);   // 只有 2025 算连续
    }

    @Test
    @DisplayName("近 3 年 DPS 变化：1.00 → 0.90 是 −10%")
    void dpsChange() {
        List<AstockDividend> rows = List.of(
                AstockTestSupport.dividend(2023, 1.00, 0, 1.20),
                AstockTestSupport.dividend(2024, 1.00, 0, 1.20),
                AstockTestSupport.dividend(2025, 0.90, 0, 1.20));

        assertThat(AstockDividendMath.dpsChangePct(AstockDividendMath.byYear(rows), 2026, 3))
                .get()
                .satisfies(change -> assertThat(change).isEqualByComparingTo(new BigDecimal("-10.00")));
    }

    @Test
    @DisplayName("分红下调：已实施的 1.00 → 0.60 会被识别出来")
    void detectsDowngrade() {
        AstockDividend implemented = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        AstockDividend cut = AstockTestSupport.dividend(2026, 0.60, 0, 1.10);

        String detail = AstockDividendMath.downgradeDetail(
                        AstockDividendMath.byYear(List.of(implemented, cut)), new BigDecimal("1.00"), 2026)
                .orElseThrow();

        assertThat(detail).contains("下调").contains("0.6");
    }

    @Test
    @DisplayName("只有中期分红（0.30 元）不当作下调：还在年内，看不出全年是否减少")
    void interimOnlyIsNotADowngrade() {
        AstockDividend implemented = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        AstockDividend interim = AstockTestSupport.dividend(2026, 0.30, 0, 1.10);
        interim.setReportPeriod(LocalDate.of(2026, 6, 30));
        interim.setPlanType("INTERIM");

        assertThat(AstockDividendMath.downgradeDetail(
                AstockDividendMath.byYear(List.of(implemented, interim)), new BigDecimal("1.00"), 2026))
                .isEmpty();
    }

    @Test
    @DisplayName("分红改为送转：现金 0 元、10 送 10 股 → 视为最严重的一类变化")
    void detectsBonusOnlyPlan() {
        AstockDividend implemented = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        AstockDividend bonusOnly = AstockTestSupport.dividend(2026, 0, 10, 1.10);
        bonusOnly.setPlanStatus("董事会预案");
        bonusOnly.setImplementedAt(null);
        bonusOnly.setExDate(null);

        String detail = AstockDividendMath.downgradeDetail(
                        AstockDividendMath.byYear(List.of(implemented, bonusOnly)), new BigDecimal("1.00"), 2026)
                .orElseThrow();

        assertThat(detail).contains("取消").contains("0 元");
    }

    @Test
    @DisplayName("分红没变：不报下调")
    void noDowngradeWhenStable() {
        AstockDividend implemented = AstockTestSupport.dividend(2025, 1.00, 0, 1.27);
        AstockDividend stable = AstockTestSupport.dividend(2026, 1.00, 0, 1.10);
        stable.setImplementedAt(LocalDateTime.of(2027, 5, 18, 0, 0));

        assertThat(AstockDividendMath.downgradeDetail(
                AstockDividendMath.byYear(List.of(implemented, stable)), new BigDecimal("1.00"), 2026))
                .isEmpty();
    }
}
