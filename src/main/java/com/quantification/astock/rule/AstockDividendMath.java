package com.quantification.astock.rule;

import com.quantification.astock.entity.AstockDividend;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 分红口径的纯计算工具（无 IO、无数据库，方便单测）。
 *
 * <p>这里只做三件事，对应设计第 2.1 节与 10.1 节的约定：
 * <ul>
 *   <li><b>按会计年度累加</b>：中期 + 年度分红合并成一个年度 DPS，不做 TTM；</li>
 *   <li><b>LF 口径取 DPS</b>：取「最近一个完整会计年度、已实施」的现金分红，
 *       避免除权日分子仍含刚派完的钱、分母已下调导致的假入池；</li>
 *   <li><b>送转折算</b>：按 1 元面值把每 10 股送转折算成价值，算出现金分红占比，
 *       用来排除"靠高送转充数"的公司（A4）。</li>
 * </ul>
 *
 * <p>全部为<b>百分数</b>口径：{@code 78.6} 表示 78.6%。
 */
public final class AstockDividendMath {

    /** 送转股按面值折算（A 股面值 1 元/股）。 */
    private static final BigDecimal PAR_VALUE = BigDecimal.ONE;

    private AstockDividendMath() {
    }

    /**
     * 一个会计年度的分红汇总。
     *
     * @param year            会计年度
     * @param dps             该年度<b>已实施</b>的每股现金分红合计（元/股，中期+年度累加）
     * @param dpsAll          该年度全部方案（含未实施预案）的每股现金分红合计
     * @param bonusPer10      该年度每 10 股送转股数合计
     * @param eps             该年度基本每股收益（元/股），取年报方案里的值
     * @param payoutPct       分红率（%）；EPS ≤ 0 或缺失时为 null
     * @param cashSharePct    现金分红占分配方案比例（%）：现金 ÷（现金 + 送转按面值折算），不是分红率
     * @param implemented     是否有<b>已实施</b>的年报方案（LF 口径必须要求这一条）
     * @param hasAnnual       该年度是否已有年报方案（含未实施），用于"分红下调"判断
     * @param exDate          已实施年报方案的除权除息日；用来判断这笔分红是不是"太旧了"
     */
    public record YearDividend(int year,
                               BigDecimal dps,
                               BigDecimal dpsAll,
                               BigDecimal bonusPer10,
                               BigDecimal eps,
                               BigDecimal payoutPct,
                               BigDecimal cashSharePct,
                               boolean implemented,
                               boolean hasAnnual,
                               LocalDate exDate) {
    }

