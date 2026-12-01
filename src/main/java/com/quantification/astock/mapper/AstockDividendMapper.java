package com.quantification.astock.mapper;

import com.quantification.astock.entity.AstockDividend;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 分红记录（{@code astock_dividend}）的数据访问。
 *
 * <p>只负责 SQL；DPS 口径、连续分红年数、分红率这些都是 {@code AstockDividendService} 的事。
 */
@Mapper
public interface AstockDividendMapper {

    /**
     * 写入或更新一条分红记录（唯一键：股票 + 会计年度 + 方案类型）。
     *
     * <p>用 {@code ON DUPLICATE KEY UPDATE} 是为了可重复执行：同一份年报方案
     * 每天被拉到一次时不会产生重复行；方案进度变化（预案 → 实施）就地更新。
     *
     * @param row 分红记录
     * @return 影响行数
     */
    @Insert("""
            INSERT INTO astock_dividend
                (stock_code, stock_name, report_year, report_period, plan_type, dps_cash, bonus_share_10,
                 eps, payout_ratio, cash_share_ratio, total_cash_dividend, plan_status, plan_notice_date,
                 ex_date, implemented_at, data_version)
            VALUES
                (#{stockCode}, #{stockName}, #{reportYear}, #{reportPeriod}, #{planType}, #{dpsCash}, #{bonusShare10},
                 #{eps}, #{payoutRatio}, #{cashShareRatio}, #{totalCashDividend}, #{planStatus}, #{planNoticeDate},
                 #{exDate}, #{implementedAt}, #{dataVersion}) AS new
            ON DUPLICATE KEY UPDATE
                stock_name = new.stock_name,
                report_period = new.report_period,
                dps_cash = new.dps_cash,
                bonus_share_10 = new.bonus_share_10,
                eps = new.eps,
                payout_ratio = new.payout_ratio,
                cash_share_ratio = new.cash_share_ratio,
                total_cash_dividend = new.total_cash_dividend,
                plan_status = new.plan_status,
                plan_notice_date = new.plan_notice_date,
                ex_date = new.ex_date,
                implemented_at = new.implemented_at
            """)
    int upsert(AstockDividend row);

    /**
     * 查一只股票的全部分红记录（按报告期倒序）。
     *
     * @param stockCode 6 位股票代码
     * @return 分红记录列表；没有则返回空列表
     */
    @Select("""
            SELECT id, stock_code, stock_name, report_year, report_period, plan_type, dps_cash, bonus_share_10,
                   eps, payout_ratio, cash_share_ratio, total_cash_dividend, plan_status, plan_notice_date,
                   ex_date, implemented_at, data_version, created_at, updated_at
            FROM astock_dividend
            WHERE stock_code = #{stockCode}
            ORDER BY report_period DESC, plan_type
            """)
    List<AstockDividend> findByStock(@Param("stockCode") String stockCode);

    /**
     * 查除权日在给定区间内的分红记录（用于「除权±3 个交易日冻结」判定）。
     *
     * @param from 区间起（含）
     * @param to   区间止（含）
     * @return 分红记录列表
     */
    @Select("""
            SELECT id, stock_code, stock_name, report_year, report_period, plan_type, dps_cash, bonus_share_10,
                   eps, payout_ratio, cash_share_ratio, total_cash_dividend, plan_status, plan_notice_date,
                   ex_date, implemented_at, data_version, created_at, updated_at
            FROM astock_dividend
            WHERE ex_date BETWEEN #{from} AND #{to}
            """)
    List<AstockDividend> findByExDateBetween(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 批量查若干股票的全部分红记录（每日任务一次查完，避免逐只查库）。
     *
     * @param stockCodes 股票代码列表（不能为空）
     * @return 分红记录列表（股票代码、报告期倒序）
     */
    @Select("""
            <script>
            SELECT id, stock_code, stock_name, report_year, report_period, plan_type, dps_cash, bonus_share_10,
                   eps, payout_ratio, cash_share_ratio, total_cash_dividend, plan_status, plan_notice_date,
                   ex_date, implemented_at, data_version, created_at, updated_at
            FROM astock_dividend
            WHERE stock_code IN
            <foreach collection="stockCodes" item="code" open="(" separator="," close=")">#{code}</foreach>
            ORDER BY stock_code, report_period DESC, plan_type
            </script>
            """)
    List<AstockDividend> findByStocks(@Param("stockCodes") List<String> stockCodes);

    /**
     * 查某会计年度内所有「已实施」的现金分红（批量同步后算 DPS 用）。
     *
     * @param reportYear 会计年度
     * @return 分红记录列表
     */
    @Select("""
            SELECT id, stock_code, stock_name, report_year, report_period, plan_type, dps_cash, bonus_share_10,
                   eps, payout_ratio, cash_share_ratio, total_cash_dividend, plan_status, plan_notice_date,
                   ex_date, implemented_at, data_version, created_at, updated_at
            FROM astock_dividend
            WHERE report_year = #{reportYear}
            """)
    List<AstockDividend> findByReportYear(@Param("reportYear") int reportYear);
}
