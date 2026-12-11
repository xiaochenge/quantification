package com.quantification.astock.service;

import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.entity.AstockQuote;
import com.quantification.astock.mapper.AstockQuoteMapper;
import com.quantification.astock.rule.AstockAdmission;
import com.quantification.astock.rule.AstockRuleEngine;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 「为什么没进池」诊断（只读，后台用）。
 *
 * <p><b>为什么需要</b>：池子空的时候，光看"入池 0 只"没有信息量 ——
 * 是股息率没到？财务哪条卡住了？还是压根没拉到财务？这个类把一次完整判定
 * （A~E 每条规则的通过/不通过/未核验）摊开给后台看。
 *
 * <p><b>不联网</b>：只用库里已有的行情 + 分红 + 财务快照当场跑规则。
 * 缓存里没有财务数据时如实返回"未评估"，绝不偷偷去拉 —— 诊断接口必须快且无副作用。
 */
@Service
public class AstockAdmissionService {

    private final AstockQuoteMapper quoteMapper;
    private final AstockQuoteService quoteService;
    private final AstockDividendService dividendService;
    private final AstockFinancialService financialService;
    private final AstockRuleEngine ruleEngine;

    private final AstockIndustryService industryService;

    public AstockAdmissionService(AstockQuoteMapper quoteMapper,
                                  AstockQuoteService quoteService,
                                  AstockDividendService dividendService,
                                  AstockFinancialService financialService,
                                  AstockRuleEngine ruleEngine,
                                  AstockIndustryService industryService) {
        this.quoteMapper = quoteMapper;
        this.quoteService = quoteService;
        this.dividendService = dividendService;
        this.financialService = financialService;
        this.ruleEngine = ruleEngine;
        this.industryService = industryService;
    }

    /**
     * 一次诊断的结果。
     *
     * @param stockCode   股票代码
     * @param stockName   简称
     * @param tradeDate   行情日期（无行情时为 null）
     * @param price       价格（元）
     * @param dividendYield 股息率（%）
     * @param evaluated   是否真的跑了规则（false = 库里没有财务数据，未评估）
     * @param pass        财务准入是否通过
     * @param failedCode  第一条不通过的规则（通过时为 null）
     * @param failedDetail 不通过原因
     * @param outcomes    每条规则的明细
     */
    public record AdmissionView(String stockCode,
                                String stockName,
                                LocalDate tradeDate,
                                java.math.BigDecimal price,
                                java.math.BigDecimal dividendYield,
                                boolean evaluated,
                                boolean pass,
                                String failedCode,
                                String failedDetail,
                                List<RuleLine> outcomes) {
    }

    /**
     * 单条规则的展示行。
     *
     * @param code   规则码（如 D1_GROSS_MARGIN_DECLINE）
     * @param group  分组（A~E）
     * @param status PASS / FAIL / UNCHECKED
     * @param detail 人读说明
     */
    public record RuleLine(String code, String group, String status, String detail) {
    }

    /**
     * 诊断一只股票。
     *
     * @param stockCode 6 位代码
     * @param asOf      基准日（null = 今天）
     * @return 诊断结果；该股票完全没有任何数据时 evaluated=false
     */
    public AdmissionView inspect(String stockCode, LocalDate asOf) {
        LocalDate day = asOf == null ? LocalDate.now() : asOf;
        AstockQuote quote = quoteMapper.findLatest1130(stockCode);
        List<AstockFinancial> periods = financialService.load(List.of(stockCode))
                .getOrDefault(stockCode, List.of());
        List<AstockDividend> rows = dividendService.findByStock(stockCode);
        if (periods.isEmpty()) {
            return new AdmissionView(stockCode, quote == null ? null : quote.getStockName(),
                    quote == null ? null : quote.getTradeDate(),
                    quote == null ? null : quote.getClose(),
                    quote == null ? null : quote.getDividendYield(),
                    false, false, null, "库里没有该股票的财务快照（当日未评估，或从未进入候选）",
                    List.of());
        }
        AstockAdmission admission = ruleEngine.evaluate(stockCode,
                quote == null ? null : quote.getStockName(), day, periods, rows,
                quote == null ? null : quote.getListDate(),
                industryService.industryOf(stockCode));
        List<RuleLine> lines = admission.outcomes().stream()
                .map(outcome -> new RuleLine(outcome.code().name(), outcome.code().group(),
                        outcome.status().name(), outcome.detail()))
                .toList();
        return new AdmissionView(stockCode, quote == null ? null : quote.getStockName(),
                quote == null ? null : quote.getTradeDate(),
                quote == null ? null : quote.getClose(),
                quote == null ? null : quote.getDividendYield(),
                true, admission.pass(),
                admission.failedCode() == null ? null : admission.failedCode().name(),
                admission.failedDetail(), lines);
    }
}
