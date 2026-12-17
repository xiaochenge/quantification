package com.quantification.astock.rule;

import static org.assertj.core.api.Assertions.assertThat;

import com.quantification.astock.AstockTestSupport;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.model.AstockRuleCode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * C2 净现金规则（2026-12-17 方案 A）的回归测试。
 *
 * <p>方案 A：最新一期净现金 ≥0 直接通过；最新一期为负时，
 * 只有"去年同期也为负、且最近 4 期平均仍为净现金"才按季节性/铺货放行；
 * 去年同期为正（由正转负）或最近 4 期平均也为负，则判失效。
 *
 * <p>这些用例用合成的资产负债表期数，不碰数据库、不发网络请求。
 */
class AstockNetCashRuleTest {

    private final AstockRuleEngine engine = new AstockRuleEngine(AstockTestSupport.props());

    @Test
    @DisplayName("最新一期净现金为正：直接通过（不再看 2025 年报的负数）")
    void latestPositivePasses() {
        List<AstockFinancial> periods = basePeriods(
                6, 5,  // 2025Q3 +1
                4, 5,  // 2025年报 -1（旧规则会在这里失败）
                6, 5,  // 2026Q1 +1
                6, 5,  // 2026Q2 +1
                10, 5  // 2026Q3 +5
        );

        AstockAdmission admission = evaluate(periods);

        assertThat(outcome(admission).status()).isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(outcome(admission).detail()).contains("2026-09-30").contains("净现金 5.00 亿");
    }

    @Test
    @DisplayName("最新一期为负、去年同期为正：由正转负，判失效（不是季节性）")
    void negativeAfterPositiveLastYearFails() {
        List<AstockFinancial> periods = basePeriods(
                6, 5, // 2025Q3 +1
                6, 5, // 2025Q4 +1
                6, 5, // 2026Q1 +1
                6, 5, // 2026Q2 +1
                4, 5  // 2026Q3 -1
        );

        AstockAdmission admission = evaluate(periods);

        assertThat(outcome(admission).status()).isEqualTo(AstockRuleOutcome.Status.FAIL);
        assertThat(outcome(admission).detail()).contains("由正转负");
    }

    @Test
    @DisplayName("最新一期和去年同期都为负，但最近 4 期平均仍为正：按季节性/铺货通过")
    void seasonalDipWithPositiveAveragePasses() {
        // 2025Q3=-2；近 4 期（2025Q4、2026Q1、2026Q2、2026Q3）分别 +2、+2、+2、-1，平均 +1.25
        List<AstockFinancial> periods = basePeriods(
                3, 5, // 2025Q3 -2
                2, 0, // 2025Q4 +2
                2, 0, // 2026Q1 +2
                2, 0, // 2026Q2 +2
                4, 5  // 2026Q3 -1
        );

        AstockAdmission admission = evaluate(periods);

        assertThat(outcome(admission).status()).isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(outcome(admission).detail()).contains("最近 4 期平均").contains("季节性");
    }

    @Test
    @DisplayName("最新一期、去年同期、最近 4 期平均都为负：按结构性净负债失效")
    void structuralNegativeFails() {
        List<AstockFinancial> periods = basePeriods(
                3, 5, // 2025Q3=-2
                3, 5, // 2025Q4=-2
                3, 5, // 2026Q1=-2
                3, 5, // 2026Q2=-2
                4, 5  // 2026Q3=-1
        );

        AstockAdmission admission = evaluate(periods);

        assertThat(outcome(admission).status()).isEqualTo(AstockRuleOutcome.Status.FAIL);
        assertThat(outcome(admission).detail()).contains("结构性");
    }

    @Test
    @DisplayName("去年同期缺失：用最近 4 期平均判断，平均为正仍可通过")
    void missingSameQuarterFallsBackToAverage() {
        List<AstockFinancial> periods = List.of(
                period(2025, 12, 2, 0), // 2025Q4 +2
                period(2026, 3, 2, 0),  // 2026Q1 +2
                period(2026, 6, 2, 0),  // 2026Q2 +2
                period(2026, 9, 4, 5)   // 2026Q3 -1；没有 2025Q3
        );

        AstockAdmission admission = evaluate(periods);

        assertThat(outcome(admission).status()).isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(outcome(admission).detail()).contains("最近 4 期平均");
    }

    @Test
    @DisplayName("历史期数不足 4 期：退回最近年报，年报为正则通过")
    void insufficientPeriodsFallsBackToAnnual() {
        List<AstockFinancial> periods = List.of(
                period(2025, 12, 6, 5),   // 年报净现金 +1
                period(2026, 9, 4, 5)     // 最新一期净现金 -1
        );

        AstockAdmission admission = evaluate(periods);

        assertThat(outcome(admission).status()).isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(outcome(admission).detail()).contains("历史期数不足").contains("最近年报");
    }

    @Test
    @DisplayName("完全没有货币资金/有息负债数据：UNCHECKED，不拦截")
    void missingDataIsUnchecked() {
        List<AstockFinancial> periods = new ArrayList<>(basePeriods(6, 5, 6, 5, 6, 5, 6, 5, 6, 5));
        periods.forEach(p -> p.setCash(null));

        AstockAdmission admission = evaluate(periods);

        assertThat(outcome(admission).status()).isEqualTo(AstockRuleOutcome.Status.UNCHECKED);
    }

    /**
     * 构造 5 个报告期：2025Q3、2025年报、2026Q1、2026Q2、2026Q3。
     *
     * @param values 依次为 (cashYi, debtYi) × 5
     * @return 财务期列表（按报告期升序）
     */
    private static List<AstockFinancial> basePeriods(double... values) {
        if (values.length != 10) {
            throw new IllegalArgumentException("需要 5 期 × (cash, debt) = 10 个值");
        }
        List<AstockFinancial> periods = new ArrayList<>();
        periods.add(period(2025, 9, values[0], values[1]));
        periods.add(period(2025, 12, values[2], values[3]));
        periods.add(period(2026, 3, values[4], values[5]));
        periods.add(period(2026, 6, values[6], values[7]));
        periods.add(period(2026, 9, values[8], values[9]));
        return periods;
    }

    /** 用凌霄 2025 年报的其余字段做底板，只替换报告期、现金和有息负债。 */
    private static AstockFinancial period(int year, int month, double cashYi, double debtYi) {
        AstockFinancial f = AstockTestSupport.annual(2025);
        f.setReportPeriod(LocalDate.of(year, month, month == 12 ? 31 : 30));
        f.setReportType(switch (month) {
            case 3 -> "一季报";
            case 6 -> "中报";
            case 9 -> "三季报";
            default -> "年报";
        });
        f.setAnnounceDate(f.getReportPeriod().plusMonths(1));
        f.setCash(AstockTestSupport.yi(cashYi));
        f.setInterestBearingDebt(AstockTestSupport.yi(debtYi));
        return f;
    }

    private AstockAdmission evaluate(List<AstockFinancial> periods) {
        return engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 11, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LocalDate.of(2017, 8, 10), "通用设备");
    }

    private static AstockRuleOutcome outcome(AstockAdmission admission) {
        return admission.outcomes().stream()
                .filter(o -> o.code() == AstockRuleCode.C2_NET_CASH)
                .findFirst()
                .orElseThrow();
    }
}
