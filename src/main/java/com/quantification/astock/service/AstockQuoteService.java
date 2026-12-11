package com.quantification.astock.service;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.client.AstockEastMoneyClient;
import com.quantification.astock.entity.AstockQuote;
import com.quantification.astock.mapper.AstockQuoteMapper;
import com.quantification.astock.model.AstockRawRows.QuoteSnapshot;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 行情采集与股息率计算（表 {@code astock_quote}）。
 *
 * <p>股息率 = 当日价格对应的「DPS ÷ 价格」。DPS 用 LF 口径（最近一个完整会计年度、已实施），
 * 价格用 <b>11:30 上午收盘价</b> —— 你中午看完邮件、下午开盘就能操作。
 *
 * <p>停牌股（价格为空）当天不产生快照、也不参与判定；这也是设计里"停牌日不重算、不推该股"的落点。
 */
@Service
public class AstockQuoteService {

    private static final Logger log = LoggerFactory.getLogger(AstockQuoteService.class);

    /** 批量写库的行数：一次 500 行，5000 只约 11 次往返（逐只写会慢到不可用）。 */
    private static final int BATCH_SIZE = 500;

    /** 行情数据访问。 */
    private final AstockQuoteMapper quoteMapper;

    /** 东财客户端。 */
    private final AstockEastMoneyClient client;

    /** 模块参数。 */
    private final AstockProperties properties;

    public AstockQuoteService(AstockQuoteMapper quoteMapper, AstockEastMoneyClient client,
                              AstockProperties properties) {
        this.quoteMapper = quoteMapper;
        this.client = client;
        this.properties = properties;
    }

    /**
     * 拉全市场行情、算股息率并批量落库。
     *
     * @param tradeDate 交易日
     * @param lfDps     股票代码 → LF DPS（元/股）；不在 Map 里的视为"没有可用分红"，股息率留空
     * @return 落库的行情条数
     */
    public int refresh(LocalDate tradeDate, Map<String, BigDecimal> lfDps) {
        List<QuoteSnapshot> snapshots = client.fetchQuotes();
        List<AstockQuote> rows = new ArrayList<>(snapshots.size());
        int suspended = 0;
        for (QuoteSnapshot snapshot : snapshots) {
            BigDecimal close = snapshot.close();
            if (close == null || close.signum() <= 0) {
                // 停牌：没有有效价格，当天不算股息率
                suspended++;
                continue;
            }
            AstockQuote quote = new AstockQuote();
            quote.setStockCode(snapshot.stockCode());
            quote.setStockName(snapshot.stockName());
            quote.setTradeDate(tradeDate);
            quote.setPriceTime(properties.priceTime());
            quote.setClose(close);
            quote.setVolume(snapshot.volume());
            quote.setAmount(snapshot.amount());
            quote.setTotalMarketCap(snapshot.marketCap());
            quote.setListDate(snapshot.listDate());
            quote.setIsSt(isSt(snapshot.stockName()) ? 1 : 0);
            BigDecimal dps = lfDps.get(snapshot.stockCode());
            if (dps != null && dps.signum() > 0) {
                quote.setDpsUsed(dps);
                quote.setDividendYield(dps.multiply(BigDecimal.valueOf(100))
                        .divide(close, 2, RoundingMode.HALF_UP));
            }
            quote.setInPool(0);
            rows.add(quote);
        }
        for (int from = 0; from < rows.size(); from += BATCH_SIZE) {
            List<AstockQuote> batch = rows.subList(from, Math.min(from + BATCH_SIZE, rows.size()));
            quoteMapper.upsertBatch(batch);
        }
        log.info("行情落库 {} 只（停牌 {} 只跳过）", rows.size(), suspended);
        return rows.size();
    }

    /**
     * 查某日某时点的行情（推送前复核用）。
     *
     * @param tradeDate 交易日
     * @return 行情列表
     */
    public List<AstockQuote> daily(LocalDate tradeDate) {
        return quoteMapper.findDaily(tradeDate, properties.priceTime());
    }

