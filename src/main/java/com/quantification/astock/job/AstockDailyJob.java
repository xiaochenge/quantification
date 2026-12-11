package com.quantification.astock.job;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.client.AstockEastMoneyClient;
import com.quantification.astock.entity.AstockDividend;
import com.quantification.astock.entity.AstockFinancial;
import com.quantification.astock.entity.AstockPoolEvent;
import com.quantification.astock.entity.AstockQuote;
import com.quantification.astock.mapper.AstockPushLogMapper;
import com.quantification.astock.model.AstockEventType;
import com.quantification.astock.rule.AstockAdmission;
import com.quantification.astock.rule.AstockRuleEngine;
import com.quantification.astock.service.AstockDividendService;
import com.quantification.astock.service.AstockFinancialService;
import com.quantification.astock.service.AstockHoldingService;
import com.quantification.astock.service.AstockIndustryService;
import com.quantification.astock.service.AstockPoolService;
import com.quantification.astock.service.AstockPushService;
import com.quantification.astock.service.AstockQuoteService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * A 股每日任务（设计 6.3、9.1）：每交易日 12:00 跑一遍完整流水线。
 *
 * <p><b>流水线</b>：同步分红 → 拉行情算股息率 → 定候选集 → 补财务 → 规则判定 →
 * 状态机出事件 → 组邮件推送 → 落推送日志。
 *
 * <p><b>隔离红线</b>（project.md 9.4）：这里发生的任何异常都<b>只记日志</b>，
 * 绝不调用 {@code riskService.halt()}、绝不阻塞交易链路。所以：
 * <ol>
 *   <li>定时方法只把任务丢进专用单线程执行器（{@code astock-worker-*}），立即返回，
 *       不占用 Spring 那个只有 4 个线程的调度池；</li>
 *   <li>单只股票失败只记为"数据异常"，不影响其它股票；</li>
 *   <li>整轮失败只写 ERROR 日志，不抛出、不重试到天荒地老。</li>
 * </ol>
 *
 * <p><b>幂等</b>：同一 (日期, 12:00) 已经成功推送过就直接跳过（失败不算发过，可当天重跑补发）。
 */
@Component
public class AstockDailyJob {

    private static final Logger log = LoggerFactory.getLogger(AstockDailyJob.class);

    /** 统一时区。 */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 分红同步回看年数（够算 LF DPS、3 年 DPS 变化、5 年连续分红）。 */
    private static final int DIVIDEND_YEARS_BACK = 5;

    /** 交易日判定的重试次数（防止接口抖动被误判成休市）。 */
    private static final int TRADE_DAY_ATTEMPTS = 3;

    /** 交易日判定重试间隔（毫秒）。 */
    private static final long TRADE_DAY_RETRY_SLEEP_MS = 30_000L;

    private final AstockProperties properties;
    private final AstockEastMoneyClient client;
    private final AstockDividendService dividendService;
    private final AstockQuoteService quoteService;
    private final AstockFinancialService financialService;
    private final AstockRuleEngine ruleEngine;
    private final AstockPoolService poolService;
    private final AstockPushService pushService;
    private final AstockPushLogMapper pushLogMapper;
    private final AstockIndustryService industryService;

    private final AstockHoldingService holdingService;
    private final ExecutorService astockExecutor;

    /** 防止"上一轮还没跑完又来一轮"（cron 重入 / 手工触发）。 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    public AstockDailyJob(AstockProperties properties,
                          AstockEastMoneyClient client,
                          AstockDividendService dividendService,
                          AstockQuoteService quoteService,
                          AstockFinancialService financialService,
                          AstockRuleEngine ruleEngine,
                          AstockPoolService poolService,
                          AstockPushService pushService,
                          AstockPushLogMapper pushLogMapper,
                          AstockIndustryService industryService,
                          AstockHoldingService holdingService,
                          @Qualifier("astockExecutor") ExecutorService astockExecutor) {
        this.properties = properties;
        this.client = client;
        this.dividendService = dividendService;
        this.quoteService = quoteService;
        this.financialService = financialService;
        this.ruleEngine = ruleEngine;
        this.poolService = poolService;
        this.pushService = pushService;
        this.pushLogMapper = pushLogMapper;
        this.industryService = industryService;
        this.holdingService = holdingService;
        this.astockExecutor = astockExecutor;
    }

    /**
     * 每交易日 12:00 触发（cron 来自 application.yml，可改）。
     *
     * <p>只负责"排队"，真正的活在执行器线程里干：这样即使采集跑了 15 分钟，
     * 也不会把调度池里的其它任务（资金费率、策略评估）堵住。
     */
    @Scheduled(cron = "${astock.cron:0 0 12 * * MON-FRI}", zone = "Asia/Shanghai")
    public void scheduled() {
        if (!triggerNow()) {
            log.debug("A股定时触发未受理（可能上一轮还在跑，或 astock.enabled=false）");
        }
    }

