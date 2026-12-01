package com.quantification.astock.entity;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 一条推送批次记录，对应表 {@code astock_push_log}。
 *
 * <p><b>作用有两个，缺一不可</b>：
 * <ol>
 *   <li><b>幂等</b>：同一天重跑任务不能重复发信（设计 6.3）。批次标记行
 *       （{@code eventId = 0}、{@code stockCode = "-"}）一旦存在，当天就不再发；</li>
 *   <li><b>送达追踪</b>：事后能回答"那天到底推了什么、发成功没有"。</li>
 * </ol>
 */
public class AstockPushLog {

    /** 主键。 */
    private Long id;

    /** 推送日期（交易日）。 */
    private LocalDate pushDate;

    /** 推送时点，固定 12:00（用 11:30 收盘价）。 */
    private String pushTime;

    /** 股票代码；批次标记行用 "-"。 */
    private String stockCode;

    /** 事件 ID；批次标记行用 0。 */
    private Long eventId;

    /** 发送时间。 */
    private LocalDateTime sentAt;

    /** 发送状态：SUCCESS / FAILED / SKIPPED。 */
    private String sendStatus;

    /** 失败原因（仅 FAILED 时填，不记敏感信息）。 */
    private String failReason;

    /** 落库时间。 */
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public LocalDate getPushDate() { return pushDate; }
    public void setPushDate(LocalDate pushDate) { this.pushDate = pushDate; }

    public String getPushTime() { return pushTime; }
    public void setPushTime(String pushTime) { this.pushTime = pushTime; }

    public String getStockCode() { return stockCode; }
    public void setStockCode(String stockCode) { this.stockCode = stockCode; }

    public Long getEventId() { return eventId; }
    public void setEventId(Long eventId) { this.eventId = eventId; }

    public LocalDateTime getSentAt() { return sentAt; }
    public void setSentAt(LocalDateTime sentAt) { this.sentAt = sentAt; }

    public String getSendStatus() { return sendStatus; }
    public void setSendStatus(String sendStatus) { this.sendStatus = sendStatus; }

    public String getFailReason() { return failReason; }
    public void setFailReason(String failReason) { this.failReason = failReason; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
