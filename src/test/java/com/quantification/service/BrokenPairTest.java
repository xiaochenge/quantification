package com.quantification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.quantification.service.TradingLoopService.BrokenLeg;
import com.quantification.service.TradingLoopService.Legs;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link TradingLoopService#brokenLegs} 与 {@link TradingLoopService#legsOf} 的单元测试。
 *
 * <p><b>为什么重要</b>：这两个方法是"单边敞口体检"的核心——判断"某个币是不是从两腿配对
 * 退化成了单腿"（强平 / ADL 的典型症状）。判错的代价是双向的：
 * <ul>
 *   <li>漏判 → 留下一条纯方向敞口，与"宁可空仓也不亏钱"的铁律直接冲突；</li>
 *   <li>误判 → 去平一个本来正常的仓位，白交一次摩擦成本。</li>
 * </ul>
 * 因此把边界（首轮、本来就单腿、已完全平仓、新增币种）都钉死测出来。
 */
class BrokenPairTest {

    private static final BigDecimal ONE = BigDecimal.ONE;

    @Test
    @DisplayName("上一轮配对、本轮只剩现货 → SPOT_ONLY（空头腿被 ADL/强平打掉）")
    void pairedToSpotOnly() {
        Map<String, BrokenLeg> broken = TradingLoopService.brokenLegs(
                Map.of("BTCUSDT", new Legs(true, true)),
                Map.of("BTCUSDT", new Legs(true, false)));

        assertEquals(Map.of("BTCUSDT", BrokenLeg.SPOT_ONLY), broken);
    }

    @Test
    @DisplayName("上一轮配对、本轮只剩合约 → PERP_ONLY（现货腿被卖掉）")
    void pairedToPerpOnly() {
        Map<String, BrokenLeg> broken = TradingLoopService.brokenLegs(
                Map.of("ETHUSDT", new Legs(true, true)),
                Map.of("ETHUSDT", new Legs(false, true)));

        assertEquals(Map.of("ETHUSDT", BrokenLeg.PERP_ONLY), broken);
    }

    @Test
    @DisplayName("上一轮配对、本轮两腿都没了 → 已完全平仓，不是事故")
    void pairedToNothingIsNotBroken() {
        Map<String, BrokenLeg> broken = TradingLoopService.brokenLegs(
                Map.of("SOLUSDT", new Legs(true, true)),
                Map.of());

        assertTrue(broken.isEmpty());
    }

    @Test
    @DisplayName("两轮都配对 → 健康，不报")
    void stillPairedIsHealthy() {
        Map<String, BrokenLeg> broken = TradingLoopService.brokenLegs(
                Map.of("DOGEUSDT", new Legs(true, true)),
                Map.of("DOGEUSDT", new Legs(true, true)));

        assertTrue(broken.isEmpty());
    }

    @Test
    @DisplayName("上一轮本来就只有一条腿 → 不是本轮事故，不报")
    void singleBeforeIsIgnored() {
        Map<String, BrokenLeg> broken = TradingLoopService.brokenLegs(
                Map.of("XRPUSDT", new Legs(true, false)),
                Map.of("XRPUSDT", new Legs(false, false)));

        assertTrue(broken.isEmpty());
    }

    @Test
    @DisplayName("本轮才出现的新交易对 → 不在对比范围，不报")
    void newSymbolIsIgnored() {
        Map<String, BrokenLeg> broken = TradingLoopService.brokenLegs(
                Map.of(),
                Map.of("NEARUSDT", new Legs(true, false)));

        assertTrue(broken.isEmpty());
    }

    @Test
    @DisplayName("legsOf 把现货（基础币）与合约（交易对）合成一条配对记录")
    void legsOfPairsSpotAndPerp() {
        Map<String, BigDecimal> spot = new LinkedHashMap<>();
        spot.put("BTC", ONE);
        Map<String, BigDecimal> perp = new LinkedHashMap<>();
        perp.put("BTCUSDT", ONE);

        Map<String, Legs> legs = TradingLoopService.legsOf(spot, perp);

        assertEquals(1, legs.size());
        Legs btc = legs.get("BTCUSDT");
        assertTrue(btc.paired(), "现货 1 BTC + 合约 1 BTCUSDT 应判定为配对");
    }

    @Test
    @DisplayName("legsOf 把没人对冲的现货币补成\"只有现货腿\"（首轮只记录、不会自动平）")
    void legsOfKeepsUnhedgedSpot() {
        Map<String, BigDecimal> spot = new LinkedHashMap<>();
        spot.put("DOT", ONE);
        Map<String, BigDecimal> perp = new LinkedHashMap<>();
        perp.put("BTCUSDT", ONE);

        Map<String, Legs> legs = TradingLoopService.legsOf(spot, perp);

        assertEquals(2, legs.size());
        assertFalse(legs.get("DOTUSDT").perp(), "DOT 没有合约腿");
        assertTrue(legs.get("DOTUSDT").single(), "只有现货腿应判定为单腿");
        assertNull(legs.get("DOT"));
    }

    @Test
    @DisplayName("现货余额为 0 不算持有（避免把平掉的仓位当成现货腿还在）")
    void zeroSpotIsNotHeld() {
        Map<String, BigDecimal> spot = new LinkedHashMap<>();
        spot.put("BTC", BigDecimal.ZERO);
        Map<String, BigDecimal> perp = new LinkedHashMap<>();
        perp.put("BTCUSDT", ONE);

        Map<String, Legs> legs = TradingLoopService.legsOf(spot, perp);

        assertEquals(new Legs(false, true), legs.get("BTCUSDT"));
    }
}