    /**
     * 手工触发一轮（运维/上线验证用，对应 {@code POST /api/admin/astock/run}）。
     *
     * @return true = 已入队；false = 未启用或已有一轮在跑
     */
    public boolean triggerNow() {
        return triggerNow(false);
    }

    /**
     * 手工触发一轮。
     *
     * <p><b>force 的用途</b>：当天已经推送过时，正常重跑会被幂等拦掉（设计 6.3 要求的）。
     * 但运维场景常需要"补数据但不重复发信" —— 比如修了采集 bug、想马上把财务补正。
     * 所以 force=true 只跳过"今天已推过"这个早退，**发信仍然由推送层自己幂等**：
     * 当天推过就不再发第二封，只把行情/财务/事件补正。
     *
     * @param force true = 即使今天已推送过也继续跑（不发第二封邮件）
     * @return true = 已入队；false = 未启用或已有一轮在跑
     */
    public boolean triggerNow(boolean force) {
        return triggerNow(force, false);
    }

    /**
     * 手工触发一轮，并选择是否强制重发邮件。
     *
     * @param force      true = 即使今天已推送过也继续跑（只补数据）
     * @param forceMail  true = 连"当天已推过"的邮件幂等也跳过，强行再发一封（手工运维专用）
     * @return true = 已入队；false = 未启用或已有一轮在跑
     */
    public boolean triggerNow(boolean force, boolean forceMail) {
        if (!properties.enabled()) {
            log.info("A股任务未启用（astock.enabled=false），不触发");
            return false;
        }
        if (!running.compareAndSet(false, true)) {
            log.warn("A股任务已有一轮在跑，本次触发忽略");
            return false;
        }
        astockExecutor.submit(() -> {
            try {
                runOnce(LocalDate.now(ZONE), force, forceMail);
            } catch (Exception e) {
                // 隔离红线：A股的失败绝不能把交易主程序拖下水
                log.error("A股每日任务失败（不影响交易主程序）：{}", e.getMessage(), e);
            } finally {
                running.set(false);
            }
        });
        return true;
    }

    /**
     * 执行一轮完整流水线（可直接调用，便于测试与排障）。
     *
     * @param today 运行日（Asia/Shanghai）
     * @return 本轮摘要
     */
    public Summary runOnce(LocalDate today) {
        return runOnce(today, false);
    }

    /**
     * 执行一轮完整流水线。
     *
     * @param today 运行日（Asia/Shanghai）
     * @param force true = 当天已推送过也继续跑（补数据，不发第二封）
     * @return 本轮摘要
     */
    public Summary runOnce(LocalDate today, boolean force) {
        return runOnce(today, force, false);
    }

