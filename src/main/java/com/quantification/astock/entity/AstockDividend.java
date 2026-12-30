package com.quantification.astock.entity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 一条 A 股分红记录，对应表 {@code astock_dividend}。
 *
 * <p><b>口径（设计第 2.1 节，改之前先看文档）</b>：
 * <ul>
 *   <li>DPS 是<b>税前每股现金分红</b>：公告「每 10 股派 X 元（含税）」→ {@code dpsCash = X / 10}；</li>
 *   <li>送股、转增<b>不计入</b> DPS，只记录在 {@code bonusShare10} 里用于判断"高送转充数"；</li>
 *   <li>一年多次分红（中期 + 年度）按会计年度累加，唯一键用 {@code planType} 区分。</li>
 * </ul>
 *
 * <p>比率类字段一律存<b>百分数</b>：{@code 93.2} 表示 93.2%。
 */
public class AstockDividend {

    /** 主键。 */
    private Long id;

    /** 6 位股票代码，如 002884。 */
    private String stockCode;

    /** 股票简称（冗余，便于排查）。 */
    private String stockName;

    /** 分红对应的会计年度（取报告期年份），如 2025。 */
    private Integer reportYear;

    /** 报告期，如 2025-12-31（年报）或 2025-06-30（中期）。 */
    private LocalDate reportPeriod;

    /** 方案类型：ANNUAL=年报方案，INTERIM=中期方案。同一会计年度可能有两条。 */
    private String planType;

    /** 每股现金分红（税前，元/股）= 每 10 股派息 ÷ 10。0 表示本报告期不派现。 */
    private BigDecimal dpsCash;

    /** 每 10 股送转股数（送股 + 转增），0 表示纯现金。 */
    private BigDecimal bonusShare10;

    /** 该年度基本每股收益（元/股），算分红率用。 */
    private BigDecimal eps;

    /** 分红率（%）= DPS ÷ 该年度 EPS × 100。 */
    private BigDecimal payoutRatio;

    /** 现金分红占分配方案比例（%）：现金 ÷（现金 + 送转按 1 元面值折算）；分母不是利润，100 = 纯现金。 */
    private BigDecimal cashShareRatio;

    /** 现金分红总额（元），算「分红 / 自由现金流」用。 */
    private BigDecimal totalCashDividend;

    /** 方案进度（东财原文），如「实施分配」「董事会预案」。 */
    private String planStatus;

    /** 预案公告日。 */
    private LocalDate planNoticeDate;

    /** 除权除息日。当日 ±3 个交易日内该股状态冻结（设计 6.4）。 */
    private LocalDate exDate;

    /** 实施完成时间；NULL 表示尚未实施（预案阶段，不能用来算股息率）。 */
    private LocalDateTime implementedAt;

    /** 数据版本号：同一报告期方案更正时递增，保留历史。 */
    private Integer dataVersion;

    /** 落库时间。 */
    private LocalDateTime createdAt;

    /** 最后更新时间。 */
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getStockCode() { return stockCode; }
    public void setStockCode(String stockCode) { this.stockCode = stockCode; }

    public String getStockName() { return stockName; }
    public void setStockName(String stockName) { this.stockName = stockName; }

    public Integer getReportYear() { return reportYear; }
    public void setReportYear(Integer reportYear) { this.reportYear = reportYear; }

    public LocalDate getReportPeriod() { return reportPeriod; }
    public void setReportPeriod(LocalDate reportPeriod) { this.reportPeriod = reportPeriod; }

    public String getPlanType() { return planType; }
    public void setPlanType(String planType) { this.planType = planType; }

    public BigDecimal getDpsCash() { return dpsCash; }
    public void setDpsCash(BigDecimal dpsCash) { this.dpsCash = dpsCash; }

    public BigDecimal getBonusShare10() { return bonusShare10; }
    public void setBonusShare10(BigDecimal bonusShare10) { this.bonusShare10 = bonusShare10; }

    public BigDecimal getEps() { return eps; }
    public void setEps(BigDecimal eps) { this.eps = eps; }

    public BigDecimal getPayoutRatio() { return payoutRatio; }
    public void setPayoutRatio(BigDecimal payoutRatio) { this.payoutRatio = payoutRatio; }

    public BigDecimal getCashShareRatio() { return cashShareRatio; }
    public void setCashShareRatio(BigDecimal cashShareRatio) { this.cashShareRatio = cashShareRatio; }

    public BigDecimal getTotalCashDividend() { return totalCashDividend; }
    public void setTotalCashDividend(BigDecimal totalCashDividend) { this.totalCashDividend = totalCashDividend; }

    public String getPlanStatus() { return planStatus; }
    public void setPlanStatus(String planStatus) { this.planStatus = planStatus; }

    public LocalDate getPlanNoticeDate() { return planNoticeDate; }
    public void setPlanNoticeDate(LocalDate planNoticeDate) { this.planNoticeDate = planNoticeDate; }

    public LocalDate getExDate() { return exDate; }
    public void setExDate(LocalDate exDate) { this.exDate = exDate; }

    public LocalDateTime getImplementedAt() { return implementedAt; }
    public void setImplementedAt(LocalDateTime implementedAt) { this.implementedAt = implementedAt; }

    public Integer getDataVersion() { return dataVersion; }
    public void setDataVersion(Integer dataVersion) { this.dataVersion = dataVersion; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
