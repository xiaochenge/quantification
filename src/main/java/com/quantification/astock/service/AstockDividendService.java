package com.quantification.astock.service;

import com.quantification.astock.client.AstockEastMoneyClient;
import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.mapper.AstockDividendMapper;
import com.quantification.astock.model.AstockRawRows.DividendPlan;
import com.quantification.astock.rule.AstockDividendMath;
import com.quantification.astock.rule.AstockDividendMath.YearDividend;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 分红数据的采集与口径计算（表 {@code astock_dividend}）。
 *
 * <p>职责边界：只负责"把分红记录变成可用的 DPS"，不做入池判断。
 * 判断在 {@code AstockRuleEngine}，状态变化在 {@code AstockPoolService}。
 *
 * <p><b>采集节奏</b>：按会计年度整年批量拉（一年全市场约 10 页），不是逐只查。
 * 每天跑一次也不会触发限流，还能自动跟上"预案 → 实施"的进度变化。
 */
@Service
public class AstockDividendService {

    private static final Logger log = LoggerFactory.getLogger(AstockDividendService.class);

    /** 只保留沪深 A 股个股代码（0/3/6 开头）；北交所 920/8/4 开头与 ETF 都排除。 */
    private static final Pattern A_SHARE_CODE = Pattern.compile("^[036]\\d{5}$");

    /** 除权日前后冻结的交易日数（设计 6.4：±3 个交易日）。 */
    private static final int EX_DATE_FREEZE_DAYS = 3;

    /** 分红记录数据访问。 */
    private final AstockDividendMapper dividendMapper;

    /** 模块参数（取分红新鲜度窗口）。 */
    private final com.quantification.astock.AstockProperties properties;

    /** 东财客户端。 */
    private final AstockEastMoneyClient client;

    public AstockDividendService(AstockDividendMapper dividendMapper, AstockEastMoneyClient client,
                                 com.quantification.astock.AstockProperties properties) {
        this.dividendMapper = dividendMapper;
        this.client = client;
        this.properties = properties;
    }

    /**
     * 同步最近若干个会计年度的分红方案并落库。
     *
     * @param currentYear 当前会计年度（如 2026）
     * @param yearsBack   往前看几年（建议 3：够算 LF DPS、3 年 DPS 变化、连续分红年数）
     * @return 写入/更新的记录数
     */
    public int syncRecentYears(int currentYear, int yearsBack) {
        int written = 0;
        for (int year = currentYear - yearsBack; year <= currentYear; year++) {
            List<DividendPlan> plans;
            try {
                plans = client.fetchDividendPlans(year);
            } catch (RuntimeException e) {
                // 单个年度失败不影响其它年度，也不影响整个任务
                log.warn("拉取 {} 年分红方案失败：{}", year, e.getMessage());
                continue;
            }
            for (DividendPlan plan : plans) {
                AstockDividend entity = toEntity(plan);
                if (entity == null) {
                    continue;
                }
                dividendMapper.upsert(entity);
                written++;
            }
            log.info("分红同步：{} 年 {} 条", year, plans.size());
        }
        return written;
    }

    /**
     * 批量算每只股票的 LF 口径 DPS（最近一个完整会计年度、已实施、且不太旧的现金分红）。
     *
     * @param asOf         评估基准日（决定"最近完整年度"与新鲜度窗口）
     * @param yearsBack    往前看几年（建议 5：连续分红年数要看 5 年）
     * @param maxAgeMonths 分红新鲜度上限（月）：超过这个窗口的旧分红不当作当前股息率
     * @return 股票代码 → DPS（元/股）；没有可用分红的股票不在 Map 里（= 当前不派现）
     */
    public Map<String, BigDecimal> lfDpsMap(LocalDate asOf, int yearsBack, int maxAgeMonths) {
        Map<String, List<AstockDividend>> byStock = new HashMap<>();
        for (int year = asOf.getYear() - yearsBack; year <= asOf.getYear(); year++) {
            for (AstockDividend row : dividendMapper.findByReportYear(year)) {
                byStock.computeIfAbsent(row.getStockCode(), k -> new ArrayList<>()).add(row);
            }
        }
        Map<String, BigDecimal> result = new HashMap<>();
        for (Map.Entry<String, List<AstockDividend>> entry : byStock.entrySet()) {
            Map<Integer, YearDividend> byYear = AstockDividendMath.byYear(entry.getValue());
            AstockDividendMath.latestFullYear(byYear, asOf, maxAgeMonths)
                    .map(YearDividend::dps)
                    .filter(dps -> dps.signum() > 0)
                    .ifPresent(dps -> result.put(entry.getKey(), dps));
        }
        return result;
    }

