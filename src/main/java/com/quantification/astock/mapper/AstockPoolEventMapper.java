package com.quantification.astock.mapper;

import com.quantification.astock.entity.AstockPoolEvent;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 池子事件（{@code astock_pool_event}）的数据访问。
 *
 * <p>只追加、不改历史：当前状态由「每只股票最新一条事件」推出，而不是另存一份状态字段。
 * 这样任何一次状态变化都有事件可查，回放问题时不会出现"库里说在池、但不知道为什么"。
 */
@Mapper
public interface AstockPoolEventMapper {

    /**
     * 追加一条事件（唯一键：股票 + 事件时间，重复执行不会产生两条）。
     *
     * @param event 事件
     * @return 影响行数
     */
    @Insert("""
            INSERT INTO astock_pool_event
                (stock_code, stock_name, event_type, reason_type, reason_code, reason_detail,
                 dividend_yield, price, event_time, confirmed)
            VALUES
                (#{stockCode}, #{stockName}, #{eventType}, #{reasonType}, #{reasonCode}, #{reasonDetail},
                 #{dividendYield}, #{price}, #{eventTime}, 0) AS new
            ON DUPLICATE KEY UPDATE
                stock_name = new.stock_name,
                reason_detail = new.reason_detail,
                dividend_yield = new.dividend_yield,
                price = new.price
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AstockPoolEvent event);

    /**
     * 查每只股票的最新一条事件（= 当前状态）。
     *
     * @return 最新事件列表，没有事件返回空列表
     */
    @Select("""
            SELECT e.id, e.stock_code, e.stock_name, e.event_type, e.reason_type, e.reason_code, e.reason_detail,
                   e.dividend_yield, e.price, e.event_time, e.confirmed, e.confirmed_at, e.snooze_until, e.created_at
            FROM astock_pool_event e
            JOIN (SELECT stock_code, MAX(event_time) AS mt FROM astock_pool_event GROUP BY stock_code) x
              ON e.stock_code = x.stock_code AND e.event_time = x.mt
            """)
    List<AstockPoolEvent> findLatestPerStock();

    /**
     * 查当前「在池」的股票（最新一条事件是 ENTER）。
     *
     * @return 在池股票的最新事件列表
     */
    @Select("""
            SELECT e.id, e.stock_code, e.stock_name, e.event_type, e.reason_type, e.reason_code, e.reason_detail,
                   e.dividend_yield, e.price, e.event_time, e.confirmed, e.confirmed_at, e.snooze_until, e.created_at
            FROM astock_pool_event e
            JOIN (SELECT stock_code, MAX(event_time) AS mt FROM astock_pool_event GROUP BY stock_code) x
              ON e.stock_code = x.stock_code AND e.event_time = x.mt
            WHERE e.event_type = 'ENTER'
            """)
    List<AstockPoolEvent> findCurrentInPool();

    /**
     * 查所有未确认的事件（= 每天要推的那些）。
     *
     * @return 未确认事件，新的在前
     */
    @Select("""
            SELECT id, stock_code, stock_name, event_type, reason_type, reason_code, reason_detail,
                   dividend_yield, price, event_time, confirmed, confirmed_at, snooze_until, created_at
            FROM astock_pool_event
            WHERE confirmed = 0
            ORDER BY event_time DESC, id DESC
            """)
    List<AstockPoolEvent> findUnconfirmed();

    /**
     * 查最近的事件（后台列表，含已确认）。
     *
     * @param limit 取多少条
     * @return 事件列表（时间倒序）
     */
    @Select("""
            SELECT id, stock_code, stock_name, event_type, reason_type, reason_code, reason_detail,
                   dividend_yield, price, event_time, confirmed, confirmed_at, snooze_until, created_at
            FROM astock_pool_event
            ORDER BY event_time DESC, id DESC
            LIMIT #{limit}
            """)
    List<AstockPoolEvent> findRecent(@Param("limit") int limit);

    /**
     * 把指定事件标记为「已接收」（后台唯一的写操作）。
     *
     * @param ids       事件 ID 列表
     * @param confirmedAt 确认时间
     * @return 影响行数
     */
    @Update("""
            <script>
            UPDATE astock_pool_event
            SET confirmed = 1, confirmed_at = #{confirmedAt}, snooze_until = #{snoozeUntil}
            WHERE confirmed = 0 AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int confirm(@Param("ids") List<Long> ids, @Param("confirmedAt") LocalDateTime confirmedAt,
                @Param("snoozeUntil") java.time.LocalDate snoozeUntil);

    /**
     * 把某只股票<b>最新一条事件</b>重新置为"未确认"，让它回到推送队列。
     *
     * <p>用途：从持仓里移出一只股票时，用户希望"继续推给我"。
     * 只动最新一条，历史事件保持原样（事件表只追加、不篡改历史）。
     *
     * @param stockCode 6 位代码
     * @return 影响行数
     */
    @Update("""
            UPDATE astock_pool_event
            SET confirmed = 0, confirmed_at = NULL, snooze_until = NULL
            WHERE id = (
                SELECT max_id FROM (
                    SELECT MAX(id) AS max_id FROM astock_pool_event WHERE stock_code = #{stockCode}
                ) latest
            )
            """)
    int reopen(@Param("stockCode") String stockCode);

    /**
     * 当前在池股票的最新事件（含已确认的）。
     *
     * <p>和 {@link #findUnconfirmed()} 的区别：这里要的是"在池的股票"，
     * 用来判断"已确认但到了复推时间"的那批。
     *
     * @return 在池股票的最新事件
     */
    @Select("""
            SELECT e.id, e.stock_code, e.stock_name, e.event_type, e.reason_type, e.reason_code,
                   e.reason_detail, e.dividend_yield, e.price, e.event_time, e.confirmed,
                   e.confirmed_at, e.snooze_until, e.created_at
            FROM astock_pool_event e
            JOIN (SELECT stock_code, MAX(id) AS max_id FROM astock_pool_event GROUP BY stock_code) t
              ON t.max_id = e.id
            WHERE e.event_type = 'ENTER'
            """)
    List<AstockPoolEvent> findCurrentPoolEvents();
}
