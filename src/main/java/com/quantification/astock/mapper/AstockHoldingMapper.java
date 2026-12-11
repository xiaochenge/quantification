package com.quantification.astock.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 持仓表 {@code astock_holding} 的数据访问。
 *
 * <p>持仓是"用户状态"：持仓期间不推送；移出后自动回到推送队列。
 */
@Mapper
public interface AstockHoldingMapper {

    /** 一条持仓。 */
    record HoldingRow(String stockCode, String stockName, String note, LocalDateTime addedAt) {
    }

    /** 全部持仓（后台列表用）。 */
    @Select("""
            SELECT stock_code, stock_name, note, added_at
            FROM astock_holding
            ORDER BY added_at DESC
            """)
    List<HoldingRow> findAll();

    /**
     * 加入持仓（重复加入只更新备注，不报错）。
     *
     * @param stockCode 6 位代码
     * @param stockName 简称（可空）
     * @param note      备注（可空）
     * @return 影响行数
     */
    @Insert("""
            INSERT INTO astock_holding (stock_code, stock_name, note)
            VALUES (#{stockCode}, #{stockName}, #{note})
            ON DUPLICATE KEY UPDATE
                stock_name = COALESCE(VALUES(stock_name), stock_name),
                note = COALESCE(VALUES(note), note)
            """)
    int upsert(@Param("stockCode") String stockCode,
               @Param("stockName") String stockName,
               @Param("note") String note);

    /**
     * 移出持仓。
     *
     * @param stockCode 6 位代码
     * @return 影响行数
     */
    @Delete("DELETE FROM astock_holding WHERE stock_code = #{stockCode}")
    int delete(@Param("stockCode") String stockCode);

    /**
     * 是否在持仓中。
     *
     * @param stockCode 6 位代码
     * @return 1 = 持仓
     */
    @Select("SELECT COUNT(*) FROM astock_holding WHERE stock_code = #{stockCode}")
    int exists(@Param("stockCode") String stockCode);
}
