package com.quantification.astock.entity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 一条 A 股财务快照，对应表 {@code astock_financial}。
 *
 * <p><b>为什么版本化</b>：财报会更正/重述。如果不留旧版本，就无法复现
 * 「当时为什么把这只票判进池子」，事后复盘会变成罗生门。
 * 同一 (股票, 报告期) 出现新公告日或数据变化时 {@code dataVersion} 递增。
 *
 * <p><b>口径（设计 2.2 节）</b>：
 * <ul>
 *   <li>营收 / 净利 / OCF 都是<b>累计值</b>（年初至今），不是单季值；</li>
 *   <li>同比 = 与<b>去年同期</b>比（2026Q3 vs 2025Q3），不是与上一期比；</li>
 *   <li>ROE 是<b>期间值</b>，季报的 ROE 不能和年报直接比大小；</li>
 *   <li>所有比率类字段是<b>百分数</b>：{@code 31.86} 表示 31.86%。</li>
 * </ul>
 */
public class AstockFinancial {

    /** 主键。 */
    private Long id;

    /** 6 位股票代码。 */
    private String stockCode;

    /** 报告期，如 2026-09-30。 */
    private LocalDate reportPeriod;

    /** 报告类型：一季报 / 中报 / 三季报 / 年报。 */
    private String reportType;

    /** 公告日，用来判断是否"新披露"。 */
    private LocalDate announceDate;

    /** 数据版本号：同一报告期更正后递增，历史版本保留。 */
    private Integer dataVersion;

    /** 营业收入（元，累计值）。 */
    private BigDecimal revenue;

    /** 营业收入同比（%）。 */
    private BigDecimal revenueYoy;

    /** 归母净利润（元，累计值）。 */
    private BigDecimal netProfit;

    /** 归母净利润同比（%），与去年同期比。 */
    private BigDecimal netProfitYoy;

    /** 扣非归母净利润（元，累计值）。 */
    private BigDecimal deductedNetProfit;

    /** 经营活动现金流净额（元，累计值）。 */
    private BigDecimal ocf;

    /** 购建固定资产/无形资产等支付的现金（元，累计值），算自由现金流用。 */
    private BigDecimal capex;

    /** 销售毛利率（%）。 */
    private BigDecimal grossMargin;

    /** 加权 ROE（%）。季报是期间值，不能与年报直接比。 */
    private BigDecimal roe;

    /** 经营现金流 / 净利润（倍数）：1.01 表示 1.01 倍。 */
    private BigDecimal ocfToNetProfit;

    /** 有息负债（元）= 短借 + 长借 + 应付债券 + 一年内到期非流动负债 + 租赁负债。 */
    private BigDecimal interestBearingDebt;

    /** 货币资金（元）。 */
    private BigDecimal cash;

    /** 应收账款（元）。 */
    private BigDecimal accountsRece;

    /** 应收账款同比（%）。 */
    private BigDecimal accountsReceYoy;

    /** 存货（元）。 */
    private BigDecimal inventory;

    /** 存货同比（%）。 */
    private BigDecimal inventoryYoy;

    /** 商誉（元）。 */
    private BigDecimal goodwill;

    /** 归母净资产（元）。 */
    private BigDecimal equity;

    /** 总资产（元）。 */
    private BigDecimal totalAssets;

    /** 总负债（元）。 */
    private BigDecimal totalLiabilities;

    /** 资产负债率（%）。 */
    private BigDecimal debtRatio;

    /** 息税前利润（元）。规则 C1 用它近似 EBITDA（见 C1 注释）。 */
    private BigDecimal ebit;

    /** 总股本（股），算分红总额 / 每股指标用。 */
    private BigDecimal shareCapital;

    /** 母公司未分配利润（元）。 */
    private BigDecimal parentRetainedEarnings;

    /** 审计意见类型；季报无审计意见时为 NULL（规则 E2 标记"未核验"）。 */
    private String auditOpinion;

    /** 落库时间。 */
    private LocalDateTime createdAt;

