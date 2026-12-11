package com.quantification.astock.service;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.client.AstockEastMoneyClient;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.mapper.AstockFinancialMapper;
import com.quantification.astock.model.AstockRawRows.BalanceRow;
import com.quantification.astock.model.AstockRawRows.CashflowRow;
import com.quantification.astock.model.AstockRawRows.IndicatorRow;
import com.quantification.astock.model.AstockRawRows.IncomeRow;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 财务快照的采集、合并与落库（表 {@code astock_financial}）。
 *
 * <p><b>为什么按需拉</b>：设计 9.1 说"每天请求 &lt; 100 次"，那是稳态。
 * 全市场 5000+ 只逐只拉三张表 = 1.5 万次请求，必须避免。做法是：
 * 只有"可能进池"的股票（股息率 ≥ 出池门槛，或在池、或有未确认事件）才拉财务，
 * 且同一报告期只拉一次（落库后当缓存用，重启不丢）。
 *
 * <p><b>三张表合并</b>：主要指标（利润表/比率）+ 资产负债表（现金、商誉、有息负债）
 * + 现金流量表（OCF、capex）按报告期拼成一条 {@code AstockFinancial}。
 */
@Service
public class AstockFinancialService {

    private static final Logger log = LoggerFactory.getLogger(AstockFinancialService.class);

    /**
     * 兜底重拉窗口（天）。
     *
     * <p>新报告的发现由 {@link #probeLatestReport} 每天轻量探测负责（2KB/只），
     * 这里只兜住两种情况：① 探测接口临时不可用；② 财报更正/重述（报告期没变、数字变了）。
     * 所以窗口可以放长到 180 天，不必每 100 天把所有股票重拉一遍。
     */
    private static final int STALE_DAYS = 180;

    /** 一条完整财务序列至少该有的报告期数（约 5 年年报 + 若干季报）；低于它视为数据不完整。 */
    private static final int MIN_PERIODS = 10;

    /**
     * 深度历史回看年数（6）：够「同报告期 4 年同比」（最新 + 前 3 年）和「5 年年报累计」，
     * 又不至于把十年前的报告期灌进库。
     */
    private static final int HISTORY_YEARS = 6;

    /** 财务数据访问。 */
    private final AstockFinancialMapper financialMapper;

    /** 东财客户端。 */
    private final AstockEastMoneyClient client;

    /** 模块参数（单轮最多拉多少只）。 */
    private final AstockProperties properties;

    public AstockFinancialService(AstockFinancialMapper financialMapper, AstockEastMoneyClient client,
                                  AstockProperties properties) {
        this.financialMapper = financialMapper;
        this.client = client;
        this.properties = properties;
    }

    /**
     * 批量载入若干股票的全部财务快照。
     *
     * @param stockCodes 股票代码
     * @return 股票代码 → 该股票全部报告期（报告期倒序）；没有数据的股票不在 Map 里
     */
    public Map<String, List<AstockFinancial>> load(List<String> stockCodes) {
        Map<String, List<AstockFinancial>> result = new HashMap<>();
        if (stockCodes.isEmpty()) {
            return result;
        }
        // 分批查，避免 IN 里塞几千个代码
        for (int from = 0; from < stockCodes.size(); from += 500) {
            List<String> batch = stockCodes.subList(from, Math.min(from + 500, stockCodes.size()));
            for (AstockFinancial row : financialMapper.findByStocks(batch)) {
                result.computeIfAbsent(row.getStockCode(), k -> new ArrayList<>()).add(row);
            }
        }
        return result;
    }

    /**
     * 判断缓存是否需要刷新。
     *
     * <p>两个条件任一满足就刷：
     * <ul>
     *   <li>最新报告期距今超过 {@link #STALE_DAYS} 天（新财报要披露了）；</li>
     *   <li>报告期条数少于 {@link #MIN_PERIODS}（数据不完整 —— 2026-12-01 踩过：
     *       指标接口只取了年报窗口的 2 期，B1"5 年累计"永远失败，全市场零入池）。</li>
     * </ul>
     *
     * @param cached 已缓存的报告期（报告期倒序），可为空
     * @param today  今天
     * @return true = 需要重新拉取
     */
    public boolean needsRefresh(List<AstockFinancial> cached, LocalDate today) {
        if (cached == null || cached.isEmpty()) {
            return true;
        }
        if (cached.size() < MIN_PERIODS) {
            return true;
        }
        LocalDate latest = cached.get(0).getReportPeriod();
        return latest == null || ChronoUnit.DAYS.between(latest, today) > STALE_DAYS;
    }

