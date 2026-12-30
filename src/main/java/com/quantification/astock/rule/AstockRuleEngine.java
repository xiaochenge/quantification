package com.quantification.astock.rule;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.rule.AstockDividendMath.Stability;
import com.quantification.astock.rule.AstockDividendMath.YearDividend;
import com.quantification.astock.rule.AstockDividendMath.YearPlan;
import com.quantification.astock.model.AstockRuleCode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 财务准入规则引擎（设计第 4 章 A~E 组，以凌霄泵业标定）。
 *
 * <p><b>语义</b>：输出「通过 / 不通过 + 原因」，不是"可以买"。本模块只负责排除。
 *
 * <p><b>标定锚</b>：凌霄泵业 002884 —— 按这套规则 2023-2025 应稳定在池内；
 * 2026 三季报毛利率累计下滑 6.05pct，D1 阈值 2026-12-11 放宽到 8pct 后仍通过；
 * 毛利率跌破 −8pct 时会被 D1 拦截。这正是规则该做的事：好公司在明显变差时先被踢出去，
 * 等它恢复再重新进池。
 *
 * <p><b>单个指标缺失 → 标记 UNCHECKED、跳过校验，不拦截</b>（2026-12-11 起，按用户要求）。
 * 原因：银行没有应收账款/存货/商誉/有息负债/毛利率，把"不适用"当"不合格"会系统性误杀。
 * 但<b>整只股票没有任何财务快照 → 仍然不通过</b>（E6），缺数据不等于通过。
 * E4（质押比例）、E5（立案调查）一直是 UNCHECKED：v1 没有可靠的免费批量数据源。
 *
 * <p>本类是纯函数式的：不碰数据库、不发请求，所有输入由调用方给全，方便单测。
 */
@Component
public class AstockRuleEngine {

    /** 阈值（来自 application.yml 的 astock.rules）。 */
    private final AstockProperties.Rules rules;

    /**
     * @param properties 模块参数
     */
    public AstockRuleEngine(AstockProperties properties) {
        this.rules = properties.rules();
    }