    /**
     * 执行一轮完整流水线（可强制发信）。
     *
     * @param today     运行日
     * @param force     true = 今天已推送过也继续跑
     * @param forceMail true = 连邮件幂等也跳过，强行再发一封（手工运维专用）
     * @return 本轮摘要
     */
    public Summary runOnce(LocalDate today, boolean force, boolean forceMail) {
        if (!properties.enabled()) {
            return new Summary(today, false, false, 0, "未启用");
        }

        // 1) 交易日判定：指数没有当天日线就说明今天没开市。
        //    这样周末、春节/国庆/调休、临时休市全都不用维护日历 —— 市场开没开，指数日线说了算。
        //    取指数失败时重试，避免把"接口抖动"误判成"今天休市"而漏掉一天。
        LocalDate latestTradeDate = null;
        for (int attempt = 1; attempt <= TRADE_DAY_ATTEMPTS; attempt++) {
            latestTradeDate = client.fetchLatestIndexTradeDate();
            if (latestTradeDate != null) {
                break;
            }
            log.warn("交易日判定：指数日线取不到（第 {}/{} 次）", attempt, TRADE_DAY_ATTEMPTS);
            if (attempt < TRADE_DAY_ATTEMPTS) {
                sleepQuietly(TRADE_DAY_RETRY_SLEEP_MS);
            }
        }
        if (latestTradeDate == null) {
            log.warn("A股任务：{} 交易日判定失败（指数日线连续 {} 次取不到），本次跳过并等待下一交易日",
                    today, TRADE_DAY_ATTEMPTS);
            return new Summary(today, false, false, 0, "交易日判定失败");
        }
        if (!latestTradeDate.equals(today)) {
            log.info("A股任务：{} 不是交易日（指数最新日线 {}，节假日/周末/调休），跳过", today, latestTradeDate);
            return new Summary(today, false, false, 0, "非交易日");
        }

        // 2) 幂等：同一天已经推过就不再折腾（force=true 时只补数据，发信仍由推送层拦）
        if (!force && pushLogMapper.countBatch(today, properties.pushTime()) > 0) {
            log.info("A股任务：{} 已经推送过，跳过", today);
            return new Summary(today, true, false, 0, "今天已推过");
        }
        if (force && pushLogMapper.countBatch(today, properties.pushTime()) > 0) {
            log.info("A股任务：{} 今天已推过，本次为强制补数据（{}）", today,
                    forceMail ? "并按 mail=true 强制重发邮件" : "不重复发信");
        }

        int year = today.getYear();
        long startedAt = System.currentTimeMillis();

        // 3) 分红（按年度批量，一次几十页）+ 当年预测 DPS（前瞻口径：已公告组件 + 去年同组件回填）
        dividendService.syncRecentYears(year, DIVIDEND_YEARS_BACK);
        // 3.1) 行业映射（约 12 页请求）：C3 资产负债率要按行业分档
        industryService.sync(today);
        Map<String, BigDecimal> dpsByStock = dividendService.forecastDpsMap(today, DIVIDEND_YEARS_BACK);

        // 4) 行情 + 股息率
        quoteService.refresh(today, dpsByStock);

        Map<String, AstockQuote> quoteByCode = new LinkedHashMap<>();
        for (AstockQuote quote : quoteService.daily(today)) {
            quoteByCode.put(quote.getStockCode(), quote);
        }

        // 5) 候选集：在池的 + 股息率已达出池线的 + 还有未确认事件的
        Set<String> watch = new TreeSet<>(poolService.currentInPool());
        for (AstockQuote quote : quoteService.atLeastYield(today, properties.exitYield())) {
            watch.add(quote.getStockCode());
        }
        for (AstockPoolEvent event : poolService.unconfirmed()) {
            watch.add(event.getStockCode());
        }
        log.info("A股任务：{} 候选 {} 只（在池 {} 只），股息率门槛 {}%",
                today, watch.size(), poolService.currentInPool().size(), properties.exitYield());

        // 6) 财务：只补"缓存过期"的，且单轮有上限（冷启动保护）
        Map<String, List<AstockFinancial>> financials = financialService.load(new ArrayList<>(watch));
        Map<String, List<AstockDividend>> dividends = dividendService.loadFor(watch);
        List<AstockPushService.Anomaly> anomalies = new ArrayList<>();
        int fetched = 0;
        int truncated = 0;
        for (String code : watch) {
            List<AstockFinancial> cached = financials.getOrDefault(code, List.of());
            // 每天一次轻量探测（约 2KB）：只有报告期变新了才去拉 4 个详情接口，避免重复查询。
            // 探测接口失败时退回"超过窗口期全量刷新"的兜底，不能让当天的结论开天窗。
            LocalDate probe = financialService.probeLatestReport(code);
            boolean needFetch = probe != null
                    ? financialService.hasNewerReport(cached, probe)
                    : financialService.needsRefresh(cached, today);
            if (!needFetch) {
                continue;
            }
            if (fetched >= financialService.maxFetchPerRun()) {
                truncated++;
                continue;
            }
            try {
                financialService.fetchAndSave(code, cached);
                fetched++;
                Map<String, List<AstockFinancial>> fresh = financialService.load(List.of(code));
                if (fresh.containsKey(code)) {
                    financials.put(code, fresh.get(code));
                }
            } catch (RuntimeException e) {
                log.warn("A股：{} 财务数据拉取失败：{}", code, e.getMessage());
                anomalies.add(new AstockPushService.Anomaly(code, nameOf(quoteByCode, code), "财务数据拉取失败"));
            }
        }
        if (truncated > 0) {
            financialService.warnTruncated(truncated);
        }

        // 7) 逐只判定 + 出事件
        Set<String> inPoolAfter = new TreeSet<>(poolService.currentInPool());
        Set<String> evaluated = new TreeSet<>();
        int created = 0;
        for (String code : watch) {
            AstockQuote quote = quoteByCode.get(code);
            String name = nameOf(quoteByCode, code);
            List<AstockDividend> rows = dividends.getOrDefault(code, List.of());

            // 除权期冻结：不产生入池/出池事件（设计 6.4）
            if (dividendService.isInExDateWindow(rows, today)) {
                anomalies.add(new AstockPushService.Anomaly(code, name, "除权期，股息率波动不计"));
                continue;
            }
            if (quote == null || quote.getClose() == null) {
                anomalies.add(new AstockPushService.Anomaly(code, name, "停牌或无行情"));
                continue;
            }
            List<AstockFinancial> periods = financials.getOrDefault(code, List.of());
            if (periods.isEmpty()) {
                anomalies.add(new AstockPushService.Anomaly(code, name, "财务数据缺失（不判入池/出池）"));
                continue;
            }
            evaluated.add(code);

            try {
                created += evaluateAndDecide(code, name, quote, rows, periods, inPoolAfter, year, today);
            } catch (RuntimeException e) {
                // 隔离：单只股票判定失败只记异常，不能让整轮任务挂掉，更不能影响交易
                log.warn("A股：{} 判定失败：{}", code, e.getMessage());
                anomalies.add(new AstockPushService.Anomaly(code, name, "判定失败：" + e.getMessage()));
            }
        }

        // 8) 写回当日池子构成（回溯用）
        quoteService.markPool(today, new ArrayList<>(inPoolAfter));

        // 9) 推送：未确认的 + 已接收但过了复推周期的；持仓中的一律不推
        List<AstockPoolEvent> unconfirmed = eventsToPush(today);
        Summary summary;
        if (unconfirmed.isEmpty() && anomalies.isEmpty()) {
            log.info("A股任务：{} 无池子变化、无数据异常，不发邮件（避免每日噪声）", today);
            summary = new Summary(today, true, false, created, "无变化，不推");
        } else {
            AstockPushService.PushResult result = pushService.push(today, unconfirmed,
                    new ArrayList<>(quoteByCode.values()), anomalies, forceMail);
            summary = new Summary(today, true, result.sent(), created,
                    result.skipped() ? "只补数据（今天已推过，未重复发信）"
                            : (result.sent() ? "已推送" : "推送未成功"));
        }
        long cost = System.currentTimeMillis() - startedAt;
        log.info("A股任务完成：{} 评估 {} 只、新增事件 {} 条、耗时 {} ms", today, evaluated.size(), created, cost);
        return summary;
    }

