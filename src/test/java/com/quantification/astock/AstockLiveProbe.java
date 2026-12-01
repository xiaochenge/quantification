package com.quantification.astock;

import com.quantification.astock.client.AstockEastMoneyClient;
import com.quantification.astock.model.AstockRawRows.BalanceRow;
import com.quantification.astock.model.AstockRawRows.CashflowRow;
import com.quantification.astock.model.AstockRawRows.DividendPlan;
import com.quantification.astock.model.AstockRawRows.IndicatorRow;
import com.quantification.astock.model.AstockRawRows.QuoteSnapshot;
import java.util.List;

/**
 * 联网自检工具（不属于测试，surefire 不会跑它）。
 *
 * <p>用途：上线前/接口字段变化时，手工跑一遍，确认东财接口真的还能解析出数。
 * 运行方式见 docs/astock-design.md 第 12 章的验收说明。
 */
public final class AstockLiveProbe {

    private AstockLiveProbe() {
    }

    /**
     * @param args 无
     */
    public static void main(String[] args) {
        AstockProperties props = new AstockProperties(true, false, "11:30", "12:00", 5.0, 4.7, 30, 100, 3, 400, 15,
                new AstockProperties.Rules(5, -5, 40, 95, 80, 1.0, 30, 0.9, 85, 10, 10, 10, 1.5, 50, 5, 5, 3,
                        -15, 2, 0.8, 2, 10, 3));
        AstockEastMoneyClient client = new AstockEastMoneyClient(props, 5000);

        System.out.println("=== 交易日 ===");
        System.out.println(client.fetchLatestIndexTradeDate());

        System.out.println("=== 全市场行情 ===");
        List<QuoteSnapshot> quotes = client.fetchQuotes();
        System.out.println("count=" + quotes.size());
        quotes.stream().filter(q -> "002884".equals(q.stockCode())).forEach(System.out::println);
        quotes.stream().limit(2).forEach(System.out::println);

        System.out.println("=== 2025 年分红（凌霄） ===");
        List<DividendPlan> plans = client.fetchDividendPlans(2025);
        System.out.println("count=" + plans.size());
        plans.stream().filter(p -> "002884".equals(p.stockCode())).forEach(System.out::println);

        System.out.println("=== 主要指标（凌霄最近 3 期） ===");
        List<IndicatorRow> indicators = client.fetchIndicators("002884");
        indicators.stream().limit(3).forEach(System.out::println);

        System.out.println("=== 资产负债表（凌霄最近 1 期） ===");
        List<BalanceRow> balances = client.fetchBalanceSheets("002884");
        System.out.println("count=" + balances.size());
        if (!balances.isEmpty()) {
            System.out.println(balances.get(0));
        }

        System.out.println("=== 现金流量表（凌霄最近 1 期） ===");
        List<CashflowRow> cashflows = client.fetchCashflows("002884");
        System.out.println("count=" + cashflows.size());
        if (!cashflows.isEmpty()) {
            System.out.println(cashflows.get(0));
        }
    }
}