    /**
     * 轻量探测这只股票的最新报告期（财报可能提前披露，不能等到法定截止日才查）。
     *
     * @param stockCode 6 位代码
     * @return 最新报告期；接口没数据或调用失败时返回 null（调用方退回 {@link #needsRefresh} 兜底）
     */
    public LocalDate probeLatestReport(String stockCode) {
        try {
            AstockEastMoneyClient.LatestReport latest = client.fetchLatestReport(stockCode);
            return latest == null ? null : latest.reportPeriod();
        } catch (RuntimeException e) {
            log.warn("探测 {} 最新报告期失败，退回按时间兜底：{}", stockCode, e.getMessage());
            return null;
        }
    }

    /**
     * 探测到的报告期是否比库里已缓存的更新。
     *
     * @param cached      已缓存的报告期（报告期倒序）
     * @param probePeriod 探测到的最新报告期
     * @return true = 有更新的报告，需要拉详情
     */
    public boolean hasNewerReport(List<AstockFinancial> cached, LocalDate probePeriod) {
        if (probePeriod == null) {
            return false;
        }
        if (cached == null || cached.isEmpty()) {
            return true;
        }
        // 不能假设调用方给的顺序：取最大报告期，否则列表未排序时会天天判"有新报告"、白拉接口
        LocalDate latest = cached.stream()
                .map(AstockFinancial::getReportPeriod)
                .filter(java.util.Objects::nonNull)
                .max(Comparator.naturalOrder())
                .orElse(null);
        return latest == null || probePeriod.isAfter(latest);
    }

    /**
     * 拉一只股票的财务并落库（三张表按报告期合并）。
     *
     * @param stockCode 6 位代码
     * @param cached    已缓存的报告期（用于判断版本号是否要递增），可为空
     * @return 落库的报告期数
     */
    public int fetchAndSave(String stockCode, List<AstockFinancial> cached) {
        List<IndicatorRow> indicators = client.fetchIndicators(stockCode);
        if (indicators.isEmpty()) {
            throw new com.quantification.astock.client.AstockDataException("主要指标为空：" + stockCode);
        }
        Map<LocalDate, BalanceRow> balances = client.fetchBalanceSheets(stockCode).stream()
                .collect(Collectors.toMap(BalanceRow::reportPeriod, b -> b, (a, b) -> a));
        Map<LocalDate, CashflowRow> cashflows = client.fetchCashflows(stockCode).stream()
                .collect(Collectors.toMap(CashflowRow::reportPeriod, c -> c, (a, b) -> a));
        Map<LocalDate, IncomeRow> incomes = client.fetchIncomeStatements(stockCode).stream()
                .collect(Collectors.toMap(IncomeRow::reportPeriod, i -> i, (a, b) -> a));
        Map<LocalDate, IndicatorRow> indicatorByPeriod = indicators.stream()
                .collect(Collectors.toMap(IndicatorRow::reportPeriod, i -> i, (a, b) -> a));

        // 报告期集合 = 指标接口 ∪ 利润表（限最近 HISTORY_YEARS 年）。
        // 为什么要并利润表：指标接口每种 type 只给 9 期，D3「同报告期 4 年同比」拿不到 3 年前的数；
        // 利润表接口一次给 40+ 期，补的就是这段深度。
        LocalDate newest = indicators.stream().map(IndicatorRow::reportPeriod)
                .max(Comparator.naturalOrder()).orElseThrow();
        LocalDate cutoff = newest.minusYears(HISTORY_YEARS);
        Set<LocalDate> periods = new TreeSet<>(Comparator.reverseOrder());
        indicators.forEach(indicator -> periods.add(indicator.reportPeriod()));
        incomes.keySet().stream()
                .filter(period -> !period.isBefore(cutoff))
                .forEach(periods::add);

        Map<LocalDate, AstockFinancial> cachedByPeriod = new HashMap<>();
        if (cached != null) {
            for (AstockFinancial row : cached) {
                cachedByPeriod.putIfAbsent(row.getReportPeriod(), row);
            }
        }

        int written = 0;
        for (LocalDate period : periods) {
            AstockFinancial entity = merge(stockCode, period, indicatorByPeriod.get(period),
                    balances.get(period), cashflows.get(period), incomes.get(period));
            AstockFinancial old = cachedByPeriod.get(period);
            if (old == null) {
                entity.setDataVersion(1);
            } else if (old.getAnnounceDate() != null && entity.getAnnounceDate() != null
                    && !old.getAnnounceDate().equals(entity.getAnnounceDate())) {
                // 公告日变了 = 财报更正/重述，追加新版本，旧版本留着复现
                entity.setDataVersion(financialMapper.maxVersion(stockCode, period) + 1);
            } else {
                entity.setDataVersion(old.getDataVersion() == null ? 1 : old.getDataVersion());
            }
            financialMapper.upsert(entity);
            written++;
        }
        return written;
    }

