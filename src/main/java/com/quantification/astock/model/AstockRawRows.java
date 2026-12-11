package com.quantification.astock.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 东财接口的原始行（DTO），与业务实体分开。
 *
 * <p>为什么不直接解析成实体：接口字段是外部契约，会变；实体是本地表结构。
 * 中间隔一层 DTO，接口改字段时只需要改 {@code AstockEastMoneyClient} 的解析，
 * 规则与库表不受影响。
 */
public final class AstockRawRows {

    private AstockRawRows() {
    }

    /**
     * 一条全市场行情快照（{@code push2.eastmoney.com/api/qt/clist/get}）。
     *
     * @param stockCode  6 位代码
     * @param stockName  简称（含 ST/*ST 前缀）
     * @param close      最新价（元）；停牌时可能为空
     * @param volume     成交量（手）
     * @param amount     成交额（元）
     * @param marketCap  总市值（元）
     * @param listDate   上市日期（接口给 yyyyMMdd）
     */
    public record QuoteSnapshot(String stockCode,
                                String stockName,
                                BigDecimal close,
                                BigDecimal volume,
                                BigDecimal amount,
                                BigDecimal marketCap,
                                LocalDate listDate) {
    }

    /**
     * 一条分红方案（{@code RPT_SHAREBONUS_DET}）。
     *
     * @param stockCode   6 位代码
     * @param stockName   简称
     * @param reportPeriod 报告期（如 2025-12-31）
     * @param dpsPer10    每 10 股派息（税前，元）；"10派10.00元" → 10
     * @param bonusPer10  每 10 股送转股数（送股+转增）
     * @param eps         该报告期基本每股收益（元/股）
     * @param progress    方案进度原文（如"实施分配"）
     * @param noticeDate  预案公告日
     * @param exDate      除权除息日
     * @param payDate     派息日（没有则为空）
     */
    public record DividendPlan(String stockCode,
                               String stockName,
                               LocalDate reportPeriod,
                               BigDecimal dpsPer10,
                               BigDecimal bonusPer10,
                               BigDecimal eps,
                               String progress,
                               LocalDate noticeDate,
                               LocalDate exDate,
                               LocalDate payDate) {
    }

    /**
     * 一个报告期的主要财务指标（{@code ZYZBAjaxNew}）。
     *
     * @param reportPeriod     报告期
     * @param reportType       报告类型（一季报/中报/三季报/年报）
     * @param announceDate     公告日
     * @param revenue          营业收入（元，累计）
     * @param revenueYoy       营收同比（%）
     * @param netProfit        归母净利润（元，累计）
     * @param netProfitYoy     净利润同比（%）
     * @param deductedNetProfit 扣非净利润（元，累计）
     * @param grossMargin      毛利率（%）
     * @param roe              加权 ROE（%，期间值）
     * @param ocfToNetProfit   经营现金流/净利润（倍数）
     * @param debtRatio        资产负债率（%）
     * @param ebitPerShare     每股息税前利润（元/股）
     */
    public record IndicatorRow(LocalDate reportPeriod,
                               String reportType,
                               LocalDate announceDate,
                               BigDecimal revenue,
                               BigDecimal revenueYoy,
                               BigDecimal netProfit,
                               BigDecimal netProfitYoy,
                               BigDecimal deductedNetProfit,
                               BigDecimal grossMargin,
                               BigDecimal roe,
                               BigDecimal ocfToNetProfit,
                               BigDecimal debtRatio,
                               BigDecimal ebitPerShare) {
    }

    /**
     * 一个报告期的资产负债要点（{@code RPT_F10_FINANCE_GBALANCE}）。
     *
     * @param reportPeriod    报告期
     * @param cash            货币资金（元）
     * @param accountsRece    应收账款（元）
     * @param accountsReceYoy 应收账款同比（%）
     * @param inventory       存货（元）
     * @param inventoryYoy    存货同比（%）
     * @param goodwill        商誉（元）
     * @param totalAssets     总资产（元）
     * @param totalLiabilities 总负债（元）
     * @param equity          归母净资产（元）
     * @param shareCapital    总股本（股）
     * @param retainedEarnings 未分配利润（元）
     * @param interestBearingDebt 有息负债（元）
     * @param auditOpinion    审计意见类型（可能为空）
     */
    public record BalanceRow(LocalDate reportPeriod,
                             BigDecimal cash,
                             BigDecimal accountsRece,
                             BigDecimal accountsReceYoy,
                             BigDecimal inventory,
                             BigDecimal inventoryYoy,
                             BigDecimal goodwill,
                             BigDecimal totalAssets,
                             BigDecimal totalLiabilities,
                             BigDecimal equity,
                             BigDecimal shareCapital,
                             BigDecimal retainedEarnings,
                             BigDecimal interestBearingDebt,
                             String auditOpinion) {
    }

    /**
     * 一个报告期的现金流要点（{@code RPT_DMSK_FN_CASHFLOW}）。
     *
     * @param reportPeriod 报告期
     * @param ocf          经营活动现金流净额（元，累计）
     * @param capex        购建固定资产/无形资产等支付的现金（元，累计）
     */
    public record CashflowRow(LocalDate reportPeriod, BigDecimal ocf, BigDecimal capex) {
    }

    /**
     * 一个报告期的利润表要点（{@code RPT_DMSK_FN_INCOME}）。
     *
     * <p><b>为什么单独要这个接口</b>：主要指标接口（{@code ZYZBAjaxNew}）每种 type 只给 9 期，
     * 而且 page/pageSize 参数无效，拿不到 4 年前的"同报告期"数据；
     * 这个接口一次给 40+ 期（回溯到 2014 年），才能做
     * 「2026 三季报 vs 2025/2024/2023 三季报」的同口径同比。
     *
     * @param reportPeriod       报告期
     * @param revenue            营业总收入（元，累计）
     * @param parentNetProfit    归母净利润（元，累计）
     * @param deductedNetProfit  扣非归母净利润（元，累计）
     * @param announceDate       公告日（可能为空）
     */
    public record IncomeRow(LocalDate reportPeriod,
                            BigDecimal revenue,
                            BigDecimal parentNetProfit,
                            BigDecimal deductedNetProfit,
                            LocalDate announceDate) {
    }
}
