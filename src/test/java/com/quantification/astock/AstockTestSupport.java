package com.quantification.astock;

import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.entity.AstockFinancial;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * A 股测试的公共夹具：用<b>凌霄泵业 002884</b> 的真实数据标定（设计第 5 章）。
 *
 * <p>数值来自 docs/astock-design.md 的模板公司画像，单位是「亿元」的按 1e8 换成元，
 * 比率是百分数。这样测试断言的就不是"随便编的数"，而是文档里写死的那组锚点。
 */
public final class AstockTestSupport {

    /** 凌霄总股本（股）：3.5768 亿。 */
    private static final double SHARES = 357_682_509;

    private AstockTestSupport() {
    }

    /** 亿 → 元。 */
    public static BigDecimal yi(double value) {
        return BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(100_000_000));
    }

    /** 默认参数（与 application.yml 的 astock 段一致）。 */
    public static AstockProperties props() {
        return new AstockProperties(true, false, "11:30", "12:00", 5.0, 4.7, 30, 300, 3, 400, 15, rules());
    }

    /** 默认规则阈值。 */
    public static AstockProperties.Rules rules() {
        return new AstockProperties.Rules(5, -5, 40, 95, 80, 1.0, 30, 0.9, 85, 10, 10, 10, 1.5, 50, 5,
                5, 3, -15, 2, 0.8, 2, 10, 3);
    }

    /**
     * 凌霄某个年报的财务快照（营收/净利/OCF/毛利率/ROE 为文档实测值，其余按文档的资产负债特征）。
     *
     * @param year 会计年度（2021~2025）
     * @return 财务快照
     */
    public static AstockFinancial annual(int year) {
        double revenueYi;
        double profitYi;
        double ocfYi;
        double grossMargin;
        double roe;
        double cashYi;
        double equityYi;
        double assetsYi;
        double prevProfitYi;
        switch (year) {
            case 2021 -> {
                revenueYi = 11.50;
                profitYi = 3.30;
                ocfYi = 3.70;
                grossMargin = 33.20;
                roe = 17.00;
                cashYi = 7.90;
                equityYi = 17.60;
                assetsYi = 19.00;
                prevProfitYi = 3.10;
            }
            case 2022 -> {
                revenueYi = 12.00;
                profitYi = 3.50;
                ocfYi = 3.90;
                grossMargin = 34.50;
                roe = 17.20;
                cashYi = 8.20;
                equityYi = 19.20;
                assetsYi = 20.70;
                prevProfitYi = 3.30;
            }
            case 2023 -> {
                revenueYi = 13.16;
                profitYi = 3.84;
                ocfYi = 4.17;
                grossMargin = 37.91;
                roe = 17.49;
                cashYi = 8.90;
                equityYi = 20.90;
                assetsYi = 22.60;
                prevProfitYi = 3.50;
            }
            case 2024 -> {
                revenueYi = 15.92;
                profitYi = 4.42;
                ocfYi = 4.43;
                grossMargin = 36.53;
                roe = 19.68;
                cashYi = 9.60;
                equityYi = 23.06;
                assetsYi = 24.81;
                prevProfitYi = 3.84;
            }
            case 2025 -> {
                revenueYi = 17.22;
                profitYi = 4.55;
                ocfYi = 4.59;
                grossMargin = 35.67;
                roe = 19.46;
                cashYi = 11.70;
                equityYi = 24.16;
                assetsYi = 26.14;
                prevProfitYi = 4.42;
            }
            default -> throw new IllegalArgumentException("没有 " + year + " 的夹具");
        }
        AstockFinancial f = new AstockFinancial();
        f.setStockCode("002884");
        f.setReportPeriod(LocalDate.of(year, 12, 31));
        f.setReportType("年报");
        f.setAnnounceDate(LocalDate.of(year + 1, 4, 11));
        f.setDataVersion(1);
        f.setRevenue(yi(revenueYi));
        f.setRevenueYoy(pct((revenueYi - revenueYi * 0.92) / (revenueYi * 0.92) * 100));
        f.setNetProfit(yi(profitYi));
        f.setNetProfitYoy(pct((profitYi - prevProfitYi) / prevProfitYi * 100));
        f.setDeductedNetProfit(yi(profitYi * 0.96));
        f.setOcf(yi(ocfYi));
        f.setCapex(yi(0.28));
        f.setGrossMargin(pct(grossMargin));
        f.setRoe(pct(roe));
        f.setOcfToNetProfit(pct(ocfYi / profitYi));
        f.setInterestBearingDebt(BigDecimal.ZERO);
        f.setCash(yi(cashYi));
        f.setAccountsRece(yi(1.10));
        f.setAccountsReceYoy(pct(5.0));
        f.setInventory(yi(2.60));
        f.setInventoryYoy(pct(6.0));
        // 凌霄没有商誉：东财返回 null（见规则 B5 的注释）
        f.setGoodwill(null);
        f.setEquity(yi(equityYi));
        f.setTotalAssets(yi(assetsYi));
        f.setTotalLiabilities(yi(1.98));
        f.setDebtRatio(pct(7.58));
        f.setEbit(yi(profitYi * 1.25));
        f.setShareCapital(BigDecimal.valueOf(SHARES));
        f.setParentRetainedEarnings(yi(9.40));
        f.setAuditOpinion("标准无保留意见");
        return f;
    }

    /**
     * 凌霄 2026 三季报（文档 2026 前三季列：营收 +7.98%、净利 −12.43%、OCF −25.17%、毛利率 31.86%）。
     *
     * @return 财务快照
     */
    public static AstockFinancial interim2026Q3() {
        AstockFinancial f = new AstockFinancial();
        f.setStockCode("002884");
        f.setReportPeriod(LocalDate.of(2026, 9, 30));
        f.setReportType("三季报");
        f.setAnnounceDate(LocalDate.of(2026, 10, 29));
        f.setDataVersion(1);
        f.setRevenue(yi(13.72));
        f.setRevenueYoy(pct(7.98));
        f.setNetProfit(yi(3.08));
        f.setNetProfitYoy(pct(-12.43));
        f.setDeductedNetProfit(yi(3.05));
        f.setOcf(yi(2.24));
        f.setCapex(yi(0.18));
        f.setGrossMargin(pct(31.86));
        f.setRoe(pct(12.76));
        f.setOcfToNetProfit(pct(0.73));
        f.setInterestBearingDebt(BigDecimal.ZERO);
        f.setCash(yi(9.54));
        f.setAccountsRece(yi(1.65));
        f.setAccountsReceYoy(pct(6.0));
        f.setInventory(yi(3.40));
        f.setInventoryYoy(pct(8.0));
        f.setGoodwill(null);
        f.setEquity(yi(23.66));
        f.setTotalAssets(yi(25.55));
        f.setTotalLiabilities(yi(1.89));
        f.setDebtRatio(pct(7.41));
        f.setEbit(yi(3.60));
        f.setShareCapital(BigDecimal.valueOf(SHARES));
        f.setParentRetainedEarnings(yi(9.40));
        return f;
    }

    /**
     * 凌霄的财务期序列。
     *
     * @param include2026Q3 是否把 2026 三季报放进去（验收标准第 2 条要用）
     * @return 财务快照列表
     */
    public static List<AstockFinancial> lingxiaoPeriods(boolean include2026Q3) {
        List<AstockFinancial> list = new ArrayList<>();
        for (int year = 2021; year <= 2025; year++) {
            list.add(annual(year));
        }
        if (include2026Q3) {
            list.add(interim2026Q3());
        }
        return list;
    }

    /**
     * 一条已实施的年报现金分红。
     *
     * @param year   会计年度
     * @param dps    每股现金分红（元/股）
     * @param bonus10 每 10 股送转股数
     * @param eps    该年度 EPS（元/股）
     * @return 分红记录
     */
    public static AstockDividend dividend(int year, double dps, double bonus10, double eps) {
        AstockDividend d = new AstockDividend();
        d.setStockCode("002884");
        d.setStockName("凌霄泵业");
        d.setReportYear(year);
        d.setReportPeriod(LocalDate.of(year, 12, 31));
        d.setPlanType("ANNUAL");
        d.setDpsCash(BigDecimal.valueOf(dps));
        d.setBonusShare10(BigDecimal.valueOf(bonus10));
        d.setEps(BigDecimal.valueOf(eps));
        d.setPlanStatus("实施分配");
        d.setPlanNoticeDate(LocalDate.of(year + 1, 4, 11));
        d.setExDate(LocalDate.of(year + 1, 5, 18));
        d.setImplementedAt(LocalDateTime.of(year + 1, 5, 18, 0, 0));
        d.setDataVersion(1);
        return d;
    }

    /**
     * 凌霄 2021~2025 连续 5 年「10 派 10 元」（DPS 恒定 1.00，与文档一致）。
     *
     * @return 分红记录列表
     */
    public static List<AstockDividend> lingxiaoDividends() {
        List<AstockDividend> list = new ArrayList<>();
        for (int year = 2021; year <= 2025; year++) {
            list.add(dividend(year, 1.00, 0, 1.27));
        }
        return list;
    }

    /** 百分数 → BigDecimal（保留 2 位，便于断言）。 */
    public static BigDecimal pct(double value) {
        return BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP);
    }
}
