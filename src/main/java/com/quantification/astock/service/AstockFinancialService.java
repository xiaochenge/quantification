package com.quantification.astock.service;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.client.AstockEastMoneyClient;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.mapper.AstockFinancialMapper;
import com.quantification.astock.model.AstockRawRows.BalanceRow;
import com.quantification.astock.model.AstockRawRows.CashflowRow;
import com.quantification.astock.model.AstockRawRows.IndicatorRow;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    /** 缓存超过这么多天就认为可能有新报告期，需要重拉（季报 4/8/10 月底披露）。 */
    private static final int STALE_DAYS = 100;

    /** 一条完整财务序列至少该有的报告期数（约 5 年年报 + 若干季报）；低于它视为数据不完整。 */
    private static final int MIN_PERIODS = 10;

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

        Map<LocalDate, AstockFinancial> cachedByPeriod = new HashMap<>();
        if (cached != null) {
            for (AstockFinancial row : cached) {
                cachedByPeriod.putIfAbsent(row.getReportPeriod(), row);
            }
        }

        int written = 0;
        for (IndicatorRow indicator : indicators) {
            LocalDate period = indicator.reportPeriod();
            AstockFinancial entity = merge(stockCode, indicator, balances.get(period), cashflows.get(period));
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
    private static AstockFinancial merge(String stockCode, IndicatorRow indicator, BalanceRow balance,
                                          CashflowRow cashflow) {
        AstockFinancial entity = new AstockFinancial();
        entity.setStockCode(stockCode);
        entity.setReportPeriod(indicator.reportPeriod());
        entity.setReportType(indicator.reportType());
        entity.setAnnounceDate(indicator.announceDate());
        entity.setRevenue(indicator.revenue());
        entity.setRevenueYoy(indicator.revenueYoy());
        entity.setNetProfit(indicator.netProfit());
        entity.setNetProfitYoy(indicator.netProfitYoy());
        entity.setDeductedNetProfit(indicator.deductedNetProfit());
        entity.setGrossMargin(indicator.grossMargin());
        entity.setRoe(indicator.roe());
        entity.setOcfToNetProfit(indicator.ocfToNetProfit());
        entity.setDebtRatio(indicator.debtRatio());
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
            if (indicator.ebitPerShare() != null && balance.shareCapital() != null) {
                entity.setEbit(indicator.ebitPerShare().multiply(balance.shareCapital()));
            }
        }
        return entity;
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
