package com.quantification.astock.mapper;

import com.quantification.astock.entity.AstockQuote;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 行情快照（{@code astock_quote}）的数据访问。
 *
 * <p>每天全市场 5000+ 只，必须批量写：一次 {@code INSERT ... ON DUPLICATE KEY UPDATE}
 * 写完一批（默认 500 行），把往返次数从 5000 降到 10 级别。
 */
@Mapper
public interface AstockQuoteMapper {

    /**
     * 批量写入当日行情（唯一键：股票 + 交易日 + 时点）。
     *
     * @param rows 行情列表（不能为空）
     * @return 影响行数
     */
    @Insert("""
            <script>
            INSERT INTO astock_quote
                (stock_code, stock_name, trade_date, price_time, close, volume, amount, total_market_cap,
                 list_date, is_st, dps_used, dividend_yield, in_pool)
            VALUES
            <foreach collection="rows" item="r" separator=",">
                (#{r.stockCode}, #{r.stockName}, #{r.tradeDate}, #{r.priceTime}, #{r.close}, #{r.volume}, #{r.amount},
                 #{r.totalMarketCap}, #{r.listDate}, #{r.isSt}, #{r.dpsUsed}, #{r.dividendYield}, #{r.inPool})
            </foreach>
            AS new
            ON DUPLICATE KEY UPDATE
                stock_name = new.stock_name,
                close = new.close,
                volume = new.volume,
                amount = new.amount,
                total_market_cap = new.total_market_cap,
                list_date = new.list_date,
                is_st = new.is_st,
                dps_used = new.dps_used,
                dividend_yield = new.dividend_yield,
                in_pool = new.in_pool
            </script>
            """)
    int upsertBatch(@Param("rows") List<AstockQuote> rows);

    /**
     * 把某日某时点的在池标记全部清零（重算前先清，避免旧的 1 残留）。
     *
     * @param tradeDate 交易日
     * @param priceTime 价格时点（11:30 / 15:00）
     * @return 影响行数
     */
    @Update("""
            UPDATE astock_quote SET in_pool = 0
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime}
            """)
    int clearInPool(@Param("tradeDate") LocalDate tradeDate, @Param("priceTime") String priceTime);

    /**
     * 把指定股票标为在池（推送前落库，便于事后回溯当日池子构成）。
     *
     * @param tradeDate  交易日
     * @param priceTime  价格时点
     * @param stockCodes 在池股票代码
     * @return 影响行数
     */
    @Update("""
            <script>
            UPDATE astock_quote SET in_pool = 1
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime}
              AND stock_code IN
            <foreach collection="stockCodes" item="code" open="(" separator="," close=")">#{code}</foreach>
            </script>
            """)
    int markInPool(@Param("tradeDate") LocalDate tradeDate,
                   @Param("priceTime") String priceTime,
                   @Param("stockCodes") List<String> stockCodes);

    /**
     * 查某日某时点股息率不低于阈值的行情（按股息率降序），用于定候选集。
     *
     * @param tradeDate   交易日
     * @param priceTime   价格时点
     * @param minYieldPct 股息率下限（百分数，如 4.7）
     * @return 行情列表
     */
    @Select("""
            SELECT id, stock_code, stock_name, trade_date, price_time, close, volume, amount, total_market_cap,
                   list_date, is_st, dps_used, dividend_yield, in_pool, created_at
            FROM astock_quote
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime}
              AND dividend_yield >= #{minYieldPct}
            ORDER BY dividend_yield DESC
            """)
    List<AstockQuote> findYieldAtLeast(@Param("tradeDate") LocalDate tradeDate,
                                       @Param("priceTime") String priceTime,
                                       @Param("minYieldPct") java.math.BigDecimal minYieldPct);

