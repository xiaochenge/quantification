package com.quantification.astock.rule;

import com.quantification.astock.model.AstockRuleCode;

/**
 * 单条规则的判定结果。
 *
 * <p>三态而不是布尔：<b>PASS（通过）</b>、<b>FAIL（不通过）</b>、
 * <b>UNCHECKED（v1 没有可用数据源，未核验）</b>。
 * 单独分出 UNCHECKED 是为了诚实 —— 质押比例、立案调查这两项抓不到，
 * 标"未核验"而不是标"通过"，也不会因为它们阻断所有公司。
 *
 * @param code   规则码
 * @param status 判定结果
 * @param detail 人读说明，如「43.2% &lt; 50%，实际 22.1%」
 */
public record AstockRuleOutcome(AstockRuleCode code, Status status, String detail) {

    /** 判定结果。 */
    public enum Status {
        /** 通过。 */
        PASS,
        /** 不通过（含"数据缺失"，因为缺数据 = 不通过，不得默认放行）。 */
        FAIL,
        /** v1 无数据源，未核验。 */
        UNCHECKED
    }

    /** 构造"通过"。 */
    public static AstockRuleOutcome pass(AstockRuleCode code, String detail) {
        return new AstockRuleOutcome(code, Status.PASS, detail);
    }

    /** 构造"不通过"。 */
    public static AstockRuleOutcome fail(AstockRuleCode code, String detail) {
        return new AstockRuleOutcome(code, Status.FAIL, detail);
    }

    /** 构造"未核验"。 */
    public static AstockRuleOutcome unchecked(AstockRuleCode code, String detail) {
        return new AstockRuleOutcome(code, Status.UNCHECKED, detail);
    }

    /** @return 是否通过 */
    public boolean passed() {
        return status == Status.PASS;
    }

    /** @return 是否不通过（未核验不算） */
    public boolean failed() {
        return status == Status.FAIL;
    }
}
