package com.quantification.astock.mapper;

import com.quantification.astock.entity.AstockPushLog;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 推送批次（{@code astock_push_log}）的数据访问。
 *
 * <p>幂等的实现口径：同一 (push_date, push_time) 下，{@code event_id = 0} 的批次标记行
 * 存在就意味着这一批已经发过（或明确决定不发），当天不再重复发信。
 */
@Mapper
public interface AstockPushLogMapper {

    /**
     * 写入一条推送记录（唯一键：日期 + 时点 + 事件）。
     *
     * @param row 推送记录
     * @return 影响行数
     */
    @Insert("""
            INSERT INTO astock_push_log
                (push_date, push_time, stock_code, event_id, sent_at, send_status, fail_reason)
            VALUES
                (#{pushDate}, #{pushTime}, #{stockCode}, #{eventId}, #{sentAt}, #{sendStatus}, #{failReason}) AS new
            ON DUPLICATE KEY UPDATE
                sent_at = new.sent_at,
                send_status = new.send_status,
                fail_reason = new.fail_reason
            """)
    int insert(AstockPushLog row);

    /**
     * 判断某天某时点是否已经发过推送（幂等判断）。
     *
     * <p>只把 SUCCESS / SKIPPED（dry-run）算"发过"：FAILED 不算，
     * 这样上午发信失败后，当天手工重跑任务还能补发一次。
     *
     * @param pushDate 推送日期
     * @param pushTime 推送时点
     * @return 已发过的批次记录数（>0 表示今天已推过）
     */
    @Select("""
            SELECT COUNT(*) FROM astock_push_log
            WHERE push_date = #{pushDate} AND push_time = #{pushTime} AND event_id = 0
              AND send_status <> 'FAILED'
            """)
    int countBatch(@Param("pushDate") LocalDate pushDate, @Param("pushTime") String pushTime);

    /**
     * 查某天的推送明细（核对"当时推了什么"）。
     *
     * @param pushDate 推送日期
     * @return 推送记录列表
     */
    @Select("""
            SELECT id, push_date, push_time, stock_code, event_id, sent_at, send_status, fail_reason, created_at
            FROM astock_push_log
            WHERE push_date = #{pushDate}
            ORDER BY event_id
            """)
    List<AstockPushLog> findByDate(@Param("pushDate") LocalDate pushDate);

    /**
     * 每只股票最后一次被推送的日期（用于"已接收 N 天后重新推"）。
     *
     * <p>批次标记行（stock_code = '-'）不算，只看个股。
     *
     * @return 每只股票一条（stock_code + push_date）
     */
    @Select("""
            SELECT stock_code, MAX(push_date) AS push_date
            FROM astock_push_log
            WHERE stock_code <> '-'
            GROUP BY stock_code
            """)
    List<AstockPushLog> findLastPushByStock();
}