    /** 该报告期是否年报（12-31）。 */
    public boolean isAnnual() {
        return reportPeriod != null && reportPeriod.getMonthValue() == 12;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getStockCode() { return stockCode; }
    public void setStockCode(String stockCode) { this.stockCode = stockCode; }

    public LocalDate getReportPeriod() { return reportPeriod; }
    public void setReportPeriod(LocalDate reportPeriod) { this.reportPeriod = reportPeriod; }

    public String getReportType() { return reportType; }
    public void setReportType(String reportType) { this.reportType = reportType; }

    public LocalDate getAnnounceDate() { return announceDate; }
    public void setAnnounceDate(LocalDate announceDate) { this.announceDate = announceDate; }

    public Integer getDataVersion() { return dataVersion; }
    public void setDataVersion(Integer dataVersion) { this.dataVersion = dataVersion; }

    public BigDecimal getRevenue() { return revenue; }
    public void setRevenue(BigDecimal revenue) { this.revenue = revenue; }

    public BigDecimal getRevenueYoy() { return revenueYoy; }
    public void setRevenueYoy(BigDecimal revenueYoy) { this.revenueYoy = revenueYoy; }

    public BigDecimal getNetProfit() { return netProfit; }
    public void setNetProfit(BigDecimal netProfit) { this.netProfit = netProfit; }

    public BigDecimal getNetProfitYoy() { return netProfitYoy; }
    public void setNetProfitYoy(BigDecimal netProfitYoy) { this.netProfitYoy = netProfitYoy; }

    public BigDecimal getDeductedNetProfit() { return deductedNetProfit; }
    public void setDeductedNetProfit(BigDecimal deductedNetProfit) { this.deductedNetProfit = deductedNetProfit; }

    public BigDecimal getOcf() { return ocf; }
    public void setOcf(BigDecimal ocf) { this.ocf = ocf; }

    public BigDecimal getCapex() { return capex; }
    public void setCapex(BigDecimal capex) { this.capex = capex; }

    public BigDecimal getGrossMargin() { return grossMargin; }
    public void setGrossMargin(BigDecimal grossMargin) { this.grossMargin = grossMargin; }

    public BigDecimal getRoe() { return roe; }
    public void setRoe(BigDecimal roe) { this.roe = roe; }

    public BigDecimal getOcfToNetProfit() { return ocfToNetProfit; }
    public void setOcfToNetProfit(BigDecimal ocfToNetProfit) { this.ocfToNetProfit = ocfToNetProfit; }

    public BigDecimal getInterestBearingDebt() { return interestBearingDebt; }
    public void setInterestBearingDebt(BigDecimal interestBearingDebt) { this.interestBearingDebt = interestBearingDebt; }

    public BigDecimal getCash() { return cash; }
    public void setCash(BigDecimal cash) { this.cash = cash; }

    public BigDecimal getAccountsRece() { return accountsRece; }
    public void setAccountsRece(BigDecimal accountsRece) { this.accountsRece = accountsRece; }

    public BigDecimal getAccountsReceYoy() { return accountsReceYoy; }
    public void setAccountsReceYoy(BigDecimal accountsReceYoy) { this.accountsReceYoy = accountsReceYoy; }

    public BigDecimal getInventory() { return inventory; }
    public void setInventory(BigDecimal inventory) { this.inventory = inventory; }

    public BigDecimal getInventoryYoy() { return inventoryYoy; }
    public void setInventoryYoy(BigDecimal inventoryYoy) { this.inventoryYoy = inventoryYoy; }

    public BigDecimal getGoodwill() { return goodwill; }
    public void setGoodwill(BigDecimal goodwill) { this.goodwill = goodwill; }

    public BigDecimal getEquity() { return equity; }
    public void setEquity(BigDecimal equity) { this.equity = equity; }

    public BigDecimal getTotalAssets() { return totalAssets; }
    public void setTotalAssets(BigDecimal totalAssets) { this.totalAssets = totalAssets; }

    public BigDecimal getTotalLiabilities() { return totalLiabilities; }
    public void setTotalLiabilities(BigDecimal totalLiabilities) { this.totalLiabilities = totalLiabilities; }

    public BigDecimal getDebtRatio() { return debtRatio; }
    public void setDebtRatio(BigDecimal debtRatio) { this.debtRatio = debtRatio; }

    public BigDecimal getEbit() { return ebit; }
    public void setEbit(BigDecimal ebit) { this.ebit = ebit; }

    public BigDecimal getShareCapital() { return shareCapital; }
    public void setShareCapital(BigDecimal shareCapital) { this.shareCapital = shareCapital; }

    public BigDecimal getParentRetainedEarnings() { return parentRetainedEarnings; }
    public void setParentRetainedEarnings(BigDecimal parentRetainedEarnings) { this.parentRetainedEarnings = parentRetainedEarnings; }

    public String getAuditOpinion() { return auditOpinion; }
    public void setAuditOpinion(String auditOpinion) { this.auditOpinion = auditOpinion; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
