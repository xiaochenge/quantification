-- V12：A股行业映射（用于按行业给指标分档）
--
-- 为什么需要：
--   资产负债率这类指标不能一把尺子量所有行业 —— 银行天生 90%+、地产/建筑 80% 属常态、
--   消费制造 50% 才合理。2026-12-11 起 C3 按行业分档，需要先把行业落到库里。
--
-- 数据来源：东财业绩报表接口（RPT_LICO_FN_CPD）的 PUBLISHNAME，一天批量拉一次即可
-- （全市场约 12 页请求），不逐只查。

CREATE TABLE IF NOT EXISTS astock_industry (
    stock_code  VARCHAR(6)  NOT NULL COMMENT '6 位股票代码',
    industry    VARCHAR(32) NOT NULL COMMENT '东财行业名（业绩报表 PUBLISHNAME），如 银行Ⅱ / 化学制品',
    report_date DATE        DEFAULT NULL COMMENT '行业名取自哪个报告期',
    updated_at  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
    PRIMARY KEY (stock_code),
    KEY idx_astock_industry_name (industry)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='A股行业映射（按行业分档的依据）';