    /**
     * 把分红记录按会计年度汇总。
     *
     * @param rows 某只股票的全部分红记录（任意顺序）
     * @return 年度 → 汇总（年度升序无保证；取值时按年份自己找）
     */
    public static Map<Integer, YearDividend> byYear(List<AstockDividend> rows) {
        Map<Integer, BigDecimal> dpsImplemented = new HashMap<>();
        Map<Integer, BigDecimal> dpsAll = new HashMap<>();
        Map<Integer, BigDecimal> bonus = new HashMap<>();
        Map<Integer, BigDecimal> epsByYear = new HashMap<>();
        Map<Integer, Boolean> annualImplemented = new HashMap<>();
        Set<Integer> annualYears = new HashSet<>();
        Map<Integer, LocalDate> annualExDate = new HashMap<>();

        for (AstockDividend row : rows) {
            if (row.getReportYear() == null) {
                continue;
            }
            int year = row.getReportYear();
            BigDecimal dps = nz(row.getDpsCash());
            boolean implemented = isImplemented(row);
            boolean annual = "ANNUAL".equals(row.getPlanType());

            dpsAll.merge(year, dps, BigDecimal::add);
            if (implemented) {
                dpsImplemented.merge(year, dps, BigDecimal::add);
                bonus.merge(year, nz(row.getBonusShare10()), BigDecimal::add);
            }
            if (annual) {
                annualYears.add(year);
                if (row.getEps() != null) {
                    epsByYear.put(year, row.getEps());
                }
                annualImplemented.put(year, implemented);
                if (implemented && row.getExDate() != null) {
                    // 同一会计年度可能有多条（年度+中期），取最晚的除权日作为"这笔分红什么时候到手"
                    annualExDate.merge(year, row.getExDate(),
                            (a, b) -> a.isAfter(b) ? a : b);
                }
            }
        }

        Map<Integer, YearDividend> result = new HashMap<>();
        for (Integer year : dpsAll.keySet()) {
            BigDecimal dps = dpsImplemented.getOrDefault(year, BigDecimal.ZERO);
            BigDecimal bonus10 = bonus.getOrDefault(year, BigDecimal.ZERO);
            BigDecimal eps = epsByYear.get(year);
            BigDecimal payout = null;
            if (eps != null && eps.signum() > 0) {
                payout = dps.multiply(BigDecimal.valueOf(100)).divide(eps, 2, RoundingMode.HALF_UP);
            }
            BigDecimal cashShare = null;
            BigDecimal bonusValue = bonus10.multiply(PAR_VALUE).divide(BigDecimal.TEN, 6, RoundingMode.HALF_UP);
            BigDecimal total = dps.add(bonusValue);
            if (total.signum() > 0) {
                cashShare = dps.multiply(BigDecimal.valueOf(100)).divide(total, 2, RoundingMode.HALF_UP);
            }
            result.put(year, new YearDividend(year, dps, dpsAll.getOrDefault(year, dps), bonus10, eps,
                    payout, cashShare, Boolean.TRUE.equals(annualImplemented.get(year)),
                    annualYears.contains(year), annualExDate.get(year)));
        }
        return result;
    }

    /**
     * LF 口径 DPS：最近一个「完整会计年度、已实施、且不太旧」的现金分红（设计 2.1）。
     *
     * <p><b>为什么要"不太旧"</b>：如果只取"最近一个已实施的年度"而不设上限，
     * 一家停发多年的公司会一直拿几年前的 DPS 去除今天更低的股价。
     * 实测踩过（2026-12-01 首轮真实运行）：
     * 振东制药用的是 2021 年度（2022-05 除权）的 2.8 元 → 算出 67% 股息率；
     * 万科用的是 2022 年度（2023-08 除权）的 0.68 元 → 算出 21%。全是假的。
     *
     * <p>所以要求：该年度年报方案已实施，且<b>除权日距今不超过 maxAgeMonths 个月</b>。
     * 年报通常次年 4~8 月实施，正常派息的公司在这个窗口里一定会有新的一笔；
     * 超过窗口就说明"它已经没在派现了"，此时应视为当前没有分红，而不是翻旧账。
     *
     * @param byYear       年度汇总
     * @param asOf         评估基准日
     * @param maxAgeMonths 分红"新鲜度"上限（月），建议 15
     * @return 最近一个可用年度；没有则返回空（调用方视为"当前没有分红"）
     */
    public static Optional<YearDividend> latestFullYear(Map<Integer, YearDividend> byYear, LocalDate asOf,
                                                        int maxAgeMonths) {
        LocalDate oldest = asOf.minusMonths(maxAgeMonths);
        return byYear.entrySet().stream()
                .filter(e -> e.getKey() < asOf.getYear())
                .map(Map.Entry::getValue)
                .filter(YearDividend::implemented)
                .filter(year -> year.exDate() == null || !year.exDate().isBefore(oldest))
                .max(java.util.Comparator.comparingInt(YearDividend::year));
    }

    /**
     * 近 {@code years} 个完整年度的 DPS 变化（%）。
     *
     * <p>A2 用 DPS 而不是分红总额：总额会被股本扩张（送转、增发）虚增，DPS 才是你实际拿到手的。
     *
     * @param byYear    年度汇总
     * @param asOfYear  当前会计年度
     * @param years     回看年数（3）
     * @return 变化百分比（(末年 − 首年) / 首年 × 100）；数据不足或首年为 0 时返回空
     */
    public static Optional<BigDecimal> dpsChangePct(Map<Integer, YearDividend> byYear, int asOfYear, int years) {
        List<YearDividend> window = implementedWindow(byYear, asOfYear, years);
        if (window.size() < years) {
            return Optional.empty();
        }
        BigDecimal first = window.get(0).dps();
        BigDecimal last = window.get(window.size() - 1).dps();
        if (first.signum() <= 0) {
            return Optional.empty();
        }
        return Optional.of(last.subtract(first)
                .multiply(BigDecimal.valueOf(100))
                .divide(first, 2, RoundingMode.HALF_UP));
    }