    /**
     * 本轮该推送哪些事件。
     *
     * <p>规则（2026-12-11 按用户要求改）：
     * <ul>
     *   <li>在持仓里的股票：<b>一律不推</b>（这是唯一"永久静默"的入口）；</li>
     *   <li>未确认的事件：每天都推（入池/出池都要让你知道）；</li>
     *   <li>已确认（点过"已接收"）但仍在池的股票：距离上次推送 ≥
     *       {@code astock.repush-after-days} 天（默认 7）→ 重新推一次。</li>
     * </ul>
     *
     * @param today 运行日
     * @return 要推送的事件
     */
    private List<AstockPoolEvent> eventsToPush(LocalDate today) {
        Set<String> holdings = holdingService.codes();
        Map<String, LocalDate> lastPushed = pushService.lastPushDates();
        LocalDate dueBefore = today.minusDays(Math.max(properties.repushAfterDays(), 1));
        List<AstockPoolEvent> result = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (AstockPoolEvent event : poolService.unconfirmed()) {
            if (holdings.contains(event.getStockCode())) {
                continue;
            }
            if (seen.add(event.getId())) {
                result.add(event);
            }
        }
        for (AstockPoolEvent event : poolService.currentPoolEvents()) {
            if (holdings.contains(event.getStockCode())) {
                continue;
            }
            if (event.getConfirmed() == null || event.getConfirmed() == 0) {
                continue; // 未确认的已在上面处理
            }
            // 优先用用户点「已接收」时指定的暂停日期；没设过就退回全局周期
            LocalDate snooze = event.getSnoozeUntil();
            LocalDate last = lastPushed.get(event.getStockCode());
            boolean due = snooze != null
                    ? !today.isBefore(snooze)
                    : (last == null || !last.isAfter(dueBefore));
            if (due && seen.add(event.getId())) {
                result.add(event);
            }
        }
        return result;
    }

