package com.quantification.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link MockExchangeGateway#fallbackValuationPrice} 的估值兜底测试。
 *
 * <p>为什么重要：mock 的账户权益、保证金率、下单名义额全部来自"最新价 × 持仓"。
 * 启动瞬间行情缓存是空的、或接口抖动时，按 0 估值会把现货市值整块抹掉——
 * 2026-11-02 实测启动对账权益显示 18,591（真实 29,986），净值曲线被污染约 2.5 天。
 * 所以"拿不到价就退回开仓均价"是硬要求，不能悄悄退回 0。
 */
class MockValuationTest {

    @Test
    @DisplayName("有市场价 → 用市场价")
    void usesMarketPriceWhenPresent() {
        assertEquals(new BigDecimal("100"), MockExchangeGateway.fallbackValuationPrice(
                new BigDecimal("100"), new BigDecimal("90")));
    }

    @Test
    @DisplayName("市场价缺失（缓存为空 / 接口失败）→ 退回开仓均价，不按 0 估值")
    void fallsBackToAveragePriceWhenMarketPriceMissing() {
        assertEquals(new BigDecimal("90"), MockExchangeGateway.fallbackValuationPrice(
                null, new BigDecimal("90")));
    }

    @Test
    @DisplayName("市场价是 0（接口给了坏数据）→ 同样退回开仓均价")
    void treatsZeroMarketPriceAsMissing() {
        assertEquals(new BigDecimal("90"), MockExchangeGateway.fallbackValuationPrice(
                BigDecimal.ZERO, new BigDecimal("90")));
    }

    @Test
    @DisplayName("市场价和开仓均价都没有 → 才返回 0")
    void returnsZeroOnlyWhenNothingAvailable() {
        assertEquals(BigDecimal.ZERO, MockExchangeGateway.fallbackValuationPrice(null, null));
        assertEquals(BigDecimal.ZERO, MockExchangeGateway.fallbackValuationPrice(null, BigDecimal.ZERO));
    }
}
