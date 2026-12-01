-- ============================================================
-- A股投资池模块（模块 11）建表：5 张表，与交易系统完全隔离。
--
-- 对应设计：docs/astock-design.md v0.2 第 8 章。
-- 命名统一 astock_ 前缀，方便一眼区分"情报数据"与"交易数据"；
-- 这些表不参与任何交易核算，也不进 /api/admin/pnl。
--
-- 口径约定（与设计第 2 章一致，改之前先读文档）：
--   * 金额单位一律「元」，DECIMAL(38,18)（对齐项目约定，不用 DOUBLE）；
--   * 所有「比率类」字段存**百分数**：31.86 表示 31.86%，5.0 表示 5.0%；
--   * 时间统一 DATETIME / DATE，时区 Asia/Shanghai；
--   * 追加式表（事件、推送）只 INSERT，不改历史。
-- ============================================================

-- ------------------------------------------------------------
-- 1. astock_dividend：分红记录（每只股票每个报告期一行）
--
-- DPS 口径：公告「每 10 股派 X 元（含税）」→ X / 10；送股、转增不计入 DPS。
-- 一年多次分红（中期 + 年度）按「会计年度累加」，唯一键里用 plan_type 区分。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS astock_dividend (
    id                    BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    stock_code            VARCHAR(6)    NOT NULL COMMENT '6 位股票代码，如 002884',
    stock_name            VARCHAR(32)   DEFAULT NULL COMMENT '股票简称（冗余，便于排查时直接看）',
    report_year           SMALLINT      NOT NULL COMMENT '分红对应的会计年度（取报告期年份）',
    report_period         DATE          NOT NULL COMMENT '报告期（如 2025-12-31 年报、2025-06-30 中报）',
    plan_type             VARCHAR(16)   NOT NULL COMMENT '方案类型：ANNUAL=年报方案，INTERIM=中期方案',
    dps_cash              DECIMAL(38,18) NOT NULL DEFAULT 0 COMMENT '每股现金分红（税前，元/股）= 每10股派息 / 10',
    bonus_share_10        DECIMAL(38,18) NOT NULL DEFAULT 0 COMMENT '每 10 股送转股数（送股+转增），用于算现金占比、剔除高送转',
    eps                   DECIMAL(38,18) DEFAULT NULL COMMENT '该年度基本每股收益（元/股），算分红率用',
    payout_ratio          DECIMAL(38,18) DEFAULT NULL COMMENT '分红率（%）= DPS / 该年度 EPS × 100',
    cash_share_ratio      DECIMAL(38,18) DEFAULT NULL COMMENT '现金分红占利润分配比例（%）：按 1 元面值把送转折算成价值后算现金占比；100=纯现金',
    total_cash_dividend   DECIMAL(38,18) DEFAULT NULL COMMENT '现金分红总额（元），算「分红/自由现金流」用',
    plan_status           VARCHAR(16)   DEFAULT NULL COMMENT '方案进度（东财原文）：预案 / 股东大会通过 / 实施分配 等',
    plan_notice_date      DATE          DEFAULT NULL COMMENT '预案公告日',
    ex_date               DATE          DEFAULT NULL COMMENT '除权除息日：当日 ±3 个交易日内该股状态冻结',
    implemented_at        DATETIME      DEFAULT NULL COMMENT '实施完成时间（派息日/实施公告日）；NULL 表示尚未实施',
    data_version          INT           NOT NULL DEFAULT 1 COMMENT '数据版本号：同一报告期方案更正时递增，保留历史',
    created_at            DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '落库时间',
    updated_at            DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_astock_dividend_code_year_type (stock_code, report_year, plan_type),
    KEY idx_astock_dividend_year (report_year),
    KEY idx_astock_dividend_ex_date (ex_date),
    KEY idx_astock_dividend_code_period (stock_code, report_period)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='A股分红记录（DPS 口径：税前每股现金分红，不含送转）';

-- ------------------------------------------------------------
-- 2. astock_financial：财务快照（版本化，防更正覆盖）
--
-- 为什么版本化：财报更正/重述后，如果不留旧版本，就无法复现「当时为什么判入池」。
-- 同一 (stock_code, report_period) 出现新的公告日或数据变化时 data_version + 1。
--
-- 字段来源（东财免费接口，实测可用，见设计第 9 章）：
--   主要指标 ZYZBAjaxNew  → 营收/净利/扣非/毛利率/ROE/资产负债率/每股EBIT
--   资产负债表 GBALANCE    → 货币资金/应收/存货/商誉/净资产/有息负债/未分配利润/审计意见
--   现金流量表             → 经营现金流净额、购建长期资产支付的现金（capex）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS astock_financial (
    id                      BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    stock_code              VARCHAR(6)    NOT NULL COMMENT '6 位股票代码',
    report_period           DATE          NOT NULL COMMENT '报告期（如 2026-09-30）',
    report_type             VARCHAR(16)   NOT NULL COMMENT '报告类型：一季报 / 中报 / 三季报 / 年报',
    announce_date           DATE          DEFAULT NULL COMMENT '公告日（判断"是否为新披露"用）',
    data_version            INT           NOT NULL DEFAULT 1 COMMENT '数据版本号：同一报告期更正后递增，历史版本保留',
    revenue                 DECIMAL(38,18) DEFAULT NULL COMMENT '营业收入（元，累计值，年初至今）',
    revenue_yoy             DECIMAL(38,18) DEFAULT NULL COMMENT '营业收入同比（%）',
    net_profit              DECIMAL(38,18) DEFAULT NULL COMMENT '归母净利润（元，累计值）',
    net_profit_yoy          DECIMAL(38,18) DEFAULT NULL COMMENT '归母净利润同比（%），与去年同期比',
    deducted_net_profit     DECIMAL(38,18) DEFAULT NULL COMMENT '扣非归母净利润（元，累计值）',
    ocf                     DECIMAL(38,18) DEFAULT NULL COMMENT '经营活动现金流净额（元，累计值）',
    capex                   DECIMAL(38,18) DEFAULT NULL COMMENT '购建固定资产/无形资产等支付的现金（元，累计值），算自由现金流用',
    gross_margin            DECIMAL(38,18) DEFAULT NULL COMMENT '销售毛利率（%）',
    roe                     DECIMAL(38,18) DEFAULT NULL COMMENT '加权 ROE（%）。注意：季报是期间值，不能与年报直接比',
    ocf_to_net_profit       DECIMAL(38,18) DEFAULT NULL COMMENT '经营现金流 / 净利润（倍数，东财直接给出，1.01 表示 1.01 倍）',
    interest_bearing_debt   DECIMAL(38,18) DEFAULT NULL COMMENT '有息负债（元）= 短期借款+长期借款+应付债券+一年内到期非流动负债+租赁负债',
    cash                    DECIMAL(38,18) DEFAULT NULL COMMENT '货币资金（元）',
    accounts_rece           DECIMAL(38,18) DEFAULT NULL COMMENT '应收账款（元）',
    accounts_rece_yoy       DECIMAL(38,18) DEFAULT NULL COMMENT '应收账款同比（%）',
    inventory               DECIMAL(38,18) DEFAULT NULL COMMENT '存货（元）',
    inventory_yoy           DECIMAL(38,18) DEFAULT NULL COMMENT '存货同比（%）',
    goodwill                DECIMAL(38,18) DEFAULT NULL COMMENT '商誉（元）',
    equity                  DECIMAL(38,18) DEFAULT NULL COMMENT '归母净资产（元）',
    total_assets            DECIMAL(38,18) DEFAULT NULL COMMENT '总资产（元）',
    total_liabilities       DECIMAL(38,18) DEFAULT NULL COMMENT '总负债（元）',
    debt_ratio              DECIMAL(38,18) DEFAULT NULL COMMENT '资产负债率（%）',
    ebit                    DECIMAL(38,18) DEFAULT NULL COMMENT '息税前利润（元）。EBITDA 用它与净利取大者近似，见规则 C1 注释',
    share_capital           DECIMAL(38,18) DEFAULT NULL COMMENT '总股本（股），算分红总额/每股指标用',
    parent_retained_earnings DECIMAL(38,18) DEFAULT NULL COMMENT '母公司未分配利润（元）',
    audit_opinion           VARCHAR(64)   DEFAULT NULL COMMENT '审计意见类型；季报无审计意见时为 NULL（规则 E2 标记"未核验"）',
    created_at              DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '落库时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_astock_financial_code_period_version (stock_code, report_period, data_version),
    KEY idx_astock_financial_period (report_period),
    KEY idx_astock_financial_announce (announce_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='A股财务快照（版本化，比率类字段为百分数）';

-- ------------------------------------------------------------
-- 3. astock_quote：每日行情与派生值
--
-- price_time 区分两个基准：11:30（上午收盘，推送用的价格）与 15:00（全天收盘）。
-- dividend_yield 用「LF 口径 DPS ÷ 当日价格」算，是本模块的触发器。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS astock_quote (
    id              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    stock_code      VARCHAR(6)    NOT NULL COMMENT '6 位股票代码',
    stock_name      VARCHAR(32)   DEFAULT NULL COMMENT '股票简称（含 ST/*ST 前缀，用来自动识别风险警示）',
    trade_date      DATE          NOT NULL COMMENT '交易日',
    price_time      VARCHAR(8)    NOT NULL COMMENT '价格基准时点：11:30=上午收盘（推送用），15:00=全天收盘',
    close           DECIMAL(38,18) DEFAULT NULL COMMENT '成交价（元）；停牌当日为空',
    volume          DECIMAL(38,18) DEFAULT NULL COMMENT '成交量（手）',
    amount          DECIMAL(38,18) DEFAULT NULL COMMENT '成交额（元）',
    total_market_cap DECIMAL(38,18) DEFAULT NULL COMMENT '总市值（元），算「净现金/市值」加分项用',
    list_date       DATE          DEFAULT NULL COMMENT '上市日期（规则 E3「上市不足 5 年」用）',
    is_st           TINYINT       NOT NULL DEFAULT 0 COMMENT '是否 ST/*ST（1=是），由简称前缀自动判定',
    dps_used        DECIMAL(38,18) DEFAULT NULL COMMENT '本次算股息率用的 DPS（元/股，LF 口径）',
    dividend_yield  DECIMAL(38,18) DEFAULT NULL COMMENT '股息率（%）= dps_used / close × 100',
    in_pool         TINYINT       NOT NULL DEFAULT 0 COMMENT '当日判定后是否在池（1=在池），便于回溯',
    created_at      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '落库时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_astock_quote_code_date_time (stock_code, trade_date, price_time),
    KEY idx_astock_quote_date (trade_date),
    KEY idx_astock_quote_yield (trade_date, dividend_yield)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='A股每日行情与股息率派生值';

-- ------------------------------------------------------------
-- 4. astock_pool_event：池子事件（只追加，最新一条 = 当前状态）
--
-- 状态机（设计 6.1）：每只股票只有「是否在池」+「当前状态是否已确认」两个属性；
-- 确认只对当前这一次状态有效，状态一变就重新回到「每天推到你确认」。
-- reason_type 必须区分 PRICE / DIVIDEND / FINANCIAL —— 只写"已出池"分不清是
-- "涨了不划算"还是"公司变坏了"。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS astock_pool_event (
    id              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    stock_code      VARCHAR(6)    NOT NULL COMMENT '6 位股票代码',
    stock_name      VARCHAR(32)   DEFAULT NULL COMMENT '股票简称',
    event_type      VARCHAR(16)   NOT NULL COMMENT '事件类型：ENTER=入池，EXIT=出池',
    reason_type     VARCHAR(16)   NOT NULL COMMENT '原因大类：PRICE=价格因素（股息率跌破），DIVIDEND=分红变化（最严重），FINANCIAL=财务准入失效',
    reason_code     VARCHAR(32)   NOT NULL COMMENT '具体原因码，如 A1_DIVIDEND_STREAK / D1_GROSS_MARGIN_DECLINE / YIELD_BELOW_EXIT',
    reason_detail   VARCHAR(512)  DEFAULT NULL COMMENT '人读原因，如"D1 毛利率 3 年累计下滑 6.05pct（阈值 5）"',
    dividend_yield  DECIMAL(38,18) DEFAULT NULL COMMENT '事件时点股息率（%）',
    price           DECIMAL(38,18) DEFAULT NULL COMMENT '事件时点价格（元，11:30 收盘价）',
    event_time      DATETIME      NOT NULL COMMENT '事件生成时间（Asia/Shanghai）',
    confirmed       TINYINT       NOT NULL DEFAULT 0 COMMENT '是否已在后台点「已接收」（1=已确认，从推送中消失）',
    confirmed_at    DATETIME      DEFAULT NULL COMMENT '确认时间',
    created_at      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '落库时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_astock_event_code_time (stock_code, event_time),
    KEY idx_astock_event_confirmed (confirmed, event_time),
    KEY idx_astock_event_type (event_type, reason_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='A股投资池事件（追加式，最新一条=当前状态）';

-- ------------------------------------------------------------
-- 5. astock_push_log：推送批次（幂等 + 送达追踪）
--
-- 幂等规则（设计 6.3）：同一天重跑任务不能重复发信。
-- event_id = 0 的行是「批次标记行」，代表这一批次已经发过（哪怕当天没有事件、只有数据异常）；
-- 其余行记录该批次里包含了哪些事件，便于事后核对"当时推了什么"。
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS astock_push_log (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    push_date    DATE         NOT NULL COMMENT '推送日期（交易日）',
    push_time    VARCHAR(8)   NOT NULL COMMENT '推送时点，固定 12:00（用 11:30 收盘价）',
    stock_code   VARCHAR(16)  NOT NULL DEFAULT '-' COMMENT '股票代码；批次标记行用 -',
    event_id     BIGINT       NOT NULL DEFAULT 0 COMMENT '事件 ID；批次标记行用 0',
    sent_at      DATETIME     DEFAULT NULL COMMENT '发送时间',
    send_status  VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT '发送状态：SUCCESS / FAILED / SKIPPED',
    fail_reason  VARCHAR(512) DEFAULT NULL COMMENT '失败原因（仅 FAILED 时填，不记敏感信息）',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '落库时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_astock_push_date_time_event (push_date, push_time, event_id),
    KEY idx_astock_push_date (push_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='A股推送批次与送达记录（幂等键：日期+时点+事件）';