    /**
     * 连续现金分红年数：从最近一个已实施年报的年度往回数，遇到"没有现金分红"或
     * "该年度净利润为负"就中断（亏损年份仍分红 → 不计入连续年数，按设计 10.1 建议排除）。
     *
     * @param byYear     年度汇总
     * @param asOfYear   当前会计年度
     * @param lossYears  亏损年份集合（净利润 ≤ 0 的会计年度）
     * @return 连续现金分红年数
     */
    public static int consecutiveCashYears(Map<Integer, YearDividend> byYear, int asOfYear,
                                           java.util.Set<Integer> lossYears) {
        int latest = byYear.keySet().stream()
                .filter(y -> y < asOfYear)
                .filter(y -> byYear.get(y).implemented() && byYear.get(y).dps().signum() > 0)
                .max(Integer::compareTo)
                .orElse(-1);
        if (latest < 0) {
            return 0;
        }
        int count = 0;
        for (int year = latest; year > latest - 20; year--) {
            YearDividend row = byYear.get(year);
            if (row == null || !row.implemented() || row.dps().signum() <= 0 || lossYears.contains(year)) {
                break;
            }
            count++;
        }
        return count;
    }

    /**
     * 分红下调/取消的提示（出池原因 DIVIDEND 用，设计 6.2 里"最严重"的那类）。
     *
     * <p><b>只看年报方案</b>：中期分红单独看金额小，直接跟上年全年 DPS 比会误判成"下调"。
     * 判据是「该会计年度全部方案（中期+年度）的现金分红合计」与当前 LF DPS 相比，
     * 低 5% 以上才算下调；合计为 0 算取消（含"改为纯送转"）。
     *
     * @param byYear   年度汇总
     * @param lfDps    当前用于算股息率的 LF DPS（元/股）
     * @param asOfYear 当前会计年度
     * @return 人读说明；没有下调时返回空
     */
    public static Optional<String> downgradeDetail(Map<Integer, YearDividend> byYear, BigDecimal lfDps,
                                                   int asOfYear) {
        if (lfDps == null || lfDps.signum() <= 0) {
            return Optional.empty();
        }
        BigDecimal threshold = lfDps.multiply(new BigDecimal("0.95"));
        for (int year = asOfYear; year <= asOfYear + 1; year++) {
            YearDividend row = byYear.get(year);
            if (row == null || !row.hasAnnual()) {
                // 只有中期方案 → 还看不出全年分红是不是下调了，别误报
                continue;
            }
            BigDecimal total = row.dpsAll();
            if (total.compareTo(threshold) < 0) {
                if (total.signum() == 0) {
                    return Optional.of("分红取消（或改为纯送转）：本年度现金分红 0 元，原 "
                            + plain(lfDps) + " 元");
                }
                return Optional.of("分红方案下调：" + plain(lfDps) + " → " + plain(total) + " 元（"
                        + year + " 年度）");
            }
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------
    // 前瞻口径（2026-12-11 新增，见 docs v0.3）
    // ------------------------------------------------------------------

    /**
     * 一个会计年度的分红计划，按"报告期组件"拆开（<b>含未实施预案</b>）。
     *
     * <p>为什么要拆组件：股息率不再只看"最近一个已实施年报"，而是
     * <b>中期 + 年终</b> 拼出当年预测值，缺哪个组件就沿用去年同一个组件。
     *
     * @param year             会计年度
     * @param interimDps       中期（6 月报告期）每股现金分红
     * @param interimAnnounced 中期方案是否已公告（金额 &gt; 0 才算；"预披露"占位行不算）
     * @param annualDps        年终（12 月报告期）每股现金分红
     * @param annualAnnounced  年终方案是否已公告
     * @param otherDps         其他报告期（如三季报 9 月）每股现金分红合计
     * @param otherAnnounced   其他报告期方案是否已公告
     * @param latestExDate     该年度最近一次除权除息日（判断"这笔分红是不是太旧了"）
     */
    public record YearPlan(int year,
                           BigDecimal interimDps, boolean interimAnnounced,
                           BigDecimal annualDps, boolean annualAnnounced,
                           BigDecimal otherDps, boolean otherAnnounced,
                           LocalDate latestExDate) {

        /** @return 该年度已公告部分的每股现金分红合计 */
        public BigDecimal totalDps() {
            return interimDps.add(annualDps).add(otherDps);
        }
    }

    /**
     * 按会计年度汇总「分红计划」，<b>不要求已实施</b>，同一年度同一月份只取最新公告的一条。
     *
     * <p>取最新的原因：同一个报告期可能有原方案和修正方案（东财给多条），
     * 累加会重复计算，所以按公告日/版本号取最后一条。
     *
     * <p>金额为 0 的行（如茅台 2026-06-30 的"预披露"占位）视为<b>未公告</b>，
     * 否则会把当年中期分红当成 0，白白压低股息率。
     *
     * @param rows 某只股票的全部分红记录
     * @return 年度 → 计划；没有可用记录的年度不在 Map 里
     */
    public static Map<Integer, YearPlan> plansByYear(List<AstockDividend> rows) {
        Map<Integer, Map<Integer, AstockDividend>> byYearMonth = new HashMap<>();
        for (AstockDividend row : rows) {
            if (row.getReportPeriod() == null || nz(row.getDpsCash()).signum() <= 0) {
                continue;
            }
            byYearMonth
                    .computeIfAbsent(row.getReportPeriod().getYear(), key -> new HashMap<>())
                    .merge(row.getReportPeriod().getMonthValue(), row, AstockDividendMath::laterPlan);
        }
        Map<Integer, YearPlan> result = new HashMap<>();
        for (Map.Entry<Integer, Map<Integer, AstockDividend>> entry : byYearMonth.entrySet()) {
            int year = entry.getKey();
            Map<Integer, AstockDividend> months = entry.getValue();
            AstockDividend interim = months.get(6);
            AstockDividend annual = months.get(12);
            BigDecimal other = BigDecimal.ZERO;
            boolean otherAnnounced = false;
            for (Map.Entry<Integer, AstockDividend> month : months.entrySet()) {
                if (month.getKey() == 6 || month.getKey() == 12) {
                    continue;
                }
                other = other.add(nz(month.getValue().getDpsCash()));
                otherAnnounced = true;
            }
            LocalDate latestEx = months.values().stream()
                    .map(AstockDividend::getExDate)
                    .filter(java.util.Objects::nonNull)
                    .max(java.util.Comparator.naturalOrder())
                    .orElse(null);
            result.put(year, new YearPlan(year,
                    interim == null ? BigDecimal.ZERO : nz(interim.getDpsCash()), interim != null,
                    annual == null ? BigDecimal.ZERO : nz(annual.getDpsCash()), annual != null,
                    other, otherAnnounced, latestEx));
        }
        return result;
    }

    /**
     * 当年（未走完的会计年度）的<b>预测每股分红</b>。
     *
     * <p>规则（按你的口径）：
     * <ol>
     *   <li>某个组件已经公告（<b>不看是否实施</b>）→ 用公告值；</li>
     *   <li>某个组件还没公告 → 沿用<b>上一个完整年度同一个组件</b>的值；</li>
     *   <li>全年一点公告都没有 → 等于把去年两个组件都沿用，结果就是去年的全年 DPS。</li>
     * </ol>
     *
     * <p>例：2025 年中期 0.3 + 年终 0.5 = 0.8；2026 中期已公告 0.3、年终未公告
     * → 0.3 + 0.5 = 0.8；若 2026 中期也没公告 → 0.3 + 0.5 = 0.8。
     *
     * @param plans    年度计划
     * @param asOfYear 当前会计年度
     * @return 预测 DPS；完全没有历史分红时返回空
     */
    public static Optional<BigDecimal> forecastDps(Map<Integer, YearPlan> plans, LocalDate asOf,
                                                   int maxAgeMonths) {
        int asOfYear = asOf.getYear();
        YearPlan previous = null;
        for (int year = asOfYear - 1; year >= asOfYear - 6 && previous == null; year--) {
            previous = plans.get(year);
        }
        if (previous == null) {
            return Optional.empty();
        }
        // 新鲜度闸门：不设的话"停发多年的公司"会一直用几年前的老 DPS 除今天的低价，
        // 算出 67% 这种假高股息（振东制药/万科实测踩过，2026-12-11 复现）。
        // 两道判据取严：① 最近一次除权日距今不超过 maxAgeMonths；
        // ② 往回翻的年度不超过 2 年（容忍年报披露滞后，但不容忍翻三四年前的老账）。
        if (asOfYear - previous.year() > 2) {
            return Optional.empty();
        }
        LocalDate oldest = asOf.minusMonths(maxAgeMonths);
        if (previous.latestExDate() != null && previous.latestExDate().isBefore(oldest)) {
            return Optional.empty();
        }
        YearPlan current = plans.get(asOfYear);
        BigDecimal interim = current != null && current.interimAnnounced()
                ? current.interimDps() : previous.interimDps();
        boolean firstInterimEver = current != null && current.interimAnnounced()
                && !previous.interimAnnounced();
        BigDecimal annual;
        if (current != null && current.annualAnnounced()) {
            annual = current.annualDps();
        } else if (firstInterimEver) {
            // 去年只分年度、今年首次新增中期：中期是"把原来的年度分红拆出来一部分"，
            // 不是加发。所以不能再把去年年度整笔加一遍（否则瑞丰银行 0.10+0.21 被算成 0.31）。
            annual = BigDecimal.ZERO;
        } else {
            annual = previous.annualDps();
        }
        BigDecimal other = current != null && current.otherAnnounced()
                ? current.otherDps() : previous.otherDps();
        BigDecimal total = interim.add(annual).add(other);
        if (firstInterimEver && !current.annualAnnounced() && !current.otherAnnounced()) {
            // 还不知道今年全年总额，先假设"总额维持去年的水平"（保守：宁可低估，不虚高）
            total = total.max(previous.totalDps());
        }
        return Optional.of(total);
    }

    /**
     * 分红稳定性（A2）：回看若干个完整年度的每股分红。
     *
     * @param years             回看年数
     * @param dps               逐年 DPS（升序年份）
     * @param worstDropPct      DPS 同比最低值（%，100 = 持平，80 = 跌了 20%）
     * @param maxDrawdownPct    窗口内最大回撤（%）：从任一前期高点到之后最低点的最大跌幅。
     *                          连续下跌会被累积捕捉，稳定增长的回撤为 0
     * @param maxJumpPct        DPS 同比最高值（%），&gt;200 视为"突击分红"
     * @param jumpSuspicious    是否有单年暴涨（只提示不拦截）
     */
    public record Stability(int years, List<Integer> yearList, List<BigDecimal> dps,
                            BigDecimal worstDropPct, BigDecimal maxDrawdownPct,
                            BigDecimal maxJumpPct, boolean jumpSuspicious) {
    }

    /**
     * 计算近 {@code years} 个完整年度的 DPS 稳定性。
     *
     * <p>缺任何一年都返回空（数据不足，不猜）——"跳着年比"会把异常藏起来。
     *
     * @param plans             年度计划
     * @param latestCompleteYear 最近一个完整年度
     * @param years             回看年数
     * @return 稳定性指标；数据不足返回空
     */
    public static Optional<Stability> stability(Map<Integer, YearPlan> plans, int latestCompleteYear, int years) {
        if (years < 2) {
            return Optional.empty();
        }
        List<Integer> yearList = new java.util.ArrayList<>();
        List<BigDecimal> dpsList = new java.util.ArrayList<>();
        for (int year = latestCompleteYear - years + 1; year <= latestCompleteYear; year++) {
            YearPlan plan = plans.get(year);
            if (plan == null || plan.totalDps().signum() <= 0) {
                return Optional.empty();
            }
            yearList.add(year);
            dpsList.add(plan.totalDps());
        }
        BigDecimal worstDrop = null;
        BigDecimal maxJump = null;
        for (int i = 1; i < dpsList.size(); i++) {
            if (dpsList.get(i - 1).signum() <= 0) {
                return Optional.empty();
            }
            BigDecimal pct = dpsList.get(i).multiply(BigDecimal.valueOf(100))
                    .divide(dpsList.get(i - 1), 2, RoundingMode.HALF_UP);
            if (worstDrop == null || pct.compareTo(worstDrop) < 0) {
                worstDrop = pct;
            }
            if (maxJump == null || pct.compareTo(maxJump) > 0) {
                maxJump = pct;
            }
        }
        // 最大回撤：从任一前期高点到之后最低点的最大跌幅。
        // 不直接用 (max-min)/max：那个口径把"逐年稳定增长"也算成不稳定，
        // 2026-12-17 起改成最大回撤（连续增长回撤为 0；连续下跌会累积体现）。
        BigDecimal peak = dpsList.get(0);
        BigDecimal maxDrawdown = BigDecimal.ZERO;
        for (BigDecimal dps : dpsList) {
            if (dps.compareTo(peak) > 0) {
                peak = dps;
            }
            BigDecimal drawdown = peak.subtract(dps).multiply(BigDecimal.valueOf(100))
                    .divide(peak, 2, RoundingMode.HALF_UP);
            if (drawdown.compareTo(maxDrawdown) > 0) {
                maxDrawdown = drawdown;
            }
        }
        return Optional.of(new Stability(years, List.copyOf(yearList), List.copyOf(dpsList),
                worstDrop, maxDrawdown, maxJump,
                maxJump != null && maxJump.compareTo(BigDecimal.valueOf(200)) > 0));
    }

    /** 同一会计年度同一月份有多条方案时，取"公告更晚"的那条（修正方案覆盖原方案）。 */
    private static AstockDividend laterPlan(AstockDividend a, AstockDividend b) {
        LocalDate da = a.getPlanNoticeDate();
        LocalDate db = b.getPlanNoticeDate();
        if (da == null && db == null) {
            return version(b) >= version(a) ? b : a;
        }
        if (da == null) {
            return b;
        }
        if (db == null) {
            return a;
        }
        if (da.equals(db)) {
            return version(b) >= version(a) ? b : a;
        }
        return da.isAfter(db) ? a : b;
    }

    private static int version(AstockDividend row) {
        return row.getDataVersion() == null ? 0 : row.getDataVersion();
    }

    /** 去掉多余的小数 0，便于人读。 */
    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** 取最近 {@code years} 个"已实施年报"年度，按年份升序。 */
    private static List<YearDividend> implementedWindow(Map<Integer, YearDividend> byYear, int asOfYear, int years) {
        List<YearDividend> implemented = byYear.entrySet().stream()
                .filter(e -> e.getKey() < asOfYear)
                .filter(e -> e.getValue().implemented())
                .map(Map.Entry::getValue)
                .sorted(java.util.Comparator.comparingInt(YearDividend::year))
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        if (implemented.size() <= years) {
            return implemented;
        }
        return implemented.subList(implemented.size() - years, implemented.size());
    }

    /**
     * 方案是否已实施：东财的 ASSIGN_PROGRESS 为「实施分配」，或有确定的除权日/派息日。
     *
     * <p>不能只看除权日：预案阶段也可能有"预计除权日"。所以优先认进度文本。
     */
    private static boolean isImplemented(AstockDividend row) {
        String status = row.getPlanStatus();
        if (status != null && status.contains("实施")) {
            return true;
        }
        return row.getImplementedAt() != null;
    }

    /** null 安全。 */
    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