    /**
     * 查某日某时点的全部行情（后台列表 / 排查用）。
     *
     * @param tradeDate 交易日
     * @param priceTime 价格时点
     * @return 行情列表
     */
    @Select("""
            SELECT id, stock_code, stock_name, trade_date, price_time, close, volume, amount, total_market_cap,
                   list_date, is_st, dps_used, dividend_yield, in_pool, created_at
            FROM astock_quote
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime}
            ORDER BY dividend_yield DESC
            """)
    List<AstockQuote> findDaily(@Param("tradeDate") LocalDate tradeDate, @Param("priceTime") String priceTime);

    /**
     * 查某只股票最近一条 11:30 行情（"为什么没进池"诊断用）。
     *
     * @param stockCode 股票代码
     * @return 行情；没有返回 null
     */
    @Select("""
            SELECT id, stock_code, stock_name, trade_date, price_time, close, volume, amount, total_market_cap,
                   list_date, is_st, dps_used, dividend_yield, in_pool, created_at
            FROM astock_quote
            WHERE stock_code = #{stockCode} AND price_time = '11:30'
            ORDER BY trade_date DESC
            LIMIT 1
            """)
    AstockQuote findLatest1130(@Param("stockCode") String stockCode);

    /**
     * 查最近一个有行情的交易日（后台"全市场扫描"默认看最近一天）。
     *
     * @param priceTime 价格时点
     * @return 最近交易日；库里还没有数据时返回 null
     */
    @Select("SELECT MAX(trade_date) FROM astock_quote WHERE price_time = #{priceTime}")
    LocalDate findLatestTradeDate(@Param("priceTime") String priceTime);

    /**
     * 统计某日某时点的行情条数（全市场覆盖数）。
     *
     * @param tradeDate 交易日
     * @param priceTime 价格时点
     * @return 条数
     */
    @Select("""
            SELECT COUNT(*) FROM astock_quote
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime}
            """)
    int countDaily(@Param("tradeDate") LocalDate tradeDate, @Param("priceTime") String priceTime);

    /**
     * 统计某日有股息率的股票数（= 有可用分红那部分，全市场里通常只有一半左右）。
     *
     * @param tradeDate 交易日
     * @param priceTime 价格时点
     * @return 条数
     */
    @Select("""
            SELECT COUNT(*) FROM astock_quote
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime} AND dividend_yield IS NOT NULL
            """)
    int countWithDividend(@Param("tradeDate") LocalDate tradeDate, @Param("priceTime") String priceTime);

    /**
     * 统计股息率不低于某门槛的股票数（池子大小预警：暴跌日可能几十只同时入池）。
     *
     * @param tradeDate   交易日
     * @param priceTime   价格时点
     * @param minYieldPct 门槛（百分数）
     * @return 条数
     */
    @Select("""
            SELECT COUNT(*) FROM astock_quote
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime}
              AND dividend_yield >= #{minYieldPct}
            """)
    int countYieldAtLeast(@Param("tradeDate") LocalDate tradeDate,
                          @Param("priceTime") String priceTime,
                          @Param("minYieldPct") java.math.BigDecimal minYieldPct);

    /**
     * 按股息率降序取前 N 只（后台"全市场扫描"用）。
     *
     * @param tradeDate   交易日
     * @param priceTime   价格时点
     * @param minYieldPct 股息率下限（百分数，0 = 只要有分红就行）
     * @param limit       取多少条
     * @return 行情列表
     */
    @Select("""
            SELECT id, stock_code, stock_name, trade_date, price_time, close, volume, amount, total_market_cap,
                   list_date, is_st, dps_used, dividend_yield, in_pool, created_at
            FROM astock_quote
            WHERE trade_date = #{tradeDate} AND price_time = #{priceTime}
              AND dividend_yield IS NOT NULL AND dividend_yield >= #{minYieldPct}
            ORDER BY dividend_yield DESC, stock_code
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<AstockQuote> findTopYield(@Param("tradeDate") LocalDate tradeDate,
                                   @Param("priceTime") String priceTime,
                                   @Param("minYieldPct") java.math.BigDecimal minYieldPct,
                                   @Param("limit") int limit,
                                   @Param("offset") int offset);
}