    /**
     * 批量算每只股票的<b>当年预测 DPS</b>（前瞻口径，2026-12-11 起使用）。
     *
     * <p>与 {@link #lfDpsMap} 的区别：LF 只看"最近一个已实施的完整年度"，会漏掉当年中期分红、
     * 且整体滞后最多 12 个月；这里用「已公告组件 + 去年同组件回填」拼出当年值，
     * 当年中期一分红就能立刻反映到股息率上。
     *
     * @param asOf      评估基准日
     * @param yearsBack 往前取几年分红记录（建议 ≥5：要 5 年稳定性 + 当年预测）
     * @return 股票代码 → 预测 DPS（元/股）；没有可用分红记录的股票不在 Map 里
     */
    public Map<String, BigDecimal> forecastDpsMap(LocalDate asOf, int yearsBack) {
        Map<String, List<AstockDividend>> byStock = new HashMap<>();
        for (int year = asOf.getYear() - yearsBack; year <= asOf.getYear(); year++) {
            for (AstockDividend row : dividendMapper.findByReportYear(year)) {
                byStock.computeIfAbsent(row.getStockCode(), k -> new ArrayList<>()).add(row);
            }
        }
        Map<String, BigDecimal> result = new HashMap<>();
        for (Map.Entry<String, List<AstockDividend>> entry : byStock.entrySet()) {
            AstockDividendMath.forecastDps(AstockDividendMath.plansByYear(entry.getValue()), asOf,
                            properties.dpsMaxAgeMonths())
                    .filter(dps -> dps.signum() > 0)
                    .ifPresent(dps -> result.put(entry.getKey(), dps));
        }
        return result;
    }

    /**
     * 取某只股票的全部分红记录（规则引擎与下调检测用）。
     *
     * @param stockCode 股票代码
     * @return 分红记录（报告期倒序）
     */
    public List<AstockDividend> findByStock(String stockCode) {
        return dividendMapper.findByStock(stockCode);
    }

    /**
     * 批量取若干股票的分红记录（每日任务一次查完，避免逐只查库）。
     *
     * @param stockCodes 股票代码
     * @return 股票代码 → 分红记录；没有记录的股票不在 Map 里
     */
    public Map<String, List<AstockDividend>> loadFor(java.util.Collection<String> stockCodes) {
        Map<String, List<AstockDividend>> result = new HashMap<>();
        if (stockCodes.isEmpty()) {
            return result;
        }
        List<String> codes = new ArrayList<>(stockCodes);
        for (int from = 0; from < codes.size(); from += 500) {
            List<String> batch = codes.subList(from, Math.min(from + 500, codes.size()));
            for (AstockDividend row : dividendMapper.findByStocks(batch)) {
                result.computeIfAbsent(row.getStockCode(), k -> new ArrayList<>()).add(row);
            }
        }
        return result;
    }

    /**
     * 判断这只股票当前是否处于"除权期"（除权除息日 ±3 个交易日内）。
     *
     * <p>为什么必须冻结：除权日股价会自动下调约 DPS 的金额（凌霄 5 月除权时除掉 1.00 元 ≈ 6%），
     * 如果仍用 LF 口径的 DPS 除以已经除权的价格，股息率会瞬间跳高 → 假入池（设计 6.4）。
     *
     * <p>实现用"工作日距离 ≤3"近似交易日：节假日会让判定偏保守（多冻结一两天），
     * 宁可多冻结，也不会误报入池/出池。
     *
     * @param rows  该股票的分红记录
     * @param today 今天
     * @return true = 处于除权期，状态应冻结
     */
    public boolean isInExDateWindow(List<AstockDividend> rows, LocalDate today) {
        for (AstockDividend row : rows) {
            LocalDate exDate = row.getExDate();
            if (exDate == null) {
                continue;
            }
            if (Math.abs(businessDaysBetween(exDate, today)) <= EX_DATE_FREEZE_DAYS) {
                return true;
            }
        }
        return false;
    }

