-- V11：分红唯一键从「股票 + 会计年度 + 方案类型」改为「股票 + 报告期 + 公告日」
--
-- 为什么必须改（2026-12-11，前瞻股息率口径 v0.3）：
--   旧键 uk_astock_dividend_code_year_type 只允许「同一股票、同一会计年度、同一方案类型」存一条，
--   后写覆盖先写。新口径要把一年拆成「中期 / 年终 / 三季报」三个组件分别预测，
--   而且同一报告期可能出现原方案与修正方案两条记录 —— 旧键会把它们合并成一条，判定就失真了。
--
-- 为什么先回填再置为 NOT NULL：
--   唯一键里含可空列时，MySQL 允许多个 NULL 并存，唯一约束等于失效；
--   历史行没有公告日的，一律用除权日回填，再退到报告期，保证新键可用。
--
-- 铁律：只追加迁移，不改 V1~V10；Flyway 只能前滚。

UPDATE astock_dividend
   SET plan_notice_date = COALESCE(ex_date, report_period)
 WHERE plan_notice_date IS NULL;

ALTER TABLE astock_dividend
    MODIFY COLUMN plan_notice_date DATE NOT NULL COMMENT '预案公告日（唯一键的一部分；缺失时用除权日/报告期回填）';

ALTER TABLE astock_dividend DROP INDEX uk_astock_dividend_code_year_type;

ALTER TABLE astock_dividend
    ADD UNIQUE KEY uk_astock_dividend_code_period_notice (stock_code, report_period, plan_notice_date);
