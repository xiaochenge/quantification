package com.quantification.astock.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.quantification.astock.AstockTestSupport;
import com.quantification.astock.entity.AstockFinancial;
import java.time.LocalDate;
import java.util.ArrayList;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 财务缓存刷新策略测试。
 *
 * <p>对应 2026-12-01 部署事故：指标接口只抓到 2 期年报，B1"5 年累计"永远失败，
 * 全市场一只都进不了池。现在"条数不够"也会触发重拉，这个用例把它钉住。
 */
class AstockFinancialServiceTest {

    private final AstockFinancialService service =
            new AstockFinancialService(null, null, AstockTestSupport.props());

    @Test
    @DisplayName("缓存为空：要拉")
    void emptyCacheNeedsRefresh() {
        assertThat(service.needsRefresh(List.of(), LocalDate.of(2026, 12, 1))).isTrue();
    }

    @Test
    @DisplayName("只有 2 期年报（数据不完整）：要拉，哪怕最新一期很新")
    void incompleteCacheNeedsRefresh() {
        List<AstockFinancial> cached = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(false).subList(3, 5));

        assertThat(cached).hasSize(2);
        assertThat(cached.get(0).getReportPeriod()).isAfter(LocalDate.of(2024, 1, 1));
        assertThat(service.needsRefresh(cached, LocalDate.of(2026, 12, 1)))
                .as("条数不足 10 期视为不完整，必须重拉")
                .isTrue();
    }

    @Test
    @DisplayName("完整且最新的缓存：不重拉（稳态每天不重复打接口）")
    void completeFreshCacheSkipsRefresh() {
        List<AstockFinancial> cached = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));
        // 再补几个季度，凑够 10 期以上（真实缓存是 5 年年报 + 若干季报）
        int[][] quarters = {{2026, 6}, {2026, 3}, {2025, 9}, {2025, 6}, {2025, 3}};
        for (int[] q : quarters) {
            AstockFinancial row = AstockTestSupport.interim2026Q3();
            row.setReportPeriod(LocalDate.of(q[0], q[1], 1));
            cached.add(row);
        }
        cached.sort(java.util.Comparator.comparing(AstockFinancial::getReportPeriod).reversed());

        assertThat(cached.size()).isGreaterThanOrEqualTo(10);
        assertThat(service.needsRefresh(cached, LocalDate.of(2026, 12, 1)))
                .as("10 期以上 + 最新一期才 2 个月 → 稳态不重拉")
                .isFalse();
    }

    @Test
    @DisplayName("轻量探测：报告期和缓存一样就不拉详情（每天省掉 4 个接口）")
    void probeSkipsWhenReportUnchanged() {
        List<AstockFinancial> cached = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));

        assertThat(service.hasNewerReport(cached, LocalDate.of(2026, 9, 30))).isFalse();
        assertThat(service.hasNewerReport(cached, LocalDate.of(2026, 12, 31))).isTrue();
        assertThat(service.hasNewerReport(List.of(), LocalDate.of(2026, 9, 30))).isTrue();
    }

    @Test
    @DisplayName("探测失败（null）不当作有新报告，交给时间兜底")
    void probeFailureIsNotNewer() {
        List<AstockFinancial> cached = new ArrayList<>(AstockTestSupport.lingxiaoPeriods(true));

        assertThat(service.hasNewerReport(cached, null)).isFalse();
    }

    @Test
    @DisplayName("回归：老报告期没有指标行（indicator=null）时合并不能 NPE（2026-12-11 实际踩到）")
    void mergeToleratesNullIndicatorForOldPeriod() {
        LocalDate old = LocalDate.of(2020, 12, 31);
        com.quantification.astock.model.AstockRawRows.BalanceRow balance =
                new com.quantification.astock.model.AstockRawRows.BalanceRow(old,
                        AstockTestSupport.yi(1), AstockTestSupport.yi(2), AstockTestSupport.pct(3), AstockTestSupport.yi(4), AstockTestSupport.pct(5), AstockTestSupport.yi(6),
                        AstockTestSupport.yi(7), AstockTestSupport.yi(8), AstockTestSupport.yi(9), BigDecimal.TEN, AstockTestSupport.yi(11), AstockTestSupport.yi(12), "标准无保留意见");
        com.quantification.astock.model.AstockRawRows.CashflowRow cashflow =
                new com.quantification.astock.model.AstockRawRows.CashflowRow(old, AstockTestSupport.yi(13), AstockTestSupport.yi(14));
        com.quantification.astock.model.AstockRawRows.IncomeRow income =
                new com.quantification.astock.model.AstockRawRows.IncomeRow(old, AstockTestSupport.yi(15), AstockTestSupport.yi(16), AstockTestSupport.yi(17), null);

        AstockFinancial merged = AstockFinancialService.merge("002884", old, null, balance, cashflow, income);

        assertThat(merged.getReportType()).as("没有指标行时用报告期月份推类型").isEqualTo("年报");
        assertThat(merged.getOcf()).isEqualByComparingTo(AstockTestSupport.yi(13));
        assertThat(merged.getNetProfit()).isEqualByComparingTo(AstockTestSupport.yi(16));
        assertThat(merged.getDeductedNetProfit()).isEqualByComparingTo(AstockTestSupport.yi(17));
        assertThat(merged.getEbit()).as("没有指标接口就没有每股 EBIT，不能算 EBIT").isNull();
        assertThat(merged.getGrossMargin()).isNull();
    }
}
