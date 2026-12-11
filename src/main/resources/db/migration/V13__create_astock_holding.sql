-- V13：持仓表 —— 只有"真正持有"才停止推送
--
-- 语义变化（2026-12-11 按用户要求）：
--   旧：后台点「已接收」= 确认 = 永久静默（设计 6.3 的旧口径）
--   新：「已接收」只代表"我看过了"，过了 repush-after-days 天要重新推；
--       真正停止推送靠"持仓"这一栏：加入持仓 → 不再推；移出持仓 → 自动回到推送队列。
--
-- 为什么单独建表而不是在事件表加字段：持仓是"用户状态"（跨事件、跨入池/出池周期存在），
-- 事件表只追加、表示市场状态。两者生命周期不同，混在一张表里会把状态机搅乱。

CREATE TABLE IF NOT EXISTS astock_holding (
    stock_code VARCHAR(6)   NOT NULL COMMENT '6 位股票代码',
    stock_name VARCHAR(32)  DEFAULT NULL COMMENT '简称（冗余，便于后台直接看）',
    note       VARCHAR(128) DEFAULT NULL COMMENT '备注（买入价、理由等）',
    added_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '加入持仓时间',
    PRIMARY KEY (stock_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='A股持仓：持仓期间不推送，移出后自动回到推送队列';
