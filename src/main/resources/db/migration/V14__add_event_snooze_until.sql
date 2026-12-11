-- V14：事件级「暂停到哪天」——接收时可以手动指定暂停天数
--
-- 语义：点「已接收」时可以选择"几天后再提醒我"（1~365 天）。
-- 暂停期一过，这只股票会重新进入推送（只要还在池里、且没持仓）。
--
-- 为什么不复用 push_log 的日期：那是"实际推送时间"，而暂停是"用户意愿"，
-- 两者可能不一致（比如用户点接收时已经 3 天没推过）。单独一列最直白。

ALTER TABLE astock_pool_event
    ADD COLUMN snooze_until DATE DEFAULT NULL
        COMMENT '已接收后的重新提醒日期；到期后重新推送，NULL = 按全局复推周期' AFTER confirmed_at;