    /**
     * 评估一只股票的财务准入。
     *
     * @param stockCode  6 位代码
     * @param stockName  股票简称（用来识别 ST 前缀）
     * @param asOf       评估基准日（回测时传历史日期，只使用该日之前已公告的数据）
     * @param periods    该股票的全部财务快照（任意顺序，内部会排序过滤）
     * @param dividends  该股票的全部分红记录
     * @param listDate   上市日期（可为空，空则 E3 判数据缺失）
     * @return 准入结论 + 每条规则的明细
     */
    public AstockAdmission evaluate(String stockCode, String stockName, LocalDate asOf,
                                    List<AstockFinancial> periods, List<AstockDividend> dividends,
                                    LocalDate listDate, String industry) {
        // 只使用基准日之前（含当天）已公告的数据：回测 2025 年报时不能提前用到 2026 三季报。
        // 同一报告期可能有多个版本（财报更正），只取版本号最大的那条，否则会拿旧数判新账。
        List<AstockFinancial> usable = periods.stream()
                .filter(p -> p.getReportPeriod() != null && !p.getReportPeriod().isAfter(asOf))
                .sorted(Comparator.comparing(AstockFinancial::getReportPeriod).reversed()
                        .thenComparing(p -> p.getDataVersion() == null ? 0 : p.getDataVersion(), Comparator.reverseOrder()))
                .collect(java.util.stream.Collectors.collectingAndThen(
                        java.util.stream.Collectors.toMap(AstockFinancial::getReportPeriod, p -> p,
                                (first, second) -> first, java.util.LinkedHashMap::new),
                        list -> new ArrayList<>(list.values())));

        List<AstockRuleOutcome> outcomes = new ArrayList<>();
        // 护栏：一份财务快照都没有 = 压根没评估过，不能因为"每条规则都缺数据"就放行。
        // （单条指标缺失按你的要求跳过校验，但整只股票没数据是另一回事。）
        if (usable.isEmpty()) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.E6_DATA_MISSING,
                    "库里没有任何财务快照，无法评估（缺数据不等于通过）"));
            return AstockAdmission.of(outcomes);
        }
        List<AstockFinancial> annuals = usable.stream()
                .filter(AstockFinancial::isAnnual)
                .sorted(Comparator.comparing(AstockFinancial::getReportPeriod).reversed())
                .toList();
        AstockFinancial latest = usable.isEmpty() ? null : usable.get(0);
        AstockFinancial latestAnnual = annuals.isEmpty() ? null : annuals.get(0);

        Map<Integer, YearDividend> byYear = AstockDividendMath.byYear(dividends);
        int asOfYear = asOf.getYear();
        Set<Integer> lossYears = new HashSet<>();
        for (AstockFinancial annual : annuals) {
            if (annual.getNetProfit() != null && annual.getNetProfit().signum() <= 0) {
                lossYears.add(annual.getReportPeriod().getYear());
            }
        }

        // ---------------- A 分红 ----------------
        // 上市不足 5 年时按实际完整年度数放宽（E3 只要求 ≥4 年），
        // 否则"上市 4 年"的公司在 A1/A2 上永远过不了，等于把 E3 的放宽架空。
        long listedYears = listDate == null ? 0 : ChronoUnit.YEARS.between(listDate, asOf);
        int requiredYears = (int) Math.min(rules.dividendStreakYears(), Math.max(4, listedYears));
        int requiredDpsYears = (int) Math.min(rules.dpsLookbackYears(), Math.max(4, listedYears));
        Map<Integer, YearPlan> plans = AstockDividendMath.plansByYear(dividends);

        // A1 连续现金分红年数：除了"连续够长"，还要求最近两个年度真的派过现 ——
        // 否则一家 2022 年就停发的公司，会把 2018-2022 连续 5 年当成"通过"，
        // 再配上几年前的 DPS 算出的假高股息，就会变成假入池（实测踩过：振东制药/万科）。
        int streak = AstockDividendMath.consecutiveCashYears(byYear, asOfYear, lossYears);
        boolean paidRecently = byYear.entrySet().stream()
                .anyMatch(e -> e.getKey() >= asOfYear - 2 && e.getValue().implemented()
                        && e.getValue().dps().signum() > 0);
        if (!paidRecently) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.A1_DIVIDEND_STREAK,
                    "最近两个年度（" + (asOfYear - 2) + "~" + asOfYear + "）均未派现，视为已停止分红"));
        } else {
            outcomes.add(streak >= requiredYears
                    ? AstockRuleOutcome.pass(AstockRuleCode.A1_DIVIDEND_STREAK,
                            streak + " 年连续现金分红（阈值 ≥" + requiredYears + "）")
                    : AstockRuleOutcome.fail(AstockRuleCode.A1_DIVIDEND_STREAK,
                            "连续现金分红仅 " + streak + " 年（阈值 ≥" + requiredYears + "）"));
        }

        // A2 分红稳定性：倒查 N 年。2026-12-17 起，旧的"窗口极差"换成"最大回撤"：
        //   - 单年回落超过 20% 仍然直接失效（原有底线）；
        //   - 从任一前期高点的最大跌幅超过阈值才失效；稳定增长的回撤为 0，不再被误伤；
        //   - 单年暴涨 >200% 只提示，不拦截。
        AstockDividendMath.stability(plans, asOfYear - 1, requiredDpsYears)
                .ifPresentOrElse(stability -> {
                    String sequence = dpsSequence(stability);
                    if (stability.worstDropPct().compareTo(BigDecimal.valueOf(rules.dpsDropMinPct())) < 0) {
                        outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.A2_DPS_CHANGE,
                                "DPS 单年回落过大（最低降到上年的 " + stability.worstDropPct().toPlainString()
                                        + "%，阈值 ≥" + rules.dpsDropMinPct() + "%）：" + sequence));
                    } else if (stability.maxDrawdownPct()
                            .compareTo(BigDecimal.valueOf(rules.dpsDrawdownMaxPct())) > 0) {
                        outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.A2_DPS_CHANGE,
                                "DPS 最大回撤 " + stability.maxDrawdownPct().toPlainString()
                                        + "% > " + rules.dpsDrawdownMaxPct() + "%：" + sequence));
                    } else {
                        outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.A2_DPS_CHANGE,
                                "近 " + stability.years() + " 年 DPS 稳定（最大回撤 "
                                        + stability.maxDrawdownPct().toPlainString() + "%）：" + sequence
                                        + (stability.jumpSuspicious()
                                        ? "；单年涨幅超 " + rules.dpsJumpMaxPct() + "%，疑似突击分红（仅提示）" : "")));
                    }
                }, () -> outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.A2_DPS_CHANGE,
                        "近 " + requiredDpsYears + " 年分红数据不连续，无法判断稳定性")));

        // A3 分红率：只校验上限（2026-12-11 起删掉 40% 下限）。
        // 理由：分红率低 + 股息率高 = 赚得多、分得少但股价更便宜，是更好的机会，不该拦；
        // 只有"分得比赚的还多"（>95% 不可持续、>100% 吃老本/借债）才要排除。
        if (latestAnnual == null || byYear.get(latestAnnual.getReportPeriod().getYear()) == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.A3_PAYOUT_RANGE,
                    "最近年度分红数据缺失，跳过分红率校验"));
        } else {
            YearDividend lastYear = byYear.get(latestAnnual.getReportPeriod().getYear());
            BigDecimal payout = lastYear.payoutPct();
            if (payout == null) {
                outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.A3_PAYOUT_RANGE,
                        "EPS 缺失或≤0，跳过分红率校验"));
            } else if (payout.compareTo(BigDecimal.valueOf(100)) > 0) {
                outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.A3_PAYOUT_RANGE,
                        "分红率 " + payout.toPlainString() + "% > 100%（吃老本/借债分红）"));
            } else if (payout.compareTo(BigDecimal.valueOf(rules.payoutMax())) > 0) {
                outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.A3_PAYOUT_RANGE,
                        "分红率 " + payout.toPlainString() + "% > " + rules.payoutMax() + "%（不可持续）"));
            } else {
                outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.A3_PAYOUT_RANGE,
                        "分红率 " + payout.toPlainString() + "%（只校验上限）"));
            }
        }

        // A4 现金分红占「分配方案」的比例（送转按 1 元面值折算）。
        // 分母是 现金 + 送转折价，不是利润——分红 ÷ 利润是 A3（只卡上限）。
        if (latestAnnual == null || byYear.get(latestAnnual.getReportPeriod().getYear()) == null
                || byYear.get(latestAnnual.getReportPeriod().getYear()).cashSharePct() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.A4_CASH_SHARE, "最近年度利润分配方案数据缺失，跳过校验"));
        } else {
            YearDividend lastYear = byYear.get(latestAnnual.getReportPeriod().getYear());
            BigDecimal cashShare = lastYear.cashSharePct();
            outcomes.add(cashShare.compareTo(BigDecimal.valueOf(rules.cashShareMin())) >= 0
                    ? AstockRuleOutcome.pass(AstockRuleCode.A4_CASH_SHARE,
                            "现金分红占分配方案 " + cashShare.toPlainString() + "%")
                    : AstockRuleOutcome.fail(AstockRuleCode.A4_CASH_SHARE,
                            "现金分红占分配方案仅 " + cashShare.toPlainString() + "%（送转 "
                                    + lastYear.bonusPer10().stripTrailingZeros().toPlainString() + " 股/10股）"));
        }

        // A5 分红 / 自由现金流
        addDividendToFcf(outcomes, latestAnnual, byYear);

        // A6 分红率 3 年变化幅度
        addPayoutStability(outcomes, latestAnnual, byYear);

        // ---------------- B 现金流与利润质量 ----------------
        addOcfToNetProfit5y(outcomes, annuals);
        addDeductedRatio(outcomes, latestAnnual);
        addGrowthGap(outcomes, latest, AstockRuleCode.B3_RECEIVABLES_GROWTH, true);
        addGrowthGap(outcomes, latest, AstockRuleCode.B4_INVENTORY_GROWTH, false);
        addGoodwillRatio(outcomes, latest, latestAnnual);

        // ---------------- C 负债与资产 ----------------
        addDebtToEbitda(outcomes, latestAnnual);
        addNetCash(outcomes, usable);
        addDebtRatio(outcomes, latestAnnual, industry);

        // ---------------- D 趋势 ----------------
        addGrossMarginDecline(outcomes, latest, annuals);
        addProfitYoyTrend(outcomes, usable);
        addOcfToNpTrend(outcomes, usable);
        addRoeTrend(outcomes, annuals);

        // ---------------- E 排除项 ----------------
        boolean st = isSt(stockName);
        outcomes.add(st
                ? AstockRuleOutcome.fail(AstockRuleCode.E1_ST_STATUS, "简称含 ST/*ST：" + stockName)
                : AstockRuleOutcome.pass(AstockRuleCode.E1_ST_STATUS, "非 ST"));

        if (latestAnnual == null || latestAnnual.getAuditOpinion() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.E2_AUDIT_OPINION,
                    "接口未返回审计意见（季报本身无审计意见），需人工核验"));
        } else if (latestAnnual.getAuditOpinion().contains("标准无保留")) {
            outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.E2_AUDIT_OPINION,
                    "近一期审计意见：" + latestAnnual.getAuditOpinion()));
        } else {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.E2_AUDIT_OPINION,
                    "审计意见：" + latestAnnual.getAuditOpinion()));
        }

        if (listDate == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.E3_LISTED_YEARS, "上市日期缺失，跳过校验"));
        } else {
            long years = ChronoUnit.YEARS.between(listDate, asOf);
            outcomes.add(years >= rules.listedYearsMin()
                    ? AstockRuleOutcome.pass(AstockRuleCode.E3_LISTED_YEARS, "上市 " + years + " 年")
                    : AstockRuleOutcome.fail(AstockRuleCode.E3_LISTED_YEARS,
                            "上市仅 " + years + " 年（阈值 ≥" + rules.listedYearsMin() + "）"));
        }

        // E7 扣非为负 = 主业实质亏损，直接排除（不再看 D3）
        addDeductedLoss(outcomes, latest);

        for (AstockRuleCode code : new AstockRuleCode[]{AstockRuleCode.E4_PLEDGE_RATIO,
                AstockRuleCode.E5_INVESTIGATION}) {
            outcomes.add(AstockRuleOutcome.unchecked(code, "v1 无免费数据源，需人工核验"));
        }

        return AstockAdmission.of(outcomes);
    }

    /** 把逐年 DPS 拼成人读序列（如 "2021 1 → 2022 1 → ..."），进邮件正文。 */
    private static String dpsSequence(Stability stability) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < stability.yearList().size(); i++) {
            if (text.length() > 0) {
                text.append(" → ");
            }
            text.append(stability.yearList().get(i)).append(" ")
                    .append(stability.dps().get(i).stripTrailingZeros().toPlainString());
        }
        return text.toString();
    }

    // ------------------------------------------------------------------
    // A5 / A6
    // ------------------------------------------------------------------

    /** A5：现金分红总额 / (经营现金流 − 资本开支) ≤ 1.0。 */
    private void addDividendToFcf(List<AstockRuleOutcome> outcomes, AstockFinancial annual,
                                  Map<Integer, YearDividend> byYear) {
        if (annual == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.A5_DIVIDEND_TO_FCF, "最近年报缺失，跳过校验"));
            return;
        }
        YearDividend year = byYear.get(annual.getReportPeriod().getYear());
        BigDecimal dps = year == null ? BigDecimal.ZERO : year.dps();
        if (dps.signum() <= 0 || annual.getShareCapital() == null || annual.getOcf() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.A5_DIVIDEND_TO_FCF,
                    "分红总额或现金流数据缺失，跳过校验"));
            return;
        }
        BigDecimal totalDividend = dps.multiply(annual.getShareCapital());
        BigDecimal capex = annual.getCapex() == null ? BigDecimal.ZERO : annual.getCapex();
        BigDecimal fcf = annual.getOcf().subtract(capex);
        if (fcf.signum() <= 0) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.A5_DIVIDEND_TO_FCF,
                    "自由现金流为负（OCF " + yi(annual.getOcf()) + " − capex " + yi(capex) + "）"));
            return;
        }
        BigDecimal ratio = totalDividend.divide(fcf, 2, RoundingMode.HALF_UP);
        outcomes.add(ratio.compareTo(BigDecimal.valueOf(rules.dividendToFcfMax())) <= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.A5_DIVIDEND_TO_FCF,
                        "分红/自由现金流 " + ratio.toPlainString() + "（" + yi(totalDividend) + " / " + yi(fcf) + "）")
                : AstockRuleOutcome.fail(AstockRuleCode.A5_DIVIDEND_TO_FCF,
                        "分红/自由现金流 " + ratio.toPlainString() + " > " + rules.dividendToFcfMax()));
    }

    /** A6：最近 3 个完整年度分红率的最大变化幅度 ≤ 30pct。 */
    private void addPayoutStability(List<AstockRuleOutcome> outcomes, AstockFinancial annual,
                                    Map<Integer, YearDividend> byYear) {
        if (annual == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.A6_PAYOUT_STABILITY, "最近年报缺失，跳过校验"));
            return;
        }
        int latestYear = annual.getReportPeriod().getYear();
        List<BigDecimal> payouts = new ArrayList<>();
        for (int year = latestYear - 2; year <= latestYear; year++) {
            YearDividend row = byYear.get(year);
            if (row == null || row.payoutPct() == null) {
                outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.A6_PAYOUT_STABILITY,
                        "近 3 年分红率数据不足（缺 " + year + "），跳过校验"));
                return;
            }
            payouts.add(row.payoutPct());
        }
        BigDecimal max = payouts.stream().max(BigDecimal::compareTo).orElseThrow();
        BigDecimal min = payouts.stream().min(BigDecimal::compareTo).orElseThrow();
        BigDecimal spread = max.subtract(min);
        outcomes.add(spread.compareTo(BigDecimal.valueOf(rules.payoutChangeMax())) <= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.A6_PAYOUT_STABILITY,
                        "近 3 年分红率波动 " + spread.toPlainString() + "pct")
                : AstockRuleOutcome.fail(AstockRuleCode.A6_PAYOUT_STABILITY,
                        "近 3 年分红率波动 " + spread.toPlainString() + "pct > " + rules.payoutChangeMax() + "pct"));
    }

    // ------------------------------------------------------------------
    // B1 ~ B5
    // ------------------------------------------------------------------

    /** B1：近 5 年年报「经营现金流合计 / 净利润合计」≥ 0.9。 */
    private void addOcfToNetProfit5y(List<AstockRuleOutcome> outcomes, List<AstockFinancial> annuals) {
        if (annuals.size() < 5) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.B1_OCF_TO_NP,
                    "年报不足 5 期（只有 " + annuals.size() + " 期），跳过校验"));
            return;
        }
        BigDecimal ocf = BigDecimal.ZERO;
        BigDecimal profit = BigDecimal.ZERO;
        for (int i = 0; i < 5; i++) {
            AstockFinancial annual = annuals.get(i);
            if (annual.getOcf() == null || annual.getNetProfit() == null) {
                outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.B1_OCF_TO_NP,
                        "近 5 年现金流/净利润数据缺失（" + annual.getReportPeriod() + "），跳过校验"));
                return;
            }
            ocf = ocf.add(annual.getOcf());
            profit = profit.add(annual.getNetProfit());
        }
        if (profit.signum() <= 0) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.B1_OCF_TO_NP, "近 5 年净利润合计 ≤ 0"));
            return;
        }
        BigDecimal ratio = ocf.divide(profit, 2, RoundingMode.HALF_UP);
        outcomes.add(ratio.compareTo(BigDecimal.valueOf(rules.ocfToNp5yMin())) >= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.B1_OCF_TO_NP, "5 年 OCF/净利 " + ratio.toPlainString())
                : AstockRuleOutcome.fail(AstockRuleCode.B1_OCF_TO_NP,
                        "5 年 OCF/净利 " + ratio.toPlainString() + " < " + rules.ocfToNp5yMin()));
    }

    /** B2：扣非净利润 / 净利润 ≥ 85%。 */
    private void addDeductedRatio(List<AstockRuleOutcome> outcomes, AstockFinancial annual) {
        if (annual == null || annual.getDeductedNetProfit() == null || annual.getNetProfit() == null
                || annual.getNetProfit().signum() <= 0) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.B2_DEDUCTED_RATIO, "扣非/净利润数据缺失或净利润≤0，跳过校验"));
            return;
        }
        BigDecimal pct = annual.getDeductedNetProfit().multiply(BigDecimal.valueOf(100))
                .divide(annual.getNetProfit(), 2, RoundingMode.HALF_UP);
        outcomes.add(pct.compareTo(BigDecimal.valueOf(rules.deductedRatioMin())) >= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.B2_DEDUCTED_RATIO, "扣非占比 " + pct.toPlainString() + "%")
                : AstockRuleOutcome.fail(AstockRuleCode.B2_DEDUCTED_RATIO,
                        "扣非占比 " + pct.toPlainString() + "% < " + rules.deductedRatioMin() + "%"));
    }

    /** B3/B4：应收（存货）增速 − 营收增速 ≤ +10pct。 */
    private void addGrowthGap(List<AstockRuleOutcome> outcomes, AstockFinancial latest, AstockRuleCode code,
                              boolean receivables) {
        if (latest == null) {
            outcomes.add(AstockRuleOutcome.unchecked(code, "最新报告期缺失，跳过校验"));
            return;
        }
        BigDecimal assetYoy = receivables ? latest.getAccountsReceYoy() : latest.getInventoryYoy();
        BigDecimal revenueYoy = latest.getRevenueYoy();
        String what = receivables ? "应收账款" : "存货";
        if (assetYoy == null || revenueYoy == null) {
            outcomes.add(AstockRuleOutcome.unchecked(code, what + "或营收同比数据缺失，跳过校验"));
            return;
        }
        BigDecimal gap = assetYoy.subtract(revenueYoy);
        double limit = receivables ? rules.receivablesGapMax() : rules.inventoryGapMax();
        outcomes.add(gap.compareTo(BigDecimal.valueOf(limit)) <= 0
                ? AstockRuleOutcome.pass(code, what + "增速 − 营收增速 " + gap.stripTrailingZeros().toPlainString()
                        + "pct")
                : AstockRuleOutcome.fail(code, what + "增速 − 营收增速 " + gap.stripTrailingZeros().toPlainString()
                        + "pct > " + limit + "pct"));
    }

    /** B5：商誉 / 净资产 ≤ 10%。 */
    private void addGoodwillRatio(List<AstockRuleOutcome> outcomes, AstockFinancial latest,
                                  AstockFinancial annual) {
        BigDecimal goodwill = firstNonNull(latest == null ? null : latest.getGoodwill(),
                annual == null ? null : annual.getGoodwill());
        BigDecimal equity = firstNonNull(latest == null ? null : latest.getEquity(),
                annual == null ? null : annual.getEquity());
        BigDecimal totalAssets = firstNonNull(latest == null ? null : latest.getTotalAssets(),
                annual == null ? null : annual.getTotalAssets());
        // 东财对"没有商誉"的公司返回 null 而不是 0（凌霄就是）；有总资产却没有商誉这一项 = 商誉为 0，
        // 否则所有干净公司都会被这条误杀。
        if (goodwill == null && totalAssets != null) {
            goodwill = BigDecimal.ZERO;
        }
        if (goodwill == null || equity == null || equity.signum() <= 0) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.B5_GOODWILL_RATIO, "商誉/净资产数据缺失，跳过校验"));
            return;
        }
        BigDecimal pct = goodwill.multiply(BigDecimal.valueOf(100)).divide(equity, 2, RoundingMode.HALF_UP);
        outcomes.add(pct.compareTo(BigDecimal.valueOf(rules.goodwillRatioMax())) <= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.B5_GOODWILL_RATIO, "商誉/净资产 " + pct.toPlainString() + "%")
                : AstockRuleOutcome.fail(AstockRuleCode.B5_GOODWILL_RATIO,
                        "商誉/净资产 " + pct.toPlainString() + "% > " + rules.goodwillRatioMax() + "%"));
    }

    // ------------------------------------------------------------------
    // C1 ~ C3
    // ------------------------------------------------------------------

    /**
     * C1：有息负债 / EBITDA ≤ 1.5。
     *
     * <p>口径说明：接口没有直接给 EBITDA（缺折旧摊销），这里用<b>息税前利润 EBIT</b> 近似，
     * 并且取 EBIT 与净利润的较大者，保证分母不为负、也不会把亏损公司判成"杠杆很低"。
     * 对无息负债的公司（如凌霄，C1=0）没有影响；对重资产公司口径偏保守（分母偏小 → 更容易判 FAIL）。
     */
    private void addDebtToEbitda(List<AstockRuleOutcome> outcomes, AstockFinancial annual) {
        if (annual == null || annual.getInterestBearingDebt() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.C1_DEBT_TO_EBITDA, "有息负债数据缺失，跳过校验"));
            return;
        }
        BigDecimal debt = annual.getInterestBearingDebt();
        BigDecimal ebitda = max(nz(annual.getEbit()), nz(annual.getNetProfit()));
        if (debt.signum() == 0) {
            outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.C1_DEBT_TO_EBITDA, "无有息负债"));
            return;
        }
        if (ebitda.signum() <= 0) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.C1_DEBT_TO_EBITDA, "有息负债但 EBIT ≤ 0"));
            return;
        }
        BigDecimal ratio = debt.divide(ebitda, 2, RoundingMode.HALF_UP);
        outcomes.add(ratio.compareTo(BigDecimal.valueOf(rules.debtToEbitdaMax())) <= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.C1_DEBT_TO_EBITDA, "有息负债/EBIT ≈ " + ratio.toPlainString())
                : AstockRuleOutcome.fail(AstockRuleCode.C1_DEBT_TO_EBITDA,
                        "有息负债/EBIT ≈ " + ratio.toPlainString() + " > " + rules.debtToEbitdaMax()));
    }

    /**
     * C2：净现金（货币资金 − 有息负债），2026-12-17 改为"最新一期 + 同比 + 最近 4 期平均"。
     *
     * <p><b>为什么不再固定用最近年报</b>：现金/负债是时点值。公司可能因为铺货、并购、
     * 分红时点或季节性回款出现"某个季度暂时净负债"，拿 9 个月前的年报判断会误杀；
     * 2026-12-17 的羚锐制药就是典型：2025 年报 −0.16 亿，2026Q3 已 +4.39 亿。
     *
     * <p><b>方案 A（用户确认）</b>：
     * <ol>
     *   <li>最新一期净现金 ≥ 0 → 通过；</li>
     *   <li>最新一期为负、去年同期为正 → 失效（净现金由正转负，新恶化）；</li>
     *   <li>最新一期与去年同期都为负 → 最近 4 期平均净现金 ≥ 0 则通过（季节性/铺货），
     *       否则失效（结构性净负债）；</li>
     *   <li>数据不足时退回最近年报；仍无法判断则 UNCHECKED（缺数据不拦）。</li>
     * </ol>
     *
     * @param usable 该股票可用财务快照（报告期倒序，已按 asOf 过滤）
     */
    private void addNetCash(List<AstockRuleOutcome> outcomes, List<AstockFinancial> usable) {
        List<AstockFinancial> withCash = usable.stream()
                .filter(AstockRuleEngine::hasNetCashData)
                .toList();
        if (withCash.isEmpty()) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.C2_NET_CASH, "货币资金或有息负债数据缺失，跳过校验"));
            return;
        }

        // withCash 已按报告期倒序：第一条就是最近一期有现金/负债数据的报告。
        AstockFinancial latest = withCash.get(0);
        BigDecimal latestNet = netCash(latest);
        if (latestNet.signum() >= 0) {
            outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.C2_NET_CASH,
                    "最近一期 " + latest.getReportPeriod() + " 净现金 " + yi(latestNet)
                            + "（货币资金 " + yi(latest.getCash()) + " − 有息负债 "
                            + yi(latest.getInterestBearingDebt()) + "）"));
            return;
        }

        // 去年同期：报告期减一年。2026Q3 对 2025Q3，年报对上年年报。
        LocalDate samePeriodLastYear = latest.getReportPeriod().minusYears(1);
        AstockFinancial prior = withCash.stream()
                .filter(p -> samePeriodLastYear.equals(p.getReportPeriod()))
                .findFirst()
                .orElse(null);
        if (prior != null && netCash(prior).signum() >= 0) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.C2_NET_CASH,
                    "最近一期 " + latest.getReportPeriod() + " 净现金 " + yi(latestNet)
                            + " < 0，去年同期 " + prior.getReportPeriod() + " 净现金 "
                            + yi(netCash(prior)) + " ≥ 0（由正转负，按新恶化处理）"));
            return;
        }

        // 同期也为负或缺失：用最近 4 期平均净现金判断是季节性还是结构性。
        if (withCash.size() >= 4) {
            BigDecimal sum = withCash.stream().limit(4)
                    .map(AstockRuleEngine::netCash)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal avg4 = sum.divide(BigDecimal.valueOf(4), 2, RoundingMode.HALF_UP);
            if (avg4.signum() >= 0) {
                outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.C2_NET_CASH,
                        "最近一期 " + latest.getReportPeriod() + " 净现金 " + yi(latestNet)
                                + " < 0，但最近 4 期平均净现金 " + yi(avg4)
                                + " ≥ 0（按季节性/铺货处理，不误杀）"));
            } else {
                outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.C2_NET_CASH,
                        "最近一期 " + latest.getReportPeriod() + " 净现金 " + yi(latestNet)
                                + " < 0，且最近 4 期平均净现金 " + yi(avg4)
                                + " < 0（按结构性净负债处理）"));
            }
            return;
        }

        // 季报期数不足 4 期：退回最近年报。
        AstockFinancial annual = usable.stream()
                .filter(AstockFinancial::isAnnual)
                .filter(AstockRuleEngine::hasNetCashData)
                .findFirst()
                .orElse(null);
        if (annual == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.C2_NET_CASH,
                    "最新一期净现金为负且历史期数不足，无法判断"));
            return;
        }
        BigDecimal annualNet = netCash(annual);
        outcomes.add(annualNet.signum() >= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.C2_NET_CASH,
                        "最近一期 " + latest.getReportPeriod() + " 净现金 " + yi(latestNet)
                                + " < 0，但历史期数不足 4 期，最近年报 " + annual.getReportPeriod()
                                + " 净现金 " + yi(annualNet) + " ≥ 0")
                : AstockRuleOutcome.fail(AstockRuleCode.C2_NET_CASH,
                        "最近一期 " + latest.getReportPeriod() + " 净现金 " + yi(latestNet)
                                + " < 0，历史期数不足 4 期，最近年报 " + annual.getReportPeriod()
                                + " 净现金 " + yi(annualNet) + " < 0"));
    }

    /** 该报告期是否同时有货币资金与有息负债（C2 用）。 */
    private static boolean hasNetCashData(AstockFinancial period) {
        return period != null && period.getCash() != null && period.getInterestBearingDebt() != null;
    }

    /** 净现金（元）= 货币资金 − 有息负债。 */
    private static BigDecimal netCash(AstockFinancial period) {
        return period.getCash().subtract(period.getInterestBearingDebt());
    }

    /** 金融行业：资产负债率没有参考意义（银行/保险天生 90%+，靠牌照和杠杆经营）。 */
    private static final Set<String> FINANCE_INDUSTRIES = Set.of("银行Ⅱ", "保险Ⅱ", "证券Ⅱ", "多元金融");

    /** 高杠杆行业：地产、建筑、公用事业、交运，负债驱动是常态。 */
    private static final Set<String> HIGH_LEVERAGE_INDUSTRIES = Set.of(
            "房地产开发", "房地产服务", "基础建设", "房屋建设Ⅱ", "装修装饰Ⅱ", "专业工程",
            "电力", "燃气Ⅱ", "航空机场", "航运港口", "铁路公路", "环境治理");

    /** 重资产行业：资源、化工，设备与存货占用大，负债天然偏高。 */
    private static final Set<String> HEAVY_ASSET_INDUSTRIES = Set.of(
            "煤炭开采", "工业金属", "普钢", "特钢Ⅱ", "冶钢原料", "化学原料", "化学制品",
            "化学纤维", "炼化及贸易", "油气开采Ⅱ", "油服工程", "水泥", "玻璃玻纤",
            "造纸", "焦炭Ⅱ", "小金属", "贵金属", "能源金属", "金属新材料");

    /**
     * C3：资产负债率按行业分档（2026-12-11 起）。
     *
     * <p>为什么必须分行业：一把尺子量所有行业会系统性误杀 ——
     * 招商银行 90.2% 是银行的正常状态（存款即负债），拿 50% 去卡它永远进不了池。
     *
     * <p>分档：金融不校验 / 高杠杆 ≤80% / 重资产 ≤65% / 其余沿用配置值（50%）。
     *
     * @param industry 东财行业名；为空时按通用阈值，并在明细里标注
     */
    private void addDebtRatio(List<AstockRuleOutcome> outcomes, AstockFinancial annual, String industry) {
        if (annual == null || annual.getDebtRatio() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.C3_DEBT_RATIO, "资产负债率数据缺失，跳过校验"));
            return;
        }
        BigDecimal ratio = annual.getDebtRatio();
        String ind = industry == null ? "" : industry;
        if (FINANCE_INDUSTRIES.contains(ind)) {
            outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.C3_DEBT_RATIO,
                    "金融行业不校验资产负债率（当前 " + ratio.toPlainString() + "%，高杠杆是经营模式）"));
            return;
        }
        boolean high = HIGH_LEVERAGE_INDUSTRIES.contains(ind);
        boolean heavy = HEAVY_ASSET_INDUSTRIES.contains(ind);
        double limit = high ? 80 : heavy ? 65 : rules.debtRatioMax();
        String groupName = high ? "高杠杆行业" : heavy ? "重资产行业"
                : ind.isEmpty() ? "通用（行业未知）" : "通用";
        outcomes.add(ratio.compareTo(BigDecimal.valueOf(limit)) <= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.C3_DEBT_RATIO,
                        "资产负债率 " + ratio.toPlainString() + "%（" + groupName + "上限 " + fmt(limit) + "%）")
                : AstockRuleOutcome.fail(AstockRuleCode.C3_DEBT_RATIO,
                        "资产负债率 " + ratio.toPlainString() + "% > " + fmt(limit) + "%（" + groupName + "上限）"));
    }

    /** 阈值格式化（80.0 → 80）。 */
    private static String fmt(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }

    // ------------------------------------------------------------------
    // D1 ~ D4
    // ------------------------------------------------------------------

    /**
     * D1：近 3 年毛利率累计下滑 ≤ 5pct。
     *
     * <p>口径与设计一致：基线取「最近完整年报年份 − 2」那年的年报毛利率
     * （凌霄：2025 年报时基线是 2023 的 37.91%，2026 三季报时基线仍是 2023 的 37.91%），
     * 与"当前最新一期"比。这样 2025 年报算出来是 −2.24pct（通过），
     * 2026 三季报算出来是 −6.05pct（失效）—— 与文档实测完全对齐。
     */
    private void addGrossMarginDecline(List<AstockRuleOutcome> outcomes, AstockFinancial latest,
                                       List<AstockFinancial> annuals) {
        if (latest == null || annuals.isEmpty() || latest.getGrossMargin() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.D1_GROSS_MARGIN_DECLINE, "毛利率数据缺失，跳过校验"));
            return;
        }
        int latestAnnualYear = annuals.get(0).getReportPeriod().getYear();
        int baselineYear = latestAnnualYear - (rules.grossMarginDeclineYears() - 1);
        AstockFinancial baseline = annuals.stream()
                .filter(a -> a.getReportPeriod().getYear() == baselineYear)
                .findFirst()
                .orElse(null);
        if (baseline == null || baseline.getGrossMargin() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.D1_GROSS_MARGIN_DECLINE,
                    "缺少 " + baselineYear + " 年报毛利率基线，跳过校验"));
            return;
        }
        BigDecimal decline = baseline.getGrossMargin().subtract(latest.getGrossMargin());
        outcomes.add(decline.compareTo(BigDecimal.valueOf(rules.grossMarginDeclineMax())) <= 0
                ? AstockRuleOutcome.pass(AstockRuleCode.D1_GROSS_MARGIN_DECLINE,
                        "毛利率 3 年累计下滑 " + decline.stripTrailingZeros().toPlainString() + "pct（"
                                + baseline.getGrossMargin().stripTrailingZeros().toPlainString() + " → "
                                + latest.getGrossMargin().stripTrailingZeros().toPlainString() + "）")
                : AstockRuleOutcome.fail(AstockRuleCode.D1_GROSS_MARGIN_DECLINE,
                        "毛利率 3 年累计下滑 " + decline.stripTrailingZeros().toPlainString() + "pct（"
                                + baseline.getGrossMargin().stripTrailingZeros().toPlainString() + " → "
                                + latest.getGrossMargin().stripTrailingZeros().toPlainString()
                                + "，阈值 " + rules.grossMarginDeclineMax() + "）"));
    }

    /** D2：净利润同比连续 2 期 < −15% 失效。 */
    private void addProfitYoyTrend(List<AstockRuleOutcome> outcomes, List<AstockFinancial> usable) {
        int consecutive = 0;
        for (AstockFinancial p : usable) {
            if (p.getNetProfitYoy() == null) {
                break;
            }
            if (p.getNetProfitYoy().compareTo(BigDecimal.valueOf(rules.profitYoyFail())) < 0) {
                consecutive++;
            } else {
                break;
            }
        }
        BigDecimal latestYoy = usable.isEmpty() ? null : usable.get(0).getNetProfitYoy();
        outcomes.add(consecutive >= rules.profitYoyFailPeriods()
                ? AstockRuleOutcome.fail(AstockRuleCode.D2_PROFIT_YOY,
                        "净利润同比连续 " + consecutive + " 期低于 " + rules.profitYoyFail() + "%")
                : AstockRuleOutcome.pass(AstockRuleCode.D2_PROFIT_YOY,
                        latestYoy == null ? "净利润同比数据缺失（不单独判失效）"
                                : "最新净利润同比 " + latestYoy.setScale(2, RoundingMode.HALF_UP) + "%"));
    }

    /**
     * D3：经营现金流 / 扣非净利润 —— <b>同报告期</b>、连续 2 年低于 0.8 才失效。
     *
     * <p><b>为什么必须"同报告期"比</b>：这个指标季节性极强。制造业普遍年底集中回款，
     * 一季报/半年报/三季报的累计经营现金流天然偏低，到年报才回到 1 附近。
     * 凌霄泵业实测：2026Q1 −0.01、2026H1 0.47、2026Q3 0.73、2025 年报 1.01 ——
     * 若把不同报告期连着数，任何正常公司每季度都会被判"连续偏低"（2026-12 实测误杀凌霄）。
     * 改成"三季报 vs 三季报、年报 vs 年报"后：2026Q3 0.73 ❌、2025Q3 0.89 ✅ → 中断，判通过。
     *
     * <p><b>为什么分母用扣非净利润</b>：归母净利润含卖资产、政府补助等一次性收益，
     * 那部分不产生经营现金流，会把比值放大或缩小；扣非才是主业真实口径。
     *
     * <p>扣非为负的公司不在这条规则里判负 —— 那属于 E7（主业实质亏损，直接排除）。
     */
    private void addOcfToNpTrend(List<AstockRuleOutcome> outcomes, List<AstockFinancial> usable) {
        if (usable.isEmpty()) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.D3_OCF_TO_NP_TREND, "无财务数据"));
            return;
        }
        AstockFinancial latest = usable.get(0);
        int month = latest.getReportPeriod().getMonthValue();
        // usable 已按报告期倒序，这里只留与最新一期同月份的（年报对年报、三季报对三季报）
        List<AstockFinancial> samePeriod = usable.stream()
                .filter(p -> p.getReportPeriod().getMonthValue() == month)
                .limit(4)
                .toList();
        int consecutive = 0;
        StringBuilder failing = new StringBuilder();
        String latestRatio = null;
        for (AstockFinancial p : samePeriod) {
            BigDecimal ocf = p.getOcf();
            BigDecimal deducted = p.getDeductedNetProfit();
            String year = String.valueOf(p.getReportPeriod().getYear());
            if (ocf == null || deducted == null || deducted.signum() <= 0) {
                // 缺数据或扣非为负：本规则不判负，留 UNCHECKED 给人工看
                outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.D3_OCF_TO_NP_TREND,
                        year + " 期经营现金流或扣非净利润缺失/为负，无法做同口径同比"));
                return;
            }
            BigDecimal ratio = ocf.divide(deducted, 2, RoundingMode.HALF_UP);
            if (latestRatio == null) {
                latestRatio = ratio.toPlainString();
            }
            if (ratio.compareTo(BigDecimal.valueOf(rules.ocfToNpFail())) < 0) {
                consecutive++;
                if (failing.length() > 0) {
                    failing.append(" → ");
                }
                failing.append(year).append(" ").append(ratio.toPlainString());
            } else {
                break;
            }
        }
        String periodName = month == 12 ? "年报" : month + " 月报告期";
        if (samePeriod.size() < rules.ocfToNpFailPeriods()) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.D3_OCF_TO_NP_TREND,
                    "同报告期仅 " + samePeriod.size() + " 期，不足以判断连续趋势"));
        } else if (consecutive >= rules.ocfToNpFailPeriods()) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.D3_OCF_TO_NP_TREND,
                    periodName + "口径 OCF/扣非连续 " + consecutive + " 年低于 " + rules.ocfToNpFail()
                            + "：" + failing));
        } else {
            outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.D3_OCF_TO_NP_TREND,
                    periodName + "口径最新 OCF/扣非 " + latestRatio + "（未连续 "
                            + rules.ocfToNpFailPeriods() + " 年低于 " + rules.ocfToNpFail() + "）"));
        }
    }

    /**
     * E7：扣非归母净利润 ≤ 0 直接排除。
     *
     * <p>扣非为负 = 剔除一次性损益后主业在亏钱。这类公司即使账面归母净利润为正、
     * 股息率算出来很高，也是靠卖资产/补贴撑着，不属于"能持续分红"的类型，
     * 按你的要求直接不看（不需要再走 D3）。
     */
    private void addDeductedLoss(List<AstockRuleOutcome> outcomes, AstockFinancial latest) {
        if (latest == null || latest.getDeductedNetProfit() == null) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.E7_DEDUCTED_LOSS,
                    "最新一期扣非净利润缺失，需人工核验"));
            return;
        }
        outcomes.add(latest.getDeductedNetProfit().signum() > 0
                ? AstockRuleOutcome.pass(AstockRuleCode.E7_DEDUCTED_LOSS,
                        "扣非净利润 " + yi(latest.getDeductedNetProfit()))
                : AstockRuleOutcome.fail(AstockRuleCode.E7_DEDUCTED_LOSS,
                        "扣非净利润为负（" + yi(latest.getDeductedNetProfit()) + "），主业实质亏损"));
    }

    /** D4：最近 3 年年报 ROE 斜率向下且低于 10% → 失效。 */
    private void addRoeTrend(List<AstockRuleOutcome> outcomes, List<AstockFinancial> annuals) {
        if (annuals.size() < rules.roeTrendYears()) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.D4_ROE_TREND,
                    "年报不足 " + rules.roeTrendYears() + " 期，跳过校验"));
            return;
        }
        List<AstockFinancial> window = annuals.subList(0, rules.roeTrendYears());
        if (window.stream().anyMatch(a -> a.getRoe() == null)) {
            outcomes.add(AstockRuleOutcome.unchecked(AstockRuleCode.D4_ROE_TREND, "ROE 数据缺失，跳过校验"));
            return;
        }
        BigDecimal latestRoe = window.get(0).getRoe();
        BigDecimal earliestRoe = window.get(window.size() - 1).getRoe();
        boolean downward = latestRoe.compareTo(earliestRoe) < 0;
        boolean tooLow = latestRoe.compareTo(BigDecimal.valueOf(rules.roeTrendMin())) < 0;
        if (downward && tooLow) {
            outcomes.add(AstockRuleOutcome.fail(AstockRuleCode.D4_ROE_TREND,
                    "ROE 趋势向下且仅 " + latestRoe.toPlainString() + "%（" + earliestRoe.toPlainString()
                            + "% → " + latestRoe.toPlainString() + "%）"));
        } else {
            outcomes.add(AstockRuleOutcome.pass(AstockRuleCode.D4_ROE_TREND,
                    "ROE " + earliestRoe.toPlainString() + "% → " + latestRoe.toPlainString() + "%"));
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 简称是否 ST/*ST（含退市风险警示的 *ST）。 */
    static boolean isSt(String stockName) {
        if (stockName == null) {
            return false;
        }
        String upper = stockName.toUpperCase();
        return upper.contains("ST");
    }

    /** 取第一个非空值。 */
    private static BigDecimal firstNonNull(BigDecimal a, BigDecimal b) {
        return a != null ? a : b;
    }

    /** 取较大值。 */
    private static BigDecimal max(BigDecimal a, BigDecimal b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** null 安全。 */
    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 元 → 「x.xx 亿」便于人读。 */
    private static String yi(BigDecimal yuan) {
        if (yuan == null) {
            return "—";
        }
        return yuan.divide(BigDecimal.valueOf(100_000_000), 2, RoundingMode.HALF_UP) + " 亿";
    }

    /** 供测试断言阈值用（避免测试自己写死 5.0 / 4.7 之类的数字）。 */
    public AstockProperties.Rules rules() {
        return rules;
    }
}
