package com.quantification.astock.model;

/**
 * 池子事件类型，对应 {@code astock_pool_event.event_type}。
 *
 * <p>一只股票只有两种状态：在池 / 不在池。事件就是"状态刚发生变化"的那一下，
 * 之后每天推送的是这条<b>未确认</b>的事件，直到你点「已接收」。
 */
public enum AstockEventType {

    /** 入池：财务准入通过 且 股息率 ≥ 入池门槛（5.0%）。 */
    ENTER,

    /** 出池：股息率跌破出池门槛（4.7%）或财务准入失效。 */
    EXIT
}