    /**
     * 把三张表合并成一条快照。
     *
     * <p>字段口径：
     * <ul>
     *   <li>营收/净利/OCF 都是累计值，直接用；</li>
     *   <li>EBIT = 每股 EBIT × 总股本（总股本来自资产负债表）；</li>
     *   <li>有息负债由资产负债表 7 个科目加总（见客户端注释）；</li>
     *   <li>OCF 优先用现金流量表，缺失时留空（不猜）。</li>
     * </ul>
     */
    static AstockFinancial merge(String stockCode, LocalDate period, IndicatorRow indicator,
                                         BalanceRow balance, CashflowRow cashflow, IncomeRow income) {
        AstockFinancial entity = new AstockFinancial();
        entity.setStockCode(stockCode);
        entity.setReportPeriod(period);
        entity.setReportType(indicator != null ? indicator.reportType() : reportTypeOf(period));
        entity.setAnnounceDate(indicator != null
                ? indicator.announceDate()
                : (income == null ? null : income.announceDate()));

        // 指标接口覆盖到的报告期以它为准（它有毛利率/ROE 等比率）；
        // 覆盖不到的老报告期用利润表补营收/净利/扣非 —— 只要够 D3 做同报告期同比就行。
        if (indicator != null) {
            entity.setRevenue(indicator.revenue());
            entity.setRevenueYoy(indicator.revenueYoy());
            entity.setNetProfit(indicator.netProfit());
            entity.setNetProfitYoy(indicator.netProfitYoy());
            entity.setDeductedNetProfit(indicator.deductedNetProfit());
            entity.setGrossMargin(indicator.grossMargin());
            entity.setRoe(indicator.roe());
            entity.setOcfToNetProfit(indicator.ocfToNetProfit());
            entity.setDebtRatio(indicator.debtRatio());
        }
        if (income != null) {
            if (entity.getRevenue() == null) {
                entity.setRevenue(income.revenue());
            }
            if (entity.getNetProfit() == null) {
                entity.setNetProfit(income.parentNetProfit());
            }
            if (entity.getDeductedNetProfit() == null) {
                entity.setDeductedNetProfit(income.deductedNetProfit());
            }
        }
        entity.setOcf(cashflow == null ? null : cashflow.ocf());
        entity.setCapex(cashflow == null ? null : cashflow.capex());

        if (balance != null) {
            entity.setCash(balance.cash());
            entity.setAccountsRece(balance.accountsRece());
            entity.setAccountsReceYoy(balance.accountsReceYoy());
            entity.setInventory(balance.inventory());
            entity.setInventoryYoy(balance.inventoryYoy());
            entity.setGoodwill(balance.goodwill());
            entity.setTotalAssets(balance.totalAssets());
            entity.setTotalLiabilities(balance.totalLiabilities());
            entity.setEquity(balance.equity());
            entity.setShareCapital(balance.shareCapital());
            entity.setParentRetainedEarnings(balance.retainedEarnings());
            entity.setInterestBearingDebt(balance.interestBearingDebt());
            entity.setAuditOpinion(balance.auditOpinion());
            // indicator 可能为 null：利润表接口能覆盖到更老的报告期，那些期没有比率指标（EBIT 也就没有）
            if (indicator != null && indicator.ebitPerShare() != null && balance.shareCapital() != null) {
                entity.setEbit(indicator.ebitPerShare().multiply(balance.shareCapital()));
            }
        }
        return entity;
    }

    /** 报告期月份 → 报告类型（指标接口覆盖不到的老报告期用）。 */
    private static String reportTypeOf(LocalDate period) {
        return switch (period.getMonthValue()) {
            case 3 -> "一季报";
            case 6 -> "中报";
            case 9 -> "三季报";
            case 12 -> "年报";
            default -> "其他";
        };
    }

    /**
     * 单轮最多拉几只（冷启动保护）：超出的股票本轮留到下轮，
     * 避免第一次上线就对着 5000 只股票打 1.5 万次请求。
     *
     * @return 上限
     */
    public int maxFetchPerRun() {
        return Math.max(0, properties.maxFinancialFetchPerRun());
    }

    /** 记录一条"本轮拉取被截断"的提示（由任务层打日志，这里只提供日志器复用）。 */
    public void warnTruncated(int skipped) {
        log.warn("本轮财务拉取达到上限，{} 只股票留到下一轮（astock.max-financial-fetch-per-run）", skipped);
    }
}