    /**
     * 分红下调提示（出池原因 DIVIDEND）。没有下调返回空。
     *
     * @param rows     分红记录
     * @param lfDps    当前 LF DPS
     * @param asOfYear 当前会计年度
     * @return 人读原因
     */
    public Optional<String> downgradeDetail(List<AstockDividend> rows, BigDecimal lfDps, int asOfYear) {
        return AstockDividendMath.downgradeDetail(AstockDividendMath.byYear(rows), lfDps, asOfYear);
    }

    /** 接口行 → 实体；非 A 股个股代码返回 null。 */
    private static AstockDividend toEntity(DividendPlan plan) {
        if (plan.stockCode() == null || !A_SHARE_CODE.matcher(plan.stockCode()).matches()
                || plan.reportPeriod() == null) {
            return null;
        }
        AstockDividend entity = new AstockDividend();
        entity.setStockCode(plan.stockCode());
        entity.setStockName(plan.stockName());
        entity.setReportYear(plan.reportPeriod().getYear());
        entity.setReportPeriod(plan.reportPeriod());
        entity.setPlanType(planTypeOf(plan.reportPeriod()));
        // DPS：公告"每 10 股派 X 元（含税）"→ X / 10；送转不计入
        entity.setDpsCash(dpsPerShare(plan.dpsPer10()));
        entity.setBonusShare10(plan.bonusPer10() == null ? BigDecimal.ZERO : plan.bonusPer10());
        entity.setEps(plan.eps());
        entity.setPlanStatus(plan.progress());
        // 公告日不能为空：它现在是唯一键的一部分（同一报告期可能有多条方案，用公告日区分）。
        // 极少数方案没有公告日时，退回到除权日、再退到报告期，保证唯一键可用。
        LocalDate noticeDate = plan.noticeDate();
        if (noticeDate == null) {
            noticeDate = plan.exDate() != null ? plan.exDate() : plan.reportPeriod();
        }
        entity.setPlanNoticeDate(noticeDate);
        entity.setExDate(plan.exDate());
        boolean implemented = plan.progress() != null && plan.progress().contains("实施");
        entity.setImplementedAt(implemented
                ? LocalDateTime.of(plan.exDate() != null ? plan.exDate() : plan.noticeDate(), java.time.LocalTime.MIN)
                : null);
        entity.setDataVersion(1);
        return entity;
    }

    /** 每 10 股派息 → 每股（除以 10，保留 6 位，避免精度丢太多）。 */
    private static BigDecimal dpsPerShare(BigDecimal dpsPer10) {
        if (dpsPer10 == null) {
            return BigDecimal.ZERO;
        }
        return dpsPer10.divide(BigDecimal.TEN, 6, RoundingMode.HALF_UP);
    }

    /** 报告期 → 方案类型：12 月=年报，6 月=中报，9 月=三季报（都算中期方案），其余归 OTHER。 */
    private static String planTypeOf(LocalDate reportPeriod) {
        return switch (reportPeriod.getMonthValue()) {
            case 12 -> "ANNUAL";
            case 6 -> "INTERIM";
            case 9 -> "Q3";
            default -> "OTHER";
        };
    }

    /**
     * 两个日期之间的工作日数（不含周末；节假日不剔除，偏保守）。
     *
     * @return 有符号天数：from 早于 to 为正
     */
    static int businessDaysBetween(LocalDate from, LocalDate to) {
        if (from.equals(to)) {
            return 0;
        }
        boolean forward = to.isAfter(from);
        LocalDate start = forward ? from : to;
        LocalDate end = forward ? to : from;
        int days = 0;
        for (LocalDate cursor = start.plusDays(1); !cursor.isAfter(end); cursor = cursor.plusDays(1)) {
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                days++;
            }
        }
        return forward ? days : -days;
    }
}
