package com.quantification.astock.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 一条池子事件，对应表 {@code astock_pool_event}。
 *
 * <p><b>只追加，不改历史</b>：每只股票的「当前状态」= 它最新的一条事件（设计 6.1）。
 * 状态机只有两个属性：是否在池、当前状态是否已确认。
 * 「确认」只对当前这一次状态有效 —— 状态一变就重新回到"每天推到你确认"，
 * 不存在"永久静默这只股票"。
 *
 * <p><b>出池必须分三类原因</b>（设计 6.2）：只写"已出池"你分不清是
 * "涨了不划算"还是"公司变坏了"；分红下调最危险，优先级最高。
 */
public class AstockPoolEvent {

    /** 主键。 */
    private Long id;

    /** 6 位股票代码。 */
    private String stockCode;

    /** 股票简称。 */
    private String stockName;

    /** 事件类型：ENTER = 入池，EXIT = 出池。 */
    private String eventType;

    /** 原因大类：PRICE / DIVIDEND / FINANCIAL（见 {@code AstockReasonType}）。 */
    private String reasonType;

    /** 具体原因码，如 A1_DIVIDEND_STREAK、D1_GROSS_MARGIN_DECLINE、YIELD_BELOW_EXIT、ENTER_QUALIFIED。 */
    private String reasonCode;

    /** 人读原因，如「D1 毛利率 3 年累计下滑 6.05pct（阈值 5）」。 */
    private String reasonDetail;

    /** 事件时点股息率（%）。 */
    private BigDecimal dividendYield;

    /** 事件时点价格（元，11:30 收盘价）。 */
    private BigDecimal price;

    /** 事件生成时间（Asia/Shanghai）。 */
    private LocalDateTime eventTime;

    /** 是否已在后台点「已接收」（1=已确认，从推送中消失）。 */
    private Integer confirmed;

    /** 确认时间。 */
    private LocalDateTime confirmedAt;

    /** 已接收后的重新提醒日期（到期重新推送；null = 按全局复推周期）。 */
    private java.time.LocalDate snoozeUntil;

    /** 落库时间。 */
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getStockCode() { return stockCode; }
    public void setStockCode(String stockCode) { this.stockCode = stockCode; }

    public String getStockName() { return stockName; }
    public void setStockName(String stockName) { this.stockName = stockName; }

    public String getEventType() { return eventType; }
    public void setEventType(String eventType) { this.eventType = eventType; }

    public String getReasonType() { return reasonType; }
    public void setReasonType(String reasonType) { this.reasonType = reasonType; }

    public String getReasonCode() { return reasonCode; }
    public void setReasonCode(String reasonCode) { this.reasonCode = reasonCode; }

    public String getReasonDetail() { return reasonDetail; }
    public void setReasonDetail(String reasonDetail) { this.reasonDetail = reasonDetail; }

    public BigDecimal getDividendYield() { return dividendYield; }
    public void setDividendYield(BigDecimal dividendYield) { this.dividendYield = dividendYield; }

    public BigDecimal getPrice() { return price; }
    public void setPrice(BigDecimal price) { this.price = price; }

    public LocalDateTime getEventTime() { return eventTime; }
    public void setEventTime(LocalDateTime eventTime) { this.eventTime = eventTime; }

    public Integer getConfirmed() { return confirmed; }
    public void setConfirmed(Integer confirmed) { this.confirmed = confirmed; }

    public LocalDateTime getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(LocalDateTime confirmedAt) { this.confirmedAt = confirmedAt; }

    public java.time.LocalDate getSnoozeUntil() { return snoozeUntil; }
    public void setSnoozeUntil(java.time.LocalDate snoozeUntil) { this.snoozeUntil = snoozeUntil; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
