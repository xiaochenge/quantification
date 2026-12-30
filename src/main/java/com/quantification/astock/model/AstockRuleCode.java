package com.quantification.astock.model;

/**
 * 财务准入规则码（设计第 4 章 A~E 组），对应 {@code astock_pool_event.reason_code}。
 *
 * <p>每个码都带一句人读标题，直接进邮件正文 —— 你看到「D1 毛利率 3 年累计下滑」
 * 就知道该去看什么，不用回来翻代码。
 */
public enum AstockRuleCode {

    /** A1 连续现金分红年数（≥5 年，中途断一年即不通过；亏损年份不算连续）。 */
    A1_DIVIDEND_STREAK("A", "连续现金分红年数不足"),
    /** A2 近 5 年 DPS 稳定性（单年回落、最大回撤；用 DPS 不用分红总额，总额会被股本扩张虚增）。 */
    A2_DPS_CHANGE("A", "每股分红稳定性不足"),
    /** A3 分红率（DPS/EPS）只校验上限 ≤95%（无下限）；>100% 直接排除。 */
    A3_PAYOUT_RANGE("A", "分红率超过上限"),
    /**
     * A4 现金分红占<b>分配方案</b>的比例（≥80%，排除靠高送转充数的公司）。
     *
     * <p>分母是「现金分红 + 送转股按 1 元面值折算」，<b>不是利润</b>；
     * 「分红 ÷ 利润」是 A3 分红率（只卡上限，不设下限）。
     */
    A4_CASH_SHARE("A", "现金分红占分配方案比例不足（高送转充数）"),
    /** A5 分红 / 自由现金流（≤1.0，超过 = 吃老本或借债分红）。 */
    A5_DIVIDEND_TO_FCF("A", "分红超过自由现金流"),
    /** A6 分红率 3 年变化幅度（≤30pct，突增=套现信号，突降=不可持续）。 */
    A6_PAYOUT_STABILITY("A", "分红率 3 年波动过大"),
    /** B1 经营现金流/净利润 5 年累计（≥0.9）。 */
    B1_OCF_TO_NP("B", "经营现金流长期低于净利润"),
    /** B2 扣非净利润/净利润（≥85%）。 */
    B2_DEDUCTED_RATIO("B", "扣非净利润占比过低（利润靠非经常性损益）"),
    /** B3 应收账款增速 − 营收增速（≤+30pct；2026-12-17 由 10 放宽）。 */
    B3_RECEIVABLES_GROWTH("B", "应收账款增速显著快于营收"),
    /** B4 存货增速 − 营收增速（≤+10pct）。 */
    B4_INVENTORY_GROWTH("B", "存货增速显著快于营收"),
    /** B5 商誉余额/净资产（≤10%）；是资产负债表上的商誉，不是收购溢价率。 */
    B5_GOODWILL_RATIO("B", "商誉占净资产过高"),
    /** C1 有息负债/EBITDA（≤1.5）。 */
    C1_DEBT_TO_EBITDA("C", "有息负债相对盈利过高"),
    /** C2 净现金：最新一期 ≥0；若为负，去年同期也为负且最近 4 期平均 ≥0 才通过（季节性不误杀）。 */
    C2_NET_CASH("C", "净现金不足"),
    /** C3 资产负债率（≤50%）。 */
    C3_DEBT_RATIO("C", "资产负债率过高"),
    /** D1 近 3 年毛利率累计下滑（>8pct 即失效；2026-12-11 由 5 放宽）。 */
    D1_GROSS_MARGIN_DECLINE("D", "毛利率 3 年累计下滑超阈值"),
    /** D2 净利润同比（连续 2 期 < −15% 失效）。 */
    D2_PROFIT_YOY("D", "净利润同比连续两期大幅下滑"),
    /** D3 经营现金流/净利润（连续 2 期 < 0.8 失效）。 */
    D3_OCF_TO_NP_TREND("D", "经营现金流/净利润连续两期偏低"),
    /** D4 ROE 趋势（3 年斜率向下且 <10% 失效）。 */
    D4_ROE_TREND("D", "ROE 趋势向下且低于 10%"),
    /** E1 ST / *ST / 退市风险警示。 */
    E1_ST_STATUS("E", "ST/*ST 风险警示"),
    /** E2 近 3 年审计意见非"标准无保留"。 */
    E2_AUDIT_OPINION("E", "审计意见非标准无保留"),
    /** E3 上市不足 4 年。 */
    E3_LISTED_YEARS("E", "上市不足 4 年"),
    /** E4 控股股东质押比例 > 50%（v1 无免费数据源，标记未核验）。 */
    E4_PLEDGE_RATIO("E", "控股股东质押比例过高"),
    /** E5 证监会立案调查 / 近 1 年公开谴责（v1 无免费数据源，标记未核验）。 */
    E5_INVESTIGATION("E", "立案调查或公开谴责"),
    /** E6 数据缺失（缺数据 = 不通过，不得默认放行）。 */
    E6_DATA_MISSING("E", "关键数据缺失"),
    /** E7 扣非归母净利润 ≤ 0（剔除一次性损益后主业亏损，不可能是可持续分红标的）。 */
    E7_DEDUCTED_LOSS("E", "扣非净利润为负（主业实质亏损）");

    /** 所属分组（A 分红 / B 现金流质量 / C 负债与资产 / D 趋势 / E 排除项）。 */
    private final String group;

    /** 人读标题，进邮件正文。 */
    private final String title;

    AstockRuleCode(String group, String title) {
        this.group = group;
        this.title = title;
    }

    /** @return 所属分组字母 */
    public String group() {
        return group;
    }

    /** @return 人读标题 */
    public String title() {
        return title;
    }
}
