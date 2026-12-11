package com.quantification.astock.service;

import com.quantification.astock.client.AstockEastMoneyClient;
import com.quantification.astock.mapper.AstockIndustryMapper;
import com.quantification.astock.mapper.AstockIndustryMapper.IndustryRow;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * A股行业映射的采集与查询（表 {@code astock_industry}）。
 *
 * <p><b>用途</b>：资产负债率等指标要按行业分档，不能一把尺子量所有行业。
 *
 * <p><b>成本</b>：一天一次批量拉（约 12 页请求，2 秒节流下约 24 秒），不逐只查。
 * 行业名变化极少，所以整表读进内存给规则引擎用。
 */
@Service
public class AstockIndustryService {

    private static final Logger log = LoggerFactory.getLogger(AstockIndustryService.class);

    /** 单批写入行数（避免超大 SQL）。 */
    private static final int BATCH_SIZE = 500;

    private final AstockIndustryMapper industryMapper;

    private final AstockEastMoneyClient client;

    public AstockIndustryService(AstockIndustryMapper industryMapper, AstockEastMoneyClient client) {
        this.industryMapper = industryMapper;
        this.client = client;
    }

    /**
     * 同步行业映射：按最近可用的报告期批量拉取并落库。
     *
     * <p>为什么要试多个报告期：不同季度东财的业绩报表覆盖度不一样，某个报告期可能没数据；
     * 行业名本身变化很慢，拿到任意一期可用的即可。
     *
     * @param asOf 评估基准日
     * @return 写入/更新的行数；全部报告期都拿不到数据时返回 0
     */
    public int sync(LocalDate asOf) {
        for (LocalDate reportDate : candidateReportDates(asOf)) {
            Map<String, String> mapping;
            try {
                mapping = client.fetchIndustries(reportDate);
            } catch (RuntimeException e) {
                log.warn("拉取 {} 行业映射失败：{}", reportDate, e.getMessage());
                continue;
            }
            if (mapping.isEmpty()) {
                continue;
            }
            List<IndustryRow> rows = new ArrayList<>(mapping.size());
            mapping.forEach((code, industry) -> rows.add(new IndustryRow(code, industry, reportDate)));
            for (int from = 0; from < rows.size(); from += BATCH_SIZE) {
                industryMapper.upsertBatch(rows.subList(from, Math.min(from + BATCH_SIZE, rows.size())));
            }
            log.info("行业映射同步：{} 报告期 {} 条", reportDate, rows.size());
            return rows.size();
        }
        log.warn("行业映射同步：最近几个报告期都没有数据，保留旧映射");
        return 0;
    }

    /**
     * 整表读进内存（约 5000 行），供规则引擎按代码查。
     *
     * @return 股票代码 → 行业名
     */
    public Map<String, String> loadAll() {
        Map<String, String> result = new HashMap<>();
        for (IndustryRow row : industryMapper.findAll()) {
            result.put(row.stockCode(), row.industry());
        }
        return result;
    }

    /**
     * 查单只股票的行业（诊断接口用）。
     *
     * @param stockCode 6 位代码
     * @return 行业名；没有返回 null
     */
    public String industryOf(String stockCode) {
        return industryMapper.findIndustry(stockCode);
    }

    /** 最近几个可能已有数据的报告期（从近到远）。 */
    private static List<LocalDate> candidateReportDates(LocalDate asOf) {
        List<LocalDate> dates = new ArrayList<>();
        int year = asOf.getYear();
        int[] months = {9, 6, 3, 12};
        for (int month : months) {
            LocalDate date = LocalDate.of(year, month, 1);
            date = date.withDayOfMonth(date.lengthOfMonth());
            if (!date.isAfter(asOf)) {
                dates.add(date);
            }
        }
        LocalDate lastYearEnd = LocalDate.of(year - 1, 12, 31);
        if (!lastYearEnd.isAfter(asOf)) {
            dates.add(lastYearEnd);
        }
        return dates;
    }
}
