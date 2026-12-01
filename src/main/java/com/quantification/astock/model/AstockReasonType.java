package com.quantification.astock.model;

/**
 * 出池原因大类，对应 {@code astock_pool_event.reason_type}（设计 6.2）。
 *
 * <p><b>为什么必须分</b>：只写"已出池"，你分不清是"股价涨了不划算"还是"公司变坏了"。
 * 三者优先级从低到高：价格 &lt; 财务 &lt; 分红 —— 分红下调最危险（6 万变 3 万），必须当天看。
 */
public enum AstockReasonType {

    /** 价格因素：股价上涨导致股息率跌破出池门槛。中性，甚至算好消息。 */
    PRICE,

    /** 财务失效：财报恶化、趋势规则触发、ST/审计问题。红灯，需要复核公司。 */
    FINANCIAL,

    /** 分红变化：预案下调 / 取消 / 改为送转。最严重 —— 直接击穿现金流目标。 */
    DIVIDEND,

    /**
     * 入池（仅 ENTER 事件使用）：财务准入通过且股息率达标。
     *
     * <p>设计里 reason_type 只定义了出池的三类，入池没有对应值；
     * 这里补一个 QUALIFIED，语义是"它是凭什么进来的"，出池时才会用到另外三类。
     */
    QUALIFIED
}
