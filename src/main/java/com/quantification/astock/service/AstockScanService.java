package com.quantification.astock.service;

import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.entity.AstockQuote;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 全市场扫描的展示层：把行情、财务、分红三份数据拼成后台表格的一行。
 *
 * <p><b>为什么要单独一层</b>：{@link AstockQuoteService#scan} 只负责"行情 + 股息率"，
 * 但后台需要一眼看到 ROE、毛利率、资产负债率、最近一次分红这些核心财务数据。
 * 这里按页批量拼装（一页 50 只 → 3 次批量查询），不逐只查库。
 *
 * <p><b>一个必须说清的事实</b>：财务数据只对"候选股"采集过（股息率 ≥ 出池线、在池、或有未确认事件），
 * 不是全市场 5000 只都有。所以低股息率的股票财务列会是空的 —— 这不是 bug，是采集成本决定的。
 */
@Service
public class AstockScanService {

    private final AstockQuoteService quoteService;

    private final AstockFinancialService financialService;

    private final AstockDividendService dividendService;

    public AstockScanService(AstockQuoteService quoteService,
                             AstockFinancialService financialService,
                             AstockDividendService dividendService) {
        this.quoteService = quoteService;
        this.financialService = financialService;
        this.dividendService = dividendService;
    }

    /**
     * 一行扫描结果（行情 + 最新财务 + 最近一次分红）。
     *
     * @param stockCode        6 位代码
     * @param stockName        简称
     * @param close            11:30 价（元）
     * @param dividendYield    股息率（%）
     * @param dpsUsed          计算股息率用的 DPS（元/股）
     * @param totalMarketCap   总市值（元）
     * @param isSt             1 = ST
     * @param inPool           1 = 在池
     * @param reportPeriod     最新财务报告期（可能是季报）
     * @param roe              ROE（%，期间值）
     * @param grossMargin      毛利率（%）
     * @param debtRatio        资产负债率（%）
     * @param revenueYoy       营收同比（%）
     * @param netProfitYoy     净利同比（%）
     * @param netProfit        归母净利润（元）
     * @param deductedNetProfit 扣非归母净利润（元）
     * @param payoutPct        分红率（%，最近年报口径）
     * @param lastExDate       最近一次已实施分红的除权日
     * @param lastDpsPer10     最近一次分红的每 10 股派息（元）
     * @param lastPlanYear     最近一次分红对应的会计年度
     */
    public record ScanRow(String stockCode, String stockName, BigDecimal close,
                          BigDecimal dividendYield, BigDecimal dpsUsed, BigDecimal totalMarketCap,
                          int isSt, int inPool, LocalDate reportPeriod,
                          BigDecimal roe, BigDecimal grossMargin, BigDecimal debtRatio,
                          BigDecimal revenueYoy, BigDecimal netProfitYoy,
                          BigDecimal netProfit, BigDecimal deductedNetProfit,
                          BigDecimal payoutPct, LocalDate lastExDate,
                          BigDecimal lastDpsPer10, Integer lastPlanYear) {
    }

    /**
     * 扫描结果（分页）。
     *
     * @param tradeDate    交易日
     * @param total        当日行情覆盖股票数
     * @param withDividend 有可用分红的股票数
     * @param atLeastExit  股息率 ≥ 出池线的股票数
     * @param atLeastEntry 股息率 ≥ 入池线的股票数
     * @param minYield     本次筛选的股息率下限
     * @param matched      符合下限的总数（分页用）
     * @param page         当前页
     * @param size         每页条数
     * @param rows         明细
     */
    public record ScanResult(LocalDate tradeDate, int total, int withDividend, int atLeastExit,
                             int atLeastEntry, double minYield, int matched, int page, int size,
                             List<ScanRow> rows) {
    }

    /**
     * 扫描并拼装展示数据。
     *
     * @param tradeDate 交易日；null = 库里最近一个交易日
     * @param minYield  股息率下限（%）
     * @param page      页码（从 1 开始）
     * @param size      每页条数
     * @return 分页结果
     */
    public ScanResult scan(LocalDate tradeDate, double minYield, int page, int size) {
        AstockQuoteService.ScanResult base = quoteService.scan(tradeDate, minYield, page, size);
        List<AstockQuote> quotes = base.rows();
        if (quotes.isEmpty()) {
            return new ScanResult(base.tradeDate(), base.total(), base.withDividend(), base.atLeastExit(),
                    base.atLeastEntry(), base.minYield(), base.matched(), base.page(), base.size(), List.of());
        }
        List<String> codes = quotes.stream().map(AstockQuote::getStockCode).toList();
        Map<String, List<AstockFinancial>> financials = financialService.load(codes);
        Map<String, List<AstockDividend>> dividends = dividendService.loadFor(codes);

        List<ScanRow> rows = new ArrayList<>(quotes.size());
        for (AstockQuote quote : quotes) {
            AstockFinancial latest = financials.getOrDefault(quote.getStockCode(), List.of()).stream()
                    .filter(f -> f.getReportPeriod() != null)
                    .max(Comparator.comparing(AstockFinancial::getReportPeriod))
                    .orElse(null);
            List<AstockDividend> plans = dividends.getOrDefault(quote.getStockCode(), List.of());
            AstockDividend lastPaid = plans.stream()
                    .filter(d -> d.getExDate() != null && d.getDpsCash() != null
                            && d.getDpsCash().signum() > 0)
                    .max(Comparator.comparing(AstockDividend::getExDate))
                    .orElse(null);
            rows.add(new ScanRow(
                    quote.getStockCode(), quote.getStockName(), quote.getClose(),
                    quote.getDividendYield(), quote.getDpsUsed(), quote.getTotalMarketCap(),
                    quote.getIsSt() == null ? 0 : quote.getIsSt(),
                    quote.getInPool() == null ? 0 : quote.getInPool(),
                    latest == null ? null : latest.getReportPeriod(),
                    latest == null ? null : latest.getRoe(),
                    latest == null ? null : latest.getGrossMargin(),
                    latest == null ? null : latest.getDebtRatio(),
                    latest == null ? null : latest.getRevenueYoy(),
                    latest == null ? null : latest.getNetProfitYoy(),
                    latest == null ? null : latest.getNetProfit(),
                    latest == null ? null : latest.getDeductedNetProfit(),
                    payoutPct(plans),
                    lastPaid == null ? null : lastPaid.getExDate(),
                    lastPaid == null || lastPaid.getDpsCash() == null
                            ? null : lastPaid.getDpsCash().multiply(BigDecimal.TEN).setScale(2, RoundingMode.HALF_UP),
                    lastPaid == null ? null : lastPaid.getReportYear()));
        }
        return new ScanResult(base.tradeDate(), base.total(), base.withDividend(), base.atLeastExit(),
                base.atLeastEntry(), base.minYield(), base.matched(), base.page(), base.size(), rows);
    }

    /**
     * 分红率 = 最近年报的 DPS ÷ 该年报 EPS。
     *
     * <p>用分红记录里带的 EPS（东财年报方案里的基本每股收益），与规则引擎 A3 的口径一致。
     *
     * @param plans 该股票的分红记录
     * @return 分红率（%）；算不出来返回 null
     */
    private static BigDecimal payoutPct(List<AstockDividend> plans) {
        AstockDividend annual = plans.stream()
                .filter(d -> "ANNUAL".equals(d.getPlanType()) && d.getEps() != null
                        && d.getEps().signum() > 0 && d.getDpsCash() != null)
                .max(Comparator.comparing(d -> d.getReportYear() == null ? 0 : d.getReportYear(),
                        Comparator.naturalOrder()))
                .orElse(null);
        if (annual == null) {
            return null;
        }
        return annual.getDpsCash().multiply(BigDecimal.valueOf(100))
                .divide(annual.getEps(), 2, RoundingMode.HALF_UP);
    }
}
