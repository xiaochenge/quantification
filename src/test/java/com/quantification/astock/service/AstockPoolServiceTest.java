package com.quantification.astock.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.quantification.astock.model.AstockEventType;
import com.quantification.astock.model.AstockReasonType;
import com.quantification.astock.model.AstockRuleCode;
import com.quantification.astock.service.AstockPoolService.Decision;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 池子状态机测试（设计 3.2 滞回、6.1 状态机、6.2 三类出池原因）。
 *
 * <p>这部分逻辑一旦错了，表现是"天天进出"或"该提醒的时候没提醒"，都很贵。
 */
class AstockPoolServiceTest {

    /** 入池门槛 5.0%。 */
    private static final double ENTRY = 5.0;

    /** 出池门槛 4.7%。 */
    private static final double EXIT = 4.7;

    @Test
    @DisplayName("不在池 + 财务通过 + 股息率 5.0%：入池，原因为 QUALIFIED")
    void entersAtThreshold() {
        Decision decision = AstockPoolService.decide(false, bd("5.00"), true, null, null, null, ENTRY, EXIT);

        assertThat(decision.changed()).isTrue();
        assertThat(decision.type()).isEqualTo(AstockEventType.ENTER);
        assertThat(decision.reasonType()).isEqualTo(AstockReasonType.QUALIFIED);
        assertThat(decision.reasonCode()).isEqualTo("ENTER_QUALIFIED");
    }

    @Test
    @DisplayName("不在池 + 股息率 4.9%：不入池（还没到 5%）")
    void doesNotEnterBelowEntry() {
        Decision decision = AstockPoolService.decide(false, bd("4.90"), true, null, null, null, ENTRY, EXIT);

        assertThat(decision.changed()).isFalse();
    }

    @Test
    @DisplayName("在池 + 股息率 4.8%：留在池里（滞回区间内，不抖动）")
    void staysInHysteresisBand() {
        Decision decision = AstockPoolService.decide(true, bd("4.80"), true, null, null, null, ENTRY, EXIT);

        assertThat(decision.changed()).isFalse();
    }

    @Test
    @DisplayName("在池 + 股息率 4.69%：出池，原因是 PRICE")
    void exitsOnPrice() {
        Decision decision = AstockPoolService.decide(true, bd("4.69"), true, null, null, null, ENTRY, EXIT);

        assertThat(decision.type()).isEqualTo(AstockEventType.EXIT);
        assertThat(decision.reasonType()).isEqualTo(AstockReasonType.PRICE);
        assertThat(decision.reasonCode()).isEqualTo("YIELD_BELOW_EXIT");
    }

    @Test
    @DisplayName("在池 + 财务失效：出池，原因是 FINANCIAL，带具体规则码")
    void exitsOnFinancial() {
        Decision decision = AstockPoolService.decide(true, bd("6.20"), false,
                AstockRuleCode.D1_GROSS_MARGIN_DECLINE, "毛利率 3 年累计下滑 6.05pct", null, ENTRY, EXIT);

        assertThat(decision.type()).isEqualTo(AstockEventType.EXIT);
        assertThat(decision.reasonType()).isEqualTo(AstockReasonType.FINANCIAL);
        assertThat(decision.reasonCode()).isEqualTo("D1_GROSS_MARGIN_DECLINE");
    }

    @Test
    @DisplayName("在池 + 分红下调 + 财务失效：优先报 DIVIDEND（最严重那类）")
    void dividendChangeWinsOverFinancial() {
        Decision decision = AstockPoolService.decide(true, bd("6.20"), false,
                AstockRuleCode.D1_GROSS_MARGIN_DECLINE, "毛利率下滑", "分红预案下调：1.00 → 0.70 元", ENTRY, EXIT);

        assertThat(decision.reasonType()).isEqualTo(AstockReasonType.DIVIDEND);
        assertThat(decision.detail()).contains("0.70");
    }

    @Test
    @DisplayName("在池但停牌（无价格）：不动，等复牌")
    void suspendedStockKeepsState() {
        Decision decision = AstockPoolService.decide(true, null, true, null, null, null, ENTRY, EXIT);

        assertThat(decision.changed()).isFalse();
    }

    @Test
    @DisplayName("不在池 + 财务不通过：即使股息率 10% 也不进池（闸门优先）")
    void financialGateBlocksHighYield() {
        Decision decision = AstockPoolService.decide(false, bd("10.00"), false,
                AstockRuleCode.B1_OCF_TO_NP, "5 年 OCF/净利 0.5", null, ENTRY, EXIT);

        assertThat(decision.changed()).isFalse();
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }
}
