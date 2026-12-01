package com.quantification.astock.mapper;

import com.quantification.astock.entity.AstockFinancial;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 财务快照（{@code astock_financial}）的数据访问。
 *
 * <p>唯一键是 (股票, 报告期, 版本号)：财报更正后追加新版本而不是覆盖旧版本，
 * 这样事后还能复现「当时为什么判进/判出」。
 */
@Mapper
public interface AstockFinancialMapper {

    /**
     * 写入一条财务快照（同版本重复写入时覆盖数值，用于数据修正）。
     *
     * @param row 财务快照
     * @return 影响行数
     */
    @Insert("""
            INSERT INTO astock_financial
                (stock_code, report_period, report_type, announce_date, data_version, revenue, revenue_yoy,
                 net_profit, net_profit_yoy, deducted_net_profit, ocf, capex, gross_margin, roe, ocf_to_net_profit,
                 interest_bearing_debt, cash, accounts_rece, accounts_rece_yoy, inventory, inventory_yoy,
                 goodwill, equity, total_assets, total_liabilities, debt_ratio, ebit, share_capital,
                 parent_retained_earnings, audit_opinion)
            VALUES
                (#{stockCode}, #{reportPeriod}, #{reportType}, #{announceDate}, #{dataVersion}, #{revenue}, #{revenueYoy},
                 #{netProfit}, #{netProfitYoy}, #{deductedNetProfit}, #{ocf}, #{capex}, #{grossMargin}, #{roe}, #{ocfToNetProfit},
                 #{interestBearingDebt}, #{cash}, #{accountsRece}, #{accountsReceYoy}, #{inventory}, #{inventoryYoy},
                 #{goodwill}, #{equity}, #{totalAssets}, #{totalLiabilities}, #{debtRatio}, #{ebit}, #{shareCapital},
                 #{parentRetainedEarnings}, #{auditOpinion}) AS new
            ON DUPLICATE KEY UPDATE
                announce_date = new.announce_date,
                revenue = new.revenue,
                revenue_yoy = new.revenue_yoy,
                net_profit = new.net_profit,
                net_profit_yoy = new.net_profit_yoy,
                deducted_net_profit = new.deducted_net_profit,
                ocf = new.ocf,
                capex = new.capex,
                gross_margin = new.gross_margin,
                roe = new.roe,
                ocf_to_net_profit = new.ocf_to_net_profit,
                interest_bearing_debt = new.interest_bearing_debt,
                cash = new.cash,
                accounts_rece = new.accounts_rece,
                accounts_rece_yoy = new.accounts_rece_yoy,
                inventory = new.inventory,
                inventory_yoy = new.inventory_yoy,
                goodwill = new.goodwill,
                equity = new.equity,
                total_assets = new.total_assets,
                total_liabilities = new.total_liabilities,
                debt_ratio = new.debt_ratio,
                ebit = new.ebit,
                share_capital = new.share_capital,
                parent_retained_earnings = new.parent_retained_earnings,
                audit_opinion = new.audit_opinion
            """)
    int upsert(AstockFinancial row);

    /**
     * 批量取若干股票的全部报告期快照（按报告期倒序）。
     *
     * <p>为什么不查"最新一期"：规则要的是时间序列（5 年累计 OCF、3 年毛利率、
     * 与去年同期比），一次全取回来在内存里算，比反复查库清楚。
     *
     * @param stockCodes 股票代码列表（不能为空）
     * @return 快照列表；没有则返回空列表
     */
    @Select("""
            <script>
            SELECT id, stock_code, report_period, report_type, announce_date, data_version, revenue, revenue_yoy,
                   net_profit, net_profit_yoy, deducted_net_profit, ocf, capex, gross_margin, roe, ocf_to_net_profit,
                   interest_bearing_debt, cash, accounts_rece, accounts_rece_yoy, inventory, inventory_yoy,
                   goodwill, equity, total_assets, total_liabilities, debt_ratio, ebit, share_capital,
                   parent_retained_earnings, audit_opinion, created_at
            FROM astock_financial
            WHERE stock_code IN
            <foreach collection="stockCodes" item="code" open="(" separator="," close=")">#{code}</foreach>
            ORDER BY stock_code, report_period DESC, data_version DESC
            </script>
            """)
    List<AstockFinancial> findByStocks(@Param("stockCodes") List<String> stockCodes);

    /**
     * 查某只股票某个报告期的最大数据版本号（不存在返回 0）。
     *
     * @param stockCode    股票代码
     * @param reportPeriod 报告期
     * @return 当前最大版本号；没有记录返回 0
     */
    @Select("""
            SELECT COALESCE(MAX(data_version), 0)
            FROM astock_financial
            WHERE stock_code = #{stockCode} AND report_period = #{reportPeriod}
            """)
    int maxVersion(@Param("stockCode") String stockCode, @Param("reportPeriod") LocalDate reportPeriod);
}
