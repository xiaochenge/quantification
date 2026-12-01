package com.quantification.astock.rule;

import com.quantification.astock.model.AstockRuleCode;
import java.util.List;

/**
 * 一次财务准入的总体结论（设计第 3、4 章）。
 *
 * <p>输出的语义是<b>「财务准入通过 / 不通过 + 原因」</b>，不是"可以买"：
 * 本模块只负责<b>排除</b>，另一个 agent 负责<b>确认</b>。
 *
 * <p>只要有一条 FAIL 就整体不通过；UNCHECKED 不影响结论，但会被记录下来
 * （邮件末尾提示"未核验项"），交给人工看 —— 假装通过比不通过更危险。
 *
 * @param pass         是否通过
 * @param failedCode   第一条不通过的规则（通过时为 null）
 * @param failedDetail 不通过的具体原因（通过时为 null）
 * @param outcomes     全部规则的判定明细（按 A~E 顺序）
 */
public record AstockAdmission(boolean pass,
                              AstockRuleCode failedCode,
                              String failedDetail,
                              List<AstockRuleOutcome> outcomes) {

    /**
     * 构造结论：从明细里挑出第一条 FAIL 作为主原因。
     *
     * @param outcomes 明细
     * @return 结论
     */
    public static AstockAdmission of(List<AstockRuleOutcome> outcomes) {
        AstockRuleOutcome firstFail = outcomes.stream()
                .filter(AstockRuleOutcome::failed)
                .findFirst()
                .orElse(null);
        if (firstFail == null) {
            return new AstockAdmission(true, null, null, List.copyOf(outcomes));
        }
        return new AstockAdmission(false, firstFail.code(), firstFail.detail(), List.copyOf(outcomes));
    }

    /**
     * @return 未核验的规则（v1 无数据源的那几条），用于邮件提示
     */
    public List<AstockRuleOutcome> unchecked() {
        return outcomes.stream().filter(o -> o.status() == AstockRuleOutcome.Status.UNCHECKED).toList();
    }
}