    /** 睡眠（中断时恢复中断位）。 */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 取简称，取不到就用代码。 */
    private static String nameOf(Map<String, AstockQuote> quoteByCode, String code) {
        AstockQuote quote = quoteByCode.get(code);
        return quote == null || quote.getStockName() == null ? code : quote.getStockName();
    }

    /**
     * 判定一只股票并（必要时）落一条事件。
     *
     * <p>抽成独立方法是为了给单只股票套 try/catch：一只票的规则抛错，
     * 不能把整轮 500 只的判定一起带走。
     *
     * @param code        股票代码
     * @param name        简称
     * @param quote       当日行情
     * @param rows        该股分红记录
     * @param periods     该股财务快照
     * @param inPoolAfter 当前在池集合（会就地更新）
     * @param year        当前会计年度
     * @param today       运行日
     * @return 新增事件条数（0 或 1）
     */
    private int evaluateAndDecide(String code, String name, AstockQuote quote, List<AstockDividend> rows,
                                  List<AstockFinancial> periods, Set<String> inPoolAfter, int year,
                                  LocalDate today) {
        AstockAdmission admission = ruleEngine.evaluate(code, name, today, periods, rows,
                quote.getListDate(), industryService.industryOf(code));
        BigDecimal lf = quote.getDpsUsed();
        String dividendWarning = lf == null ? null
                : dividendService.downgradeDetail(rows, lf, year).orElse(null);
        AstockPoolService.Decision decision = AstockPoolService.decide(inPoolAfter.contains(code),
                quote.getDividendYield(), admission.pass(), admission.failedCode(), admission.failedDetail(),
                dividendWarning, properties.entryYield(), properties.exitYield());
        if (!decision.changed()) {
            return 0;
        }
        AstockPoolEvent event = new AstockPoolEvent();
        event.setStockCode(code);
        event.setStockName(name);
        event.setEventType(decision.type().name());
        event.setReasonType(decision.reasonType().name());
        event.setReasonCode(decision.reasonCode());
        event.setReasonDetail(decision.detail());
        event.setDividendYield(quote.getDividendYield());
        event.setPrice(quote.getClose());
        event.setEventTime(LocalDateTime.now(ZONE));
        poolService.append(event);
        if (decision.type() == AstockEventType.ENTER) {
            inPoolAfter.add(code);
        } else {
            inPoolAfter.remove(code);
        }
        log.info("A股事件：{} {} {}（{}）{}", code, name, decision.type(), decision.reasonCode(), decision.detail());
        return 1;
    }

    /**
     * 一轮任务的摘要。
     *
     * @param date         运行日
     * @param tradingDay   是否交易日
     * @param pushed       是否推送成功
     * @param eventsCreated 新增事件条数
     * @param message      人读结论（跳过原因 / 推送状态）
     */
    public record Summary(LocalDate date, boolean tradingDay, boolean pushed, int eventsCreated, String message) {
    }
}
