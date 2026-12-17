package com.quantification.astock.rule;

import static org.assertj.core.api.Assertions.assertThat;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.AstockTestSupport;
import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.model.AstockRuleCode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 财务准入规则引擎的标定测试（设计第 4、5 章，验收清单 12.2 前两条）。
 *
 * <p>核心断言只有两个，但它们就是整个模块的"标定锚"：
 * <ol>
 *   <li>凌霄泵业 2023-2025 应在池内（准入通过）；</li>
 *   <li>凌霄泵业 2026Q3 应因 <b>D1 毛利率 −6.05pct</b> 出池，而不是因为别的规则。</li>
 * </ol>
 */
class AstockRuleEngineTest {

    /** 凌霄上市日（2017-08-10）。 */
    private static final LocalDate LIST_DATE = LocalDate.of(2017, 8, 10);

    private final AstockRuleEngine engine = new AstockRuleEngine(AstockTestSupport.props());

    @Test
    @DisplayName("凌霄 2025 年报口径：财务准入通过（在池）")
    void lingxiaoPassesWith2025AnnualReport() {
        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.pass())
                .as("凌霄 2023-2025 应稳定在池内，失败规则=%s", admission.failedCode())
                .isTrue();
        assertThat(admission.outcomes()).hasSizeGreaterThan(20);
        assertThat(failedCodes(admission)).isEmpty();
    }

    @Test
    @DisplayName("凌霄 2026Q3：毛利率跌 6.05pct，阈值放宽到 8pct 后应通过（2026-12-11 决策）")
    void lingxiaoPassesAfterGrossMarginThresholdRaisedTo8() {
        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 11, 30),
                AstockTestSupport.lingxiaoPeriods(true), AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(outcome(admission, AstockRuleCode.D1_GROSS_MARGIN_DECLINE).status())
                .as("6.05pct 低于 8pct 阈值，D1 应通过")
                .isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(admission.pass())
                .as("凌霄其余规则全部通过，D1 放宽后应整体通过，失败=%s", admission.failedCode())
                .isTrue();
    }

    @Test
    @DisplayName("毛利率下滑超过 8pct 仍然失效（阈值没被架空）")
    void grossMarginDeclineBeyondThresholdStillFails() {
        List<AstockFinancial> periods = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));
        // 2026Q3 毛利率 29.00 vs 2023 年报 37.91 → 下滑 8.91pct > 8
        periods.stream().filter(p -> p.getReportPeriod().getYear() == 2026)
                .forEach(p -> p.setGrossMargin(AstockTestSupport.pct(29.00)));

        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 11, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.D1_GROSS_MARGIN_DECLINE);
        assertThat(admission.failedDetail()).contains("8.91");
    }

    @Test
    @DisplayName("ST 股一律排除（E1）")
    void stIsRejected() {
        AstockAdmission admission = engine.evaluate("002884", "*ST凌霄", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.E1_ST_STATUS);
    }

    @Test
    @DisplayName("上市不足 5 年排除（E3）")
    void newlyListedIsRejected() {
        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), AstockTestSupport.lingxiaoDividends(),
                LocalDate.of(2023, 1, 1), "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.E3_LISTED_YEARS);
    }

    @Test
    @DisplayName("靠高送转充数（现金占比 50%）排除（A4）")
    void highBonusShareIsRejected() {
        List<AstockDividend> dividends = AstockTestSupport.lingxiaoDividends();
        // 2025 年改成「10 派 10 元 + 10 转 10 股」：现金占比 = 1.0 / (1.0 + 1.0) = 50%
        dividends.removeIf(d -> d.getReportYear() == 2025);
        dividends.add(AstockTestSupport.dividend(2025, 1.00, 10, 1.27));

        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), dividends, LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.A4_CASH_SHARE);
    }

    @Test
    @DisplayName("DPS 单年回落超过 20%（1.00 → 0.70）排除（A2）")
    void dpsCutIsRejected() {
        List<AstockDividend> dividends = AstockTestSupport.lingxiaoDividends();
        dividends.removeIf(d -> d.getReportYear() == 2025);
        dividends.add(AstockTestSupport.dividend(2025, 0.70, 0, 1.27));

        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), dividends, LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.A2_DPS_CHANGE);
    }

    @Test
    @DisplayName("A2 最大回撤：DPS 连续增长（0.5→1.1）不再被误伤")
    void steadyDpsGrowthPassesA2() {
        List<AstockDividend> dividends = new ArrayList<>();
        double[] dps = {0.50, 0.60, 0.80, 0.90, 1.10};
        for (int i = 0; i < dps.length; i++) {
            dividends.add(AstockTestSupport.dividend(2021 + i, dps[i], 0, 1.27));
        }

        AstockAdmission admission = engine.evaluate("600285", "羚锐制药", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), dividends, LocalDate.of(2000, 10, 18), "中药Ⅱ");

        AstockRuleOutcome a2 = outcome(admission, AstockRuleCode.A2_DPS_CHANGE);
        assertThat(a2.status()).as("连续增长没有回撤，不该被扣分").isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(a2.detail()).contains("最大回撤 0").contains("0.5").contains("1.1");
    }

    @Test
    @DisplayName("A2 最大回撤：连续缓慢下降（每年 −20%）仍会被累积回撤拦住")
    void continuousDeclineFailsA2() {
        List<AstockDividend> dividends = new ArrayList<>();
        double[] dps = {1.0000, 0.8000, 0.6400, 0.5120, 0.4096};
        for (int i = 0; i < dps.length; i++) {
            dividends.add(AstockTestSupport.dividend(2021 + i, dps[i], 0, 1.27));
        }

        AstockAdmission admission = engine.evaluate("600285", "羚锐制药", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), dividends, LocalDate.of(2000, 10, 18), "中药Ⅱ");

        AstockRuleOutcome a2 = outcome(admission, AstockRuleCode.A2_DPS_CHANGE);
        assertThat(a2.status()).isEqualTo(AstockRuleOutcome.Status.FAIL);
        assertThat(a2.detail()).contains("最大回撤 59.04").as("1.0000 → 0.4096");
    }

    @Test
    @DisplayName("B3 阈值放宽到 30pct：应收 25.42% − 营收 3.24% = 22.18pct 现在通过")
    void receivablesGapUpTo30PctIsAllowed() {
        List<AstockFinancial> periods = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));
        AstockFinancial latest = periods.stream()
                .filter(p -> p.getReportPeriod().equals(LocalDate.of(2026, 9, 30)))
                .findFirst().orElseThrow();
        latest.setAccountsReceYoy(AstockTestSupport.pct(25.42));
        latest.setRevenueYoy(AstockTestSupport.pct(3.24));

        AstockAdmission admission = engine.evaluate("600285", "羚锐制药", LocalDate.of(2026, 11, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LocalDate.of(2000, 10, 18), "中药Ⅱ");

        AstockRuleOutcome b3 = outcome(admission, AstockRuleCode.B3_RECEIVABLES_GROWTH);
        assertThat(b3.status()).isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(b3.detail()).contains("22.18");
    }

    @Test
    @DisplayName("B3 放宽不是取消：32pct 仍超过 30pct 上限")
    void receivablesGapAbove30PctFails() {
        List<AstockFinancial> periods = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));
        AstockFinancial latest = periods.stream()
                .filter(p -> p.getReportPeriod().equals(LocalDate.of(2026, 9, 30)))
                .findFirst().orElseThrow();
        latest.setAccountsReceYoy(AstockTestSupport.pct(35.0));
        latest.setRevenueYoy(AstockTestSupport.pct(3.0));

        AstockAdmission admission = engine.evaluate("600285", "羚锐制药", LocalDate.of(2026, 11, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LocalDate.of(2000, 10, 18), "中药Ⅱ");

        AstockRuleOutcome b3 = outcome(admission, AstockRuleCode.B3_RECEIVABLES_GROWTH);
        assertThat(b3.status()).isEqualTo(AstockRuleOutcome.Status.FAIL);
        assertThat(b3.detail()).contains("32").contains("30");
    }

    @Test
    @DisplayName("完全没有分红记录：A1 不通过（缺数据=不通过）")
    void missingDividendIsRejected() {
        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), List.of(), LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.A1_DIVIDEND_STREAK);
    }

    @Test
    @DisplayName("净利润同比连续 2 期低于 −15%：D2 失效")
    void twoConsecutiveProfitDropsFail() {
        List<AstockFinancial> periods = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));
        // 2025 年报与 2026Q3 两期同比都低于 −15%；同时把毛利率拉平，隔离出 D2 这一条
        for (AstockFinancial period : periods) {
            int year = period.getReportPeriod().getYear();
            if (year == 2025 || (year == 2026 && period.getReportPeriod().getMonthValue() == 9)) {
                period.setNetProfitYoy(AstockTestSupport.pct(-18));
                period.setGrossMargin(AstockTestSupport.pct(37.00));
            }
        }

        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 11, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.D2_PROFIT_YOY);
    }

    @Test
    @DisplayName("年报不足 5 期：B1 跳过校验（2026-12-11 起缺数据不拦）")
    void b1SkipsWhenAnnualReportsAreInsufficient() {
        List<AstockFinancial> periods = new ArrayList<>();
        for (int year = 2023; year <= 2025; year++) {
            periods.add(AstockTestSupport.annual(year));
        }

        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(outcome(admission, AstockRuleCode.B1_OCF_TO_NP).status())
                .as("数据不足只标未核验，不再判失效")
                .isEqualTo(AstockRuleOutcome.Status.UNCHECKED);
    }

    @Test
    @DisplayName("A3 只校验上限：分红率 33% 不再被拦（删掉 40% 下限）")
    void lowPayoutIsAllowed() {
        List<AstockDividend> dividends = AstockTestSupport.lingxiaoDividends();
        dividends.removeIf(d -> d.getReportYear() == 2025);
        dividends.add(AstockTestSupport.dividend(2025, 1.00, 0, 3.00));

        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), dividends, LIST_DATE, "通用设备");

        assertThat(outcome(admission, AstockRuleCode.A3_PAYOUT_RANGE).status())
                .as("分红率 33.3%% 低于原下限 40%%，现在应通过")
                .isEqualTo(AstockRuleOutcome.Status.PASS);
    }

    @Test
    @DisplayName("C3 按行业分档：银行不校验资产负债率（招行 90.2% 不该被拦）")
    void debtRatioIsSkippedForBanks() {
        List<AstockFinancial> periods = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(false));
        periods.get(periods.size() - 1).setDebtRatio(AstockTestSupport.pct(90.2));

        AstockAdmission admission = engine.evaluate("600036", "招商银行", LocalDate.of(2026, 4, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LIST_DATE, "银行Ⅱ");

        AstockRuleOutcome c3 = outcome(admission, AstockRuleCode.C3_DEBT_RATIO);
        assertThat(c3.status()).isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(c3.detail()).contains("金融行业");
    }

    @Test
    @DisplayName("C3 分行业阈值：地产 75% 通过（上限 80%），通用设备 75% 不通过（上限 50%）")
    void debtRatioLimitDependsOnIndustry() {
        List<AstockFinancial> periods = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(false));
        periods.get(periods.size() - 1).setDebtRatio(AstockTestSupport.pct(75));

        AstockAdmission realEstate = engine.evaluate("000002", "万科A", LocalDate.of(2026, 4, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LIST_DATE, "房地产开发");
        AstockAdmission machinery = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(outcome(realEstate, AstockRuleCode.C3_DEBT_RATIO).status())
                .isEqualTo(AstockRuleOutcome.Status.PASS);
        assertThat(outcome(machinery, AstockRuleCode.C3_DEBT_RATIO).status())
                .isEqualTo(AstockRuleOutcome.Status.FAIL);
    }

    @Test
    @DisplayName("单个指标缺失不拦截：应收账款同比缺失时 B3 标未核验，整体仍可通过")
    void missingMetricIsUncheckedNotFailed() {
        List<AstockFinancial> periods = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));
        periods.stream().filter(p -> p.getReportPeriod().getYear() == 2026)
                .forEach(p -> p.setAccountsReceYoy(null));

        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 11, 30),
                periods, AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(outcome(admission, AstockRuleCode.B3_RECEIVABLES_GROWTH).status())
                .isEqualTo(AstockRuleOutcome.Status.UNCHECKED);
        assertThat(admission.pass()).as("缺一个指标不该把整只股票拦掉").isTrue();
    }

    @Test
    @DisplayName("完全没有财务快照：仍然不通过（缺数据不等于通过）")
    void emptyFinancialsAreRejected() {
        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                List.of(), AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.pass()).isFalse();
        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.E6_DATA_MISSING);
    }

    @Test
    @DisplayName("停发多年（最近两个年度都没派现）：A1 不通过，历史连续 5 年也救不回来")
    void stoppedPayingIsRejected() {
        List<AstockDividend> stopped = new ArrayList<>();
        for (int year = 2018; year <= 2022; year++) {
            stopped.add(AstockTestSupport.dividend(year, 1.00, 0, 1.20));
        }

        AstockAdmission admission = engine.evaluate("000002", "万科A", LocalDate.of(2026, 12, 1),
                AstockTestSupport.lingxiaoPeriods(false), stopped, LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.A1_DIVIDEND_STREAK);
        assertThat(admission.failedDetail()).contains("均未派现");
    }

    @Test
    @DisplayName("E4/E5 标「未核验」但不阻断结论")
    void uncheckedRulesDoNotBlock() {
        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(false), AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.pass()).isTrue();
        assertThat(admission.unchecked())
                .extracting(AstockRuleOutcome::code)
                .contains(AstockRuleCode.E4_PLEDGE_RATIO, AstockRuleCode.E5_INVESTIGATION);
        assertThat(admission.unchecked()).allMatch(o -> o.status() == AstockRuleOutcome.Status.UNCHECKED);
    }

    @Test
    @DisplayName("回测不看未来数据：2025 年报口径不能用 2026Q3 的数据")
    void respectsAsOfDate() {
        // 基准日 2026-04-30 时，2026 三季报还没披露，不该参与判定
        AstockAdmission admission = engine.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 4, 30),
                AstockTestSupport.lingxiaoPeriods(true), AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.pass())
                .as("基准日之前的 2026Q3 数据必须被过滤掉，否则会提前判出池")
                .isTrue();
    }

    @Test
    @DisplayName("阈值可配置：把毛利率下滑上限收紧回 5pct，凌霄 2026Q3 就出池")
    void thresholdsAreConfigurable() {
        AstockRuleEngine strict = new AstockRuleEngine(new AstockProperties(true, false, "11:30", "12:00",
                5.0, 4.7, 30, 7, 300, 3, 400, 15, rulesWithGrossMarginLimit(5)));

        AstockAdmission admission = strict.evaluate("002884", "凌霄泵业", LocalDate.of(2026, 11, 30),
                AstockTestSupport.lingxiaoPeriods(true), AstockTestSupport.lingxiaoDividends(), LIST_DATE, "通用设备");

        assertThat(admission.failedCode()).isEqualTo(AstockRuleCode.D1_GROSS_MARGIN_DECLINE);
    }

    /** 复制默认规则、只改毛利率下滑上限（配置化测试用）。 */
    private static AstockProperties.Rules rulesWithGrossMarginLimit(double limit) {
        AstockProperties.Rules base = AstockTestSupport.rules();
        return new AstockProperties.Rules(base.dividendStreakYears(), base.dpsLookbackYears(),
                base.dpsDropMinPct(), base.dpsDrawdownMaxPct(), base.dpsJumpMaxPct(),
                base.payoutMax(), base.cashShareMin(), base.dividendToFcfMax(), base.payoutChangeMax(),
                base.ocfToNp5yMin(), base.deductedRatioMin(), base.receivablesGapMax(), base.inventoryGapMax(),
                base.goodwillRatioMax(), base.debtToEbitdaMax(), base.debtRatioMax(), base.listedYearsMin(),
                limit, base.grossMarginDeclineYears(), base.profitYoyFail(), base.profitYoyFailPeriods(),
                base.ocfToNpFail(), base.ocfToNpFailPeriods(), base.roeTrendMin(), base.roeTrendYears());
    }

    /** 构造一期三季报（只带 D3 需要的两个字段）。 */
    private static AstockFinancial q3(int year, double deductedYi, double ocfYi) {
        AstockFinancial f = new AstockFinancial();
        f.setStockCode("002884");
        f.setReportPeriod(LocalDate.of(year, 9, 30));
        f.setReportType("三季报");
        f.setDataVersion(1);
        f.setDeductedNetProfit(AstockTestSupport.yi(deductedYi));
        f.setOcf(AstockTestSupport.yi(ocfYi));
        return f;
    }

    /** 取某条规则的结果（断言用）。 */
    private static AstockRuleOutcome outcome(AstockAdmission admission, AstockRuleCode code) {
        return admission.outcomes().stream()
                .filter(o -> o.code() == code)
                .findFirst()
                .orElseThrow();
    }

    /** 取出所有不通过的规则码（断言用）。 */
    private static List<AstockRuleCode> failedCodes(AstockAdmission admission) {
        return admission.outcomes().stream()
                .filter(AstockRuleOutcome::failed)
                .map(AstockRuleOutcome::code)
                .toList();
    }
}
