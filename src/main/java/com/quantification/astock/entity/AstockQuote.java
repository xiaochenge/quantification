package com.quantification.astock.entity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 一条 A 股行情快照，对应表 {@code astock_quote}。
 *
 * <p><b>它是入池判定的触发器</b>：股息率 = {@code dpsUsed / close}，
 * 而财务准入是闸门（设计 3.1）。同一个交易日会存两行（11:30 / 15:00），
 * 推送只认 11:30 那一行 —— 你中午看完、下午开盘就能操作（设计 6.3）。
 */
public class AstockQuote {

    /** 主键。 */
    private Long id;

    /** 6 位股票代码。 */
    private String stockCode;

    /** 股票简称（含 ST/*ST 前缀）。 */
    private String stockName;

    /** 交易日（Asia/Shanghai）。 */
    private LocalDate tradeDate;

    /** 价格基准时点：11:30 = 上午收盘（推送用），15:00 = 全天收盘。 */
    private String priceTime;

    /** 成交价（元）；停牌当日为空。 */
    private BigDecimal close;

    /** 成交量（手）。 */
    private BigDecimal volume;

    /** 成交额（元）。 */
    private BigDecimal amount;

    /** 总市值（元），算「净现金 / 市值 ≥ 15%」加分项用。 */
    private BigDecimal totalMarketCap;

    /** 上市日期（规则 E3「上市不足 5 年」用）。 */
    private LocalDate listDate;

    /** 是否 ST/*ST（1=是），由简称前缀自动判定（规则 E1）。 */
    private Integer isSt;

    /** 本次算股息率用的 DPS（元/股，LF 口径：最近一个完整会计年度、已实施）。 */
    private BigDecimal dpsUsed;

    /** 股息率（%）= dpsUsed ÷ close × 100。 */
    private BigDecimal dividendYield;

    /** 当日判定后是否在池（1=在池），便于回溯。 */
    private Integer inPool;

    /** 落库时间。 */
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getStockCode() { return stockCode; }
    public void setStockCode(String stockCode) { this.stockCode = stockCode; }

    public String getStockName() { return stockName; }
    public void setStockName(String stockName) { this.stockName = stockName; }

    public LocalDate getTradeDate() { return tradeDate; }
    public void setTradeDate(LocalDate tradeDate) { this.tradeDate = tradeDate; }

    public String getPriceTime() { return priceTime; }
    public void setPriceTime(String priceTime) { this.priceTime = priceTime; }

    public BigDecimal getClose() { return close; }
    public void setClose(BigDecimal close) { this.close = close; }

    public BigDecimal getVolume() { return volume; }
    public void setVolume(BigDecimal volume) { this.volume = volume; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public BigDecimal getTotalMarketCap() { return totalMarketCap; }
    public void setTotalMarketCap(BigDecimal totalMarketCap) { this.totalMarketCap = totalMarketCap; }

    public LocalDate getListDate() { return listDate; }
    public void setListDate(LocalDate listDate) { this.listDate = listDate; }

    public Integer getIsSt() { return isSt; }
    public void setIsSt(Integer isSt) { this.isSt = isSt; }

    public BigDecimal getDpsUsed() { return dpsUsed; }
    public void setDpsUsed(BigDecimal dpsUsed) { this.dpsUsed = dpsUsed; }

    public BigDecimal getDividendYield() { return dividendYield; }
    public void setDividendYield(BigDecimal dividendYield) { this.dividendYield = dividendYield; }

    public Integer getInPool() { return inPool; }
    public void setInPool(Integer inPool) { this.inPool = inPool; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
