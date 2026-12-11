package com.quantification.astock.service;

import com.quantification.astock.entity.AstockPoolEvent;
import com.quantification.astock.mapper.AstockPoolEventMapper;
import com.quantification.astock.model.AstockEventType;
import com.quantification.astock.model.AstockReasonType;
import com.quantification.astock.model.AstockRuleCode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * 池子状态机（设计 6.1）与事件读写。
 *
 * <p><b>核心不变式</b>：每只股票只有两个属性 —— 是否在池、当前状态是否已确认。
 * 事件表只追加，当前状态 = 最新一条事件。「确认」只对当前这一次状态有效，
 * 状态一变就重新回到"每天推到你确认"，<b>不存在永久静默</b>。
 *
 * <p><b>滞回</b>：入池要 ≥5.0%，留在池里只要 ≥4.7%，跌破 4.7% 才出池。
 * 股息率日波动 1%~2% 很常见，不加滞回会天天进出。
 */
@Service
public class AstockPoolService {

    /** 事件数据访问。 */
    private final AstockPoolEventMapper eventMapper;

    public AstockPoolService(AstockPoolEventMapper eventMapper) {
        this.eventMapper = eventMapper;
    }

    // ------------------------------------------------------------------
    // 状态判定（纯函数，方便单测）
    // ------------------------------------------------------------------

    /**
     * 一次状态判定的结果。
     *
     * @param changed    状态是否发生变化（false = 什么都不做）
     * @param type       事件类型（变化时才有意义）
     * @param reasonType 原因大类
     * @param reasonCode 原因码（进库，便于统计）
     * @param detail     人读原因（进邮件）
     */
    public record Decision(boolean changed,
                           AstockEventType type,
                           AstockReasonType reasonType,
                           String reasonCode,
                           String detail) {

        /** 不变。 */
        public static final Decision NONE =
                new Decision(false, null, null, null, null);
    }

    /**
     * 判定一只股票今天该不该产生事件。
     *
     * @param inPool          当前是否在池（最新事件是 ENTER）
     * @param yieldPct        当日股息率（%）；停牌时为 null
     * @param admissionPass   财务准入是否通过
     * @param failedCode      不通过时的第一条规则（通过时为 null）
     * @param failedDetail    不通过的具体原因
     * @param dividendWarning 分红下调提示（没有则为 null）
     * @param entryYield      入池门槛（%）
     * @param exitYield       出池门槛（%）
     * @return 判定结果；NONE 表示状态不变
     */
    public static Decision decide(boolean inPool, BigDecimal yieldPct, boolean admissionPass,
                                  AstockRuleCode failedCode, String failedDetail, String dividendWarning,
                                  double entryYield, double exitYield) {
        double entry = entryYield;
        double exit = exitYield;
        if (inPool) {
            // 已在池：只要还有一条不满足就出池，原因按严重程度取
            if (dividendWarning != null) {
                return new Decision(true, AstockEventType.EXIT, AstockReasonType.DIVIDEND,
                        "DIVIDEND_DOWNGRADE", dividendWarning);
            }
            if (!admissionPass && failedCode != null) {
                return new Decision(true, AstockEventType.EXIT, AstockReasonType.FINANCIAL,
                        failedCode.name(), failedDetail);
            }
            if (yieldPct == null) {
                return Decision.NONE;   // 停牌：不重算、不推该股
            }
            if (yieldPct.doubleValue() < exit) {
                return new Decision(true, AstockEventType.EXIT, AstockReasonType.PRICE,
                        "YIELD_BELOW_EXIT", "股息率 " + yieldPct.toPlainString() + "% 跌破出池线 " + exit + "%");
            }
            return Decision.NONE;
        }
        // 不在池：要入池必须财务通过且股息率达入池门槛
        if (admissionPass && yieldPct != null && yieldPct.doubleValue() >= entry) {
            return new Decision(true, AstockEventType.ENTER, AstockReasonType.QUALIFIED,
                    "ENTER_QUALIFIED",
                    "财务准入通过，股息率 " + yieldPct.toPlainString() + "% ≥ " + entry + "%");
        }
        return Decision.NONE;
    }

    // ------------------------------------------------------------------
    // 读写
    // ------------------------------------------------------------------

    /**
     * 每只股票的最新事件（= 当前状态）。
     *
     * @return 股票代码 → 最新事件
     */
    public Map<String, AstockPoolEvent> latestByStock() {
        return eventMapper.findLatestPerStock().stream()
                .collect(Collectors.toMap(AstockPoolEvent::getStockCode, Function.identity(), (a, b) -> a));
    }

    /**
     * 当前在池的股票代码集合。
     *
     * @return 代码集合
     */
    public Set<String> currentInPool() {
        Set<String> codes = new HashSet<>();
        for (AstockPoolEvent event : eventMapper.findCurrentInPool()) {
            codes.add(event.getStockCode());
        }
        return codes;
    }

    /**
     * 未确认事件（= 每天要推的那些）。
     *
     * @return 未确认事件
     */
    public List<AstockPoolEvent> unconfirmed() {
        return eventMapper.findUnconfirmed();
    }

    /**
     * 当前在池股票的最新事件（含已确认的）。
     *
     * <p>用途："已接收 N 天后重新推"要拿到在池股票，而不只是未确认的。
     *
     * @return 在池股票的最新事件
     */
    public List<AstockPoolEvent> currentPoolEvents() {
        return eventMapper.findCurrentPoolEvents();
    }

    /**
     * 最近事件（后台列表）。
     *
     * @param limit 条数
     * @return 事件列表
     */
    public List<AstockPoolEvent> recent(int limit) {
        return eventMapper.findRecent(limit);
    }

    /**
     * 追加一条事件。
     *
     * @param event 事件
     */
    public void append(AstockPoolEvent event) {
        eventMapper.insert(event);
    }

    /**
     * 后台「已接收」：把指定事件标记为已确认，并设定"几天后重新提醒"。
     *
     * @param ids       事件 ID
     * @param snoozeDays 暂停天数（0 = 明天就再推；默认取配置的 repush-after-days）
     * @return 实际确认条数
     */
    public int confirm(List<Long> ids, int snoozeDays) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        int days = Math.min(Math.max(snoozeDays, 0), 365);
        return eventMapper.confirm(ids, LocalDateTime.now(), LocalDate.now().plusDays(days));
    }
}