    /**
     * 查股息率不低于阈值的行情（候选集）。
     *
     * @param tradeDate   交易日
     * @param minYieldPct 门槛（百分数）
     * @return 行情列表（股息率降序）
     */
    public List<AstockQuote> atLeastYield(LocalDate tradeDate, double minYieldPct) {
        return quoteMapper.findYieldAtLeast(tradeDate, properties.priceTime(),
                BigDecimal.valueOf(minYieldPct));
    }

    /**
     * 把当日池子构成写到行情表（回溯用）。
     *
     * @param tradeDate  交易日
     * @param inPoolCodes 在池股票
     */
    public void markPool(LocalDate tradeDate, List<String> inPoolCodes) {
        quoteMapper.clearInPool(tradeDate, properties.priceTime());
        if (!inPoolCodes.isEmpty()) {
            quoteMapper.markInPool(tradeDate, properties.priceTime(), inPoolCodes);
        }
    }

    /**
     * 一次"全市场扫描"的结果（后台可视化用，只读）。
     *
     * <p>它是<b>行情层</b>的全市场覆盖：5000+ 只都拉了行情、都算了股息率，
     * 但**财务准入只对候选算过**（见 {@code AstockFinancialService} 的按需拉取）。
     * 所以表里"股息率很高但没在池"的股票，可能是财务没通过，也可能只是还没评估 ——
     * 这也是设计 3.1 的意思：财务准入是闸门，股息率只是触发器。
     *
     * @param tradeDate    交易日（库里没数据时为 null）
     * @param total        当日行情条数（≈ 沪深 A 股只数）
     * @param withDividend 其中有股息率的只数（有可用分红的）
     * @param atLeastExit  股息率 ≥ 出池线的只数
     * @param atLeastEntry 股息率 ≥ 入池线的只数
     * @param minYield     本次查询的股息率下限（%）
     * @param rows         按股息率降序的明细
     */
    public record ScanResult(LocalDate tradeDate,
                             int total,
                             int withDividend,
                             int atLeastExit,
                             int atLeastEntry,
                             double minYield,
                             int matched,
                             int page,
                             int size,
                             List<AstockQuote> rows) {
    }

    /**
     * 全市场扫描（后台页面用）：统计 + 按股息率降序的明细。
     *
     * @param tradeDate   交易日；null = 库里最近一个交易日
     * @param minYieldPct 股息率下限（%），0 = 只要有分红
     * @param limit       明细条数上限
     * @return 扫描结果；库里没有数据时 tradeDate 为 null、列表为空
     */
    public ScanResult scan(LocalDate tradeDate, double minYieldPct, int page, int size) {
        String priceTime = properties.priceTime();
        LocalDate day = tradeDate == null ? quoteMapper.findLatestTradeDate(priceTime) : tradeDate;
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 200);
        if (day == null) {
            return new ScanResult(null, 0, 0, 0, 0, minYieldPct, 0, safePage, safeSize, List.of());
        }
        BigDecimal floor = BigDecimal.valueOf(minYieldPct);
        // 分页在 SQL 里做：一次只取一页，页面渲染量从几百行降到几十行（2026-12-11 后台卡顿）
        int matched = quoteMapper.countYieldAtLeast(day, priceTime, floor);
        int offset = (safePage - 1) * safeSize;
        return new ScanResult(
                day,
                quoteMapper.countDaily(day, priceTime),
                quoteMapper.countWithDividend(day, priceTime),
                quoteMapper.countYieldAtLeast(day, priceTime, BigDecimal.valueOf(properties.exitYield())),
                quoteMapper.countYieldAtLeast(day, priceTime, BigDecimal.valueOf(properties.entryYield())),
                minYieldPct,
                matched,
                safePage,
                safeSize,
                quoteMapper.findTopYield(day, priceTime, floor, safeSize, offset));
    }

    /** 简称是否 ST/*ST。 */
    static boolean isSt(String stockName) {
        return stockName != null && stockName.toUpperCase().contains("ST");
    }
}
