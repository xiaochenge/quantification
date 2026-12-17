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

    // ------------------------------------------------------------------
    // 前瞻口径（2026-12-11 v0.3）：当年预测 DPS + 5 年稳定性
    // ------------------------------------------------------------------

    @Test
    @DisplayName("预测 DPS：2025 中期 0.3 + 年终 0.5 = 0.8；2026 中期已公告 0.3、年终未公告 → 仍 0.8")
    void forecastCarriesMissingComponentFromLastYear() {
        List<AstockDividend> rows = List.of(
                plan(2025, 6, "0.30", "实施分配"),
                plan(2025, 12, "0.50", "实施分配"),
                plan(2026, 6, "0.30", "董事会决议通过"));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        assertThat(AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15).orElseThrow())
                .as("年终未公告 → 沿用 2025 的年终 0.5")
                .isEqualByComparingTo("0.80");
    }

    @Test
    @DisplayName("预测 DPS：2026 什么都没公告 → 沿用 2025 全年 0.8")
    void forecastFallsBackToLastFullYear() {
        List<AstockDividend> rows = List.of(
                plan(2025, 6, "0.30", "实施分配"),
                plan(2025, 12, "0.50", "实施分配"));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        assertThat(AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15).orElseThrow()).isEqualByComparingTo("0.80");
    }

    @Test
    @DisplayName("预测 DPS：2026 中期提高到 0.4，年终未公告 → 0.4 + 0.5 = 0.9")
    void forecastUsesAnnouncedComponentEvenIfNotImplemented() {
        List<AstockDividend> rows = List.of(
                plan(2025, 6, "0.30", "实施分配"),
                plan(2025, 12, "0.50", "实施分配"),
                plan(2026, 6, "0.40", "股东大会通过"));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        assertThat(AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15).orElseThrow())
                .as("公告即算，不看是否实施")
                .isEqualByComparingTo("0.90");
    }

    @Test
    @DisplayName("预测 DPS：金额为 0 的「预披露」占位行视为未公告，不能把中期当 0")
    void placeholderRowIsNotAnnouncement() {
        List<AstockDividend> rows = List.of(
                plan(2025, 12, "0.50", "实施分配"),
                plan(2026, 6, "0", "预披露"));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        assertThat(AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15).orElseThrow())
                .as("2026 中期是占位行 → 视为未公告 → 沿用 2025（中期 0 + 年终 0.5）")
                .isEqualByComparingTo("0.50");
    }

    @Test
    @DisplayName("稳定性：0.5/0.52/0.53/0.5/0.55 这种小幅回落可以通过")
    void smallFluctuationIsStable() {
        List<AstockDividend> rows = List.of(
                plan(2021, 12, "0.50", "实施分配"),
                plan(2022, 12, "0.52", "实施分配"),
                plan(2023, 12, "0.53", "实施分配"),
                plan(2024, 12, "0.50", "实施分配"),
                plan(2025, 12, "0.55", "实施分配"));

        AstockDividendMath.Stability stability = AstockDividendMath
                .stability(AstockDividendMath.plansByYear(rows), 2025, 5).orElseThrow();

        assertThat(stability.worstDropPct()).as("最差一年 0.50/0.53=94.34%").isGreaterThanOrEqualTo(new BigDecimal("80"));
        assertThat(stability.maxDrawdownPct()).as("最大回撤 (0.53-0.50)/0.53=5.66%")
                .isEqualByComparingTo(new BigDecimal("5.66"));
        assertThat(stability.jumpSuspicious()).isFalse();
    }

    @Test
    @DisplayName("稳定性：忽高忽低（1.0 → 2.0 → 1.0）因最大回撤 50% 判不稳定")
    void volatileDpsIsUnstable() {
        List<AstockDividend> rows = List.of(
                plan(2023, 12, "1.00", "实施分配"),
                plan(2024, 12, "2.00", "实施分配"),
                plan(2025, 12, "1.00", "实施分配"));

        AstockDividendMath.Stability stability = AstockDividendMath
                .stability(AstockDividendMath.plansByYear(rows), 2025, 3).orElseThrow();

        assertThat(stability.maxDrawdownPct()).as("从 2.00 回落到 1.00 = 50%")
                .isGreaterThan(new BigDecimal("40"));
    }

    @Test
    @DisplayName("稳定性：DPS 连续增长（0.5→0.6→0.8→0.9→1.1）不再因波动范围被误伤")
    void steadyDpsGrowthIsStable() {
        List<AstockDividend> rows = List.of(
                plan(2021, 12, "0.50", "实施分配"),
                plan(2022, 12, "0.60", "实施分配"),
                plan(2023, 12, "0.80", "实施分配"),
                plan(2024, 12, "0.90", "实施分配"),
                plan(2025, 12, "1.10", "实施分配"));

        AstockDividendMath.Stability stability = AstockDividendMath
                .stability(AstockDividendMath.plansByYear(rows), 2025, 5).orElseThrow();

        assertThat(stability.maxDrawdownPct()).as("逐年增长，最大回撤应为 0")
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(stability.worstDropPct()).as("单年最低也有 90.91%/80%+，不该触发单年回落")
                .isGreaterThanOrEqualTo(new BigDecimal("80"));
    }

    @Test
    @DisplayName("稳定性：连续缓慢下跌（每年 −20%，单年未破 80%）仍会因最大回撤 59% 被判不稳定")
    void slowContinuousDeclineIsUnstable() {
        List<AstockDividend> rows = List.of(
                plan(2021, 12, "1.0000", "实施分配"),
                plan(2022, 12, "0.8000", "实施分配"),
                plan(2023, 12, "0.6400", "实施分配"),
                plan(2024, 12, "0.5120", "实施分配"),
                plan(2025, 12, "0.4096", "实施分配"));

        AstockDividendMath.Stability stability = AstockDividendMath
                .stability(AstockDividendMath.plansByYear(rows), 2025, 5).orElseThrow();

        assertThat(stability.worstDropPct()).as("每年恰好 80%（不低于 80%）").isEqualByComparingTo(new BigDecimal("80.00"));
        assertThat(stability.maxDrawdownPct()).as("1.0000 → 0.4096 最大回撤 59.04%")
                .isGreaterThan(new BigDecimal("40"));
    }

    @Test
    @DisplayName("稳定性：中间缺一年就返回空（不许跳着年比）")
    void gapYearYieldsEmpty() {
        List<AstockDividend> rows = List.of(
                plan(2022, 12, "1.00", "实施分配"),
                plan(2024, 12, "1.00", "实施分配"),
                plan(2025, 12, "1.00", "实施分配"));

        assertThat(AstockDividendMath.stability(AstockDividendMath.plansByYear(rows), 2025, 4)).isEmpty();
    }

    /** 构造一条分红方案（指定报告期月份、DPS、进度）。 */
    private static AstockDividend plan(int year, int month, String dps, String status) {
        AstockDividend row = AstockTestSupport.dividend(year, 0, 0, 1.27);
        row.setReportPeriod(LocalDate.of(year, month, month == 12 ? 31 : 30));
        row.setPlanNoticeDate(LocalDate.of(year, month, 28));
        row.setDpsCash(new BigDecimal(dps));
        row.setPlanStatus(status);
        row.setImplementedAt("实施分配".equals(status) ? LocalDateTime.of(year + 1, 5, 18, 0, 0) : null);
        return row;
    }

    @Test
    @DisplayName("新鲜度闸门：停发多年的公司不能拿 2022 年的老 DPS 算出假高股息")
    void staleDividendYieldsNoForecast() {
        List<AstockDividend> rows = List.of(
                plan(2022, 12, "2.80", "实施分配"));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        assertThat(AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15))
                .as("2022 年就停发，2026 年不该有当期股息率")
                .isEmpty();
    }

    @Test
    @DisplayName("新鲜度闸门：正常按年分红的公司不受影响")
    void freshDividendStillForecasts() {
        List<AstockDividend> rows = List.of(
                plan(2025, 12, "1.00", "实施分配"));
        rows.get(0).setExDate(LocalDate.of(2026, 5, 18));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        assertThat(AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15))
                .isPresent();
    }

    @Test
    @DisplayName("首次新增中期分红：不能把去年年度整笔再加一遍（瑞丰银行 0.10 + 0.21 ≠ 0.31）")
    void firstInterimDoesNotDoubleCount() {
        List<AstockDividend> rows = List.of(
                plan(2025, 12, "0.21", "实施分配"),
                plan(2026, 6, "0.10", "实施分配"));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        BigDecimal dps = AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15).orElseThrow();

        assertThat(dps)
                .as("去年只有年度 0.21，今年新增中期 0.10 → 总额按去年水平 0.21 估，不能算成 0.31")
                .isEqualByComparingTo("0.21");
    }

    @Test
    @DisplayName("长期一年两次的公司：中期按公告值、年度沿用去年（神华口径不受影响）")
    void regularTwoPaymentsStillCarryComponentwise() {
        List<AstockDividend> rows = List.of(
                plan(2025, 6, "0.98", "实施分配"),
                plan(2025, 12, "1.03", "实施分配"),
                plan(2026, 6, "0.98", "实施分配"));
        Map<Integer, AstockDividendMath.YearPlan> plans = AstockDividendMath.plansByYear(rows);

        assertThat(AstockDividendMath.forecastDps(plans, LocalDate.of(2026, 12, 11), 15).orElseThrow())
                .isEqualByComparingTo("2.01");
    }
}
