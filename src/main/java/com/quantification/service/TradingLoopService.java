package com.quantification.service;

import com.quantification.bitget.BitgetPrivateClient.AccountAssets;
import com.quantification.bitget.BitgetPrivateClient.AssetCoin;
import com.quantification.bitget.BitgetPrivateClient.Position;
import com.quantification.bitget.BitgetPublicClient;
import com.quantification.bitget.BitgetPublicClient.Ticker;
import com.quantification.entity.WatchCoin;
import com.quantification.exchange.ExchangeGateway;
import com.quantification.exchange.TradeMode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;

/**
 * 交易循环（模块 3~6 的编排）：定时评估 → 决策 → 执行，并把每一步写进日志。
 *
 * <p><b>并发控制</b>：单机运行，用内存的 {@link ReentrantLock} 保证同一时刻只有一次评估在执行；
 * 采集类任务（篮子同步、费率采集）是独立线程，与本循环并行、互不阻塞。
 *
 * <p><b>安全闸</b>：
 * <ul>
 *   <li>{@code strategy.enabled=false} → 只评估、不下单；</li>
 *   <li>实盘时还需要 {@code strategy.allow-real-trading=true} 才真下单，
 *       否则只打印"本应下单"的日志。这条专门防"以为在模拟盘、结果下了真单"。</li>
 * </ul>
 * 模式的判定交给 {@link ExchangeGateway}：官方模拟盘与自建 mock 都不会动用真实资金，
 * 因此不需要第二道开关；只有 {@code REAL} 模式才要求 {@code allow-real-trading=true}。
 *
 * <p><b>日志约定</b>：每次评估都输出"看到什么 → 决定什么 → 为什么"，即使决定是"什么都不做"。
 *
 * <p><b>单边敞口体检</b>（{@link #healthCheck}）：每轮先比对"上一轮 vs 本轮"的两腿状态，
 * 一旦发现某个币从"两腿配对"退化成"只剩一条腿"（强平 / ADL / 手工操作的典型症状），
 * 立即平掉残留腿并熔断。见 `docs/strategy.md` 第 7 节。
 */
@Service
public class TradingLoopService {

    private static final Logger log = LoggerFactory.getLogger(TradingLoopService.class);

    /** 交易网关：实盘 / 官方模拟盘 / 自建 mock。 */
    private final ExchangeGateway exchange;
    private final BitgetPublicClient publicClient;
    private final FundingAnalysisService analysisService;
    private final StrategyService strategyService;
    private final OrderExecutionService executionService;
    private final RiskService riskService;
    private final MailAlertService mailAlert;
    private final EventLogService eventLog;
    private final WatchdogService watchdog;

    private final boolean enabled;
    private final boolean allowRealTrading;
    private final BigDecimal targetInvestRatio;
    private final BigDecimal legTolerance;
    /** 连续多少次瞬时网络失败后发一封提醒（不熔断）。 */
    private final int transientWarnThreshold;

    /** 连续瞬时网络失败的计数（成功评估一次就清零）。 */
    private final AtomicInteger transientFailures = new AtomicInteger();

    /** 保证同一时刻只有一次评估在跑。 */
    private final ReentrantLock loopLock = new ReentrantLock();

    /** 启动后是否已做过一次对账。 */
    private volatile boolean reconciled = false;

    /**
     * 上一轮看到的"两条腿是否有量"（键为永续交易对），用于发现强平 / ADL 造成的单腿残留。
     *
     * <p>只在内存里维护、不落库：进程重启后为空，此时首轮只记录不动手——
     * 宁可漏掉一次历史遗留，也不要把你手工持有的币当成策略仓位卖掉。
     */
    private volatile Map<String, Legs> previousLegs = Map.of();

    public TradingLoopService(ExchangeGateway exchange,
                              BitgetPublicClient publicClient,
                              FundingAnalysisService analysisService,
                              StrategyService strategyService,
                              OrderExecutionService executionService,
                              RiskService riskService,
                              MailAlertService mailAlert,
                              EventLogService eventLog,
                              WatchdogService watchdog,
                              @Value("${strategy.enabled:true}") boolean enabled,
                              @Value("${strategy.allow-real-trading:false}") boolean allowRealTrading,
                              @Value("${strategy.target-invest-ratio:0.95}") BigDecimal targetInvestRatio,
                              @Value("${execution.leg-tolerance:0.005}") BigDecimal legTolerance,
                              @Value("${alert.transient-failures-before-warning:6}") int transientWarnThreshold) {
        this.exchange = exchange;
        this.publicClient = publicClient;
        this.analysisService = analysisService;
        this.strategyService = strategyService;
        this.executionService = executionService;
        this.riskService = riskService;
        this.mailAlert = mailAlert;
        this.eventLog = eventLog;
        this.watchdog = watchdog;
        this.enabled = enabled;
        this.allowRealTrading = allowRealTrading;
        this.targetInvestRatio = targetInvestRatio;
        this.legTolerance = legTolerance;
        this.transientWarnThreshold = transientWarnThreshold;
    }

    /** 定时评估（默认启动 20 秒后第一次，之后每小时一次）。 */
    @Scheduled(initialDelayString = "${strategy.initial-delay-ms:20000}",
               fixedDelayString = "${strategy.evaluate-interval-ms:3600000}")
    public void scheduledEvaluate() {
        if (!loopLock.tryLock()) {
            log.warn("上一次评估还没结束，本次跳过");
            return;
        }
        try {
            evaluate();
            transientFailures.set(0);
        } catch (Exception e) {
            // 分级：瞬时网络错误不熔断（下个周期自动重试），只有业务/未知错误才熔断。
            // 否则网络抖一下策略就停到下次重启，无人值守时等于静默失效。
            if (isTransient(e)) {
                int failures = transientFailures.incrementAndGet();
                log.warn("评估遇到瞬时网络错误（连续 {} 次），本次跳过，下个周期自动重试：{}",
                        failures, e.getMessage());
                // 第 6 次发第一封，之后每再连续 6 次再发一封（一直在坏、但不会变成邮件轰炸）。
                // 注意不要写成 == ：那样只有恰好第 6 次会发，第 7 次以后反而永远不发了。
                if (transientWarnThreshold > 0 && failures % transientWarnThreshold == 0) {
                    mailAlert.send("网络异常（未熔断）",
                            "连续 " + failures + " 次评估因网络错误失败，策略仍在自动重试、未熔断，"
                                    + "但请留意网络是否长时间不可用。最近一次错误：" + e.getMessage());
                }
            } else {
                log.error("评估过程异常，触发熔断", e);
                riskService.halt("评估异常: " + e.getMessage());
            }
        } finally {
            loopLock.unlock();
            // 心跳：只有"整轮完整跑完"才更新。中途卡死时这行永远到不了，看门狗会据此告警。
            watchdog.markAlive("策略评估");
        }
    }

    /**
     * 判断异常是否属于"瞬时网络错误"（这类错误下个周期重试即可，不该熔断）。
     *
     * <p>会沿着 cause 链往下找：RestClient 的网络错误包装成 {@link ResourceAccessException}，
     * 底层通常是 SSL 握手失败 / 连接重置 / 连接超时 / 域名解析失败。
     *
     * @param throwable 异常
     * @return true = 瞬时网络错误；false = 业务错误或未知异常（应熔断）
     */
    static boolean isTransient(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof ResourceAccessException
                    || current instanceof java.net.ConnectException
                    || current instanceof java.net.SocketException
                    || current instanceof javax.net.ssl.SSLException
                    || current instanceof java.net.UnknownHostException
                    || current instanceof java.net.SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /** 一次完整评估。 */
    public void evaluate() {
        if (!exchange.isConfigured()) {
            log.warn("当前模式（{}）还没有下单能力（未配置 API Key），本次只做本地分析",
                    exchange.mode().getLabel());
        }

        // ---------- 1. 读交易所真实状态（交易所永远是真相）----------
        AccountAssets assets = exchange.isConfigured() ? exchange.assets() : null;
        List<Position> positions = exchange.isConfigured()
                ? exchange.positions(BitgetPublicClient.USDT_FUTURES, null) : List.of();
        Map<String, BigDecimal> perpHoldings = new LinkedHashMap<>();
        for (Position position : positions) {
            if (position.total() != null && new BigDecimal(position.total()).signum() > 0) {
                perpHoldings.put(position.symbol(), new BigDecimal(position.total()));
            }
        }
        Map<String, BigDecimal> spotHoldings = new LinkedHashMap<>();
        BigDecimal equity = BigDecimal.ZERO;
        if (assets != null) {
            equity = decimal(assets.accountEquity());
            for (AssetCoin coin : assets.assets() == null ? List.<AssetCoin>of() : assets.assets()) {
                BigDecimal available = decimal(coin.available());
                if (available.signum() > 0 && !"USDT".equals(coin.coin()) && !"USDC".equals(coin.coin())) {
                    spotHoldings.put(coin.coin(), available);
                }
            }
        }

        if (!reconciled) {
            reconcile(equity, spotHoldings, perpHoldings);
            reconciled = true;
        }

        // ---------- 2. 风控检查 ----------
        if (assets != null) {
            BigDecimal drawdown = riskService.updateEquityAndDrawdown(equity);
            log.info("账户状态：权益 {} USDT，有效权益 {}，维持保证金率 {}，回撤 {}",
                    equity.toPlainString(), assets.effEquity(), assets.mgnRatio(), pct(drawdown));
            if (riskService.checkMargin(decimal(assets.mgnRatio()))) {
                riskService.halt("维持保证金率进入减仓区");
            }
        }
        if (riskService.isHalted()) {
            log.error("当前处于熔断状态（{}），本次只观察、不下单", riskService.getHaltReason());
            return;
        }

        // ---------- 3. 费率分析 ----------
        List<FundingAnalysisService.Candidate> candidates = analysisService.rankCandidates();
        log.info("费率分析：窗口 {} 天，共 {} 个币有完整数据，换仓成本年化 {}",
                analysisService.getLookbackDays(), candidates.size(),
                pct(analysisService.annualRotationCost()));
        candidates.stream().limit(8).forEach(c -> log.info(
                "  候选 {} 周期 {}h 毛年化 {} 净年化 {}",
                c.symbol(), c.intervalHours(), pct(c.grossAnnualized()), pct(c.netAnnualized())));

        // ---------- 4. 单边敞口体检 ----------
        // 只取当前模式（模拟盘/实盘）真正能交易的币，避免对不支持的币下单；
        // 只有官方模拟盘需要按"模拟盘支持清单"过滤，实盘与自建 mock 都用真实市场。
        Map<String, WatchCoin> coins = strategyService.enabledCoins(exchange.mode() == TradeMode.DEMO);
        // 体检必须放在决策与下单之前：强平 / ADL 打掉一条腿后，剩下的那条腿就是纯方向敞口，
        // 而 currentWeights() 只认"两腿都有"的持仓，看不见它——不修就永远不会被平掉。
        if (healthCheck(legsOf(spotHoldings, perpHoldings), coins, spotHoldings, perpHoldings)) {
            return;   // 已平掉残留腿并熔断，本轮不再做任何交易
        }

        // ---------- 5. 决策 ----------
        Map<String, BigDecimal> turnover = turnoverBySymbol();
        // 先算当前持仓：恢复轮数过滤只卡"新进"，已持仓的币不重复过滤（避免反复开平）
        Map<String, BigDecimal> current = currentWeights(equity, spotHoldings, perpHoldings);
        // 开仓时间用于"最短持有期"：拿不到（如实盘）时该项自动不生效
        Map<String, java.time.LocalDateTime> openedAt = exchange.positionOpenedAt();
        Map<String, BigDecimal> target = strategyService.decideTarget(
                candidates, turnover, coins.keySet(), current.keySet(), openedAt);

        log.info("决策：当前持仓 {} | 目标仓位 {}", render(current), render(target));
        if (current.keySet().equals(target.keySet())) {
            log.info("结论：持仓与目标一致，本次不调仓");
            return;
        }

        // ---------- 6. 执行 ----------
        boolean canTrade = enabled && (exchange.mode().isSimulated() || allowRealTrading);
        if (!canTrade) {
            log.warn("结论：本应调仓，但下单被安全闸拦住（enabled={}，模式={}，允许实盘={}）",
                    enabled, exchange.mode().getLabel(), allowRealTrading);
            return;
        }

        // 先平掉不在目标里的仓位（降低敞口优先），再建新仓
        for (Map.Entry<String, BigDecimal> entry : current.entrySet()) {
            if (target.containsKey(entry.getKey())) {
                continue;
            }
            WatchCoin coin = coins.get(entry.getKey());
            String reason;
            if (coin == null) {
                // 该币已掉出监控篮子（成交额/折扣率掉出门槛）但仍持仓：照样平掉，
                // 绝不能留成孤儿仓位——否则资金被锁死，新仓永远建不起来。
                log.warn("调仓：{} 已掉出篮子但仍持仓，按平仓处理", entry.getKey());
                coin = orphanCoin(entry.getKey());
                reason = "掉出监控篮子（成交额/折扣率不达标）";
            } else {
                reason = closeReason(entry.getKey(), candidates);
            }
            log.info("调仓：平掉 {}（{}）", coin.getBaseCoin(), reason);
            executionService.closePosition(coin,
                    spotHoldings.getOrDefault(coin.getBaseCoin(), BigDecimal.ZERO),
                    perpHoldings.getOrDefault(coin.getFuturesSymbol(), BigDecimal.ZERO));
        }
        for (Map.Entry<String, BigDecimal> entry : target.entrySet()) {
            if (current.containsKey(entry.getKey())) {
                continue;
            }
            WatchCoin coin = coins.get(entry.getKey());
            if (coin == null) {
                continue;
            }
            BigDecimal notional = equity.multiply(entry.getValue()).setScale(2, RoundingMode.DOWN);
            log.info("调仓：建仓 {}，目标名义 {} USDT（权重 {}）",
                    coin.getBaseCoin(), notional.toPlainString(), pct(entry.getValue()));
            var result = executionService.openPosition(coin, notional,
                    turnover.getOrDefault(coin.getFuturesSymbol(), BigDecimal.ZERO));
            if (!result.success()) {
                if (result.residualExposure()) {
                    // 真有残留敞口才熔断（这时继续跑很危险）
                    log.error("建仓 {} 失败且存在残留敞口：{}", coin.getBaseCoin(), result.message());
                    riskService.halt("建仓失败且存在残留敞口: " + result.message());
                    return;
                }
                // 已回退、无残留敞口 → 只是这个币这次做不成，跳过它，下轮评估自然重试。
                // 不要熔断：否则一个外部环境问题（比如模拟盘某币报价异常）会把整个策略锁死。
                log.warn("建仓 {} 本次失败（已回退、无残留敞口），跳过该币，下一个评估周期会自然重试：{}",
                        coin.getBaseCoin(), result.message());
                continue;
            }
        }
    }

    /**
     * 说明一只持仓为什么不在目标名单里（写进平仓日志，事后不用翻历史日志猜）。
     *
     * <p>注意：候选缺失（费率数据断档/样本不足）现在已经<b>不会</b>导致平仓了——
     * 目标名单会保留仍在篮子里的持仓。所以这里主要用于区分"被换仓/超上限"与"掉出篮子"。
     *
     * @param symbol     永续交易对
     * @param candidates 本轮费率候选
     * @return 归因文本
     */
    private static String closeReason(String symbol, List<FundingAnalysisService.Candidate> candidates) {
        boolean inCandidates = candidates.stream().anyMatch(c -> c.symbol().equals(symbol));
        if (!inCandidates) {
            return "本轮没有它的费率数据（数据断档/样本不足）";
        }
        return "被换仓或超出最大持仓数";
    }

    /**
     * 启动对账：以交易所为准，把"交易所有仓位、本地无记录"的情况记录下来并告警。
     *
     * @param equity        账户权益
     * @param spotHoldings  现货币种余额
     * @param perpHoldings  合约持仓
     */
    private void reconcile(BigDecimal equity, Map<String, BigDecimal> spotHoldings,
                           Map<String, BigDecimal> perpHoldings) {
        log.info("启动对账：账户权益 {} USDT，现货持仓 {} 种，合约持仓 {} 个",
                equity.toPlainString(), spotHoldings.size(), perpHoldings.size());
        for (Map.Entry<String, BigDecimal> entry : perpHoldings.entrySet()) {
            log.warn("对账发现交易所已有合约持仓 {} {}：按【交易所为准】原则接管，后续按目标仓位处理",
                    entry.getKey(), entry.getValue().toPlainString());
            eventLog.log("system", "WARN", "reconcile",
                    "启动对账接管已有持仓 " + entry.getKey(),
                    "数量 " + entry.getValue().toPlainString());
        }
        if (perpHoldings.isEmpty() && spotHoldings.isEmpty()) {
            log.info("启动对账：当前空仓，从零开始");
        }
    }

    /**
     * 单边敞口体检：上一轮两腿配对、这一轮只剩一条腿 → 立刻平掉残留腿并熔断。
     *
     * <p><b>为什么需要它</b>：{@link #currentWeights} 是"从合约持仓出发、且要求现货也在"来识别
     * 策略持仓的，所以"只剩现货"（空头腿被 ADL / 强平打掉）或"只剩合约"的仓位它**看不见**，
     * 也就永远不会被平掉——留下的是一条纯方向敞口，与"不亏钱"的铁律直接冲突。
     * 风控设计里明确要求：检测到强平 / ADL 后立即市价卖掉现货腿并熔断（尾部事件止损离场，
     * 不是"拿着现货等反弹"）。
     *
     * <p><b>为什么用"状态变化"而不是"全量扫描"</b>：全量扫描会把账户里所有非 USDT 的币
     * 都当成策略持仓，一旦手工持有别的币就会被误卖。只有"上一轮是配对、这一轮变单腿"
     * 才是真正的事故信号。
     *
     * <p><b>首轮为什么不动手</b>：重启后内存里没有上一轮快照，此时出现的单腿可能是历史遗留、
     * 也可能是手工持仓。只记录 + 告警，交给人判断，比自动卖错更安全。
     *
     * @param current       本轮的两腿状态（键为永续交易对）
     * @param coins         当前篮子（交易对 → 币种），用于判断是否策略内标的
     * @param spotHoldings  本轮现货币种余额（键为基础币）
     * @param perpHoldings  本轮合约持仓（键为交易对）
     * @return true = 已触发熔断，调用方必须立即结束本轮（不再调仓）
     */
    boolean healthCheck(Map<String, Legs> current, Map<String, WatchCoin> coins,
                        Map<String, BigDecimal> spotHoldings, Map<String, BigDecimal> perpHoldings) {
        Map<String, Legs> previous = previousLegs;
        // 先落快照：即使下面平腿失败，下一轮也不会对同一笔事故重复动手（避免连环平仓）
        previousLegs = current;

        if (previous.isEmpty()) {
            reportFirstRoundSingles(current, coins);
            return false;   // 首轮没有可比对象，只记录不动手
        }

        Map<String, BrokenLeg> broken = brokenLegs(previous, current);
        if (broken.isEmpty()) {
            return false;
        }

        StringBuilder detail = new StringBuilder();
        for (Map.Entry<String, BrokenLeg> entry : broken.entrySet()) {
            String symbol = entry.getKey();
            boolean spotOnly = entry.getValue() == BrokenLeg.SPOT_ONLY;
            // 不在篮子里的币（已掉出）用最小 WatchCoin 兜底，保证仍能走平仓逻辑
            WatchCoin coin = coins.get(symbol);
            if (coin == null) {
                coin = orphanCoin(symbol);
            }
            BigDecimal spot = spotHoldings.getOrDefault(coin.getBaseCoin(), BigDecimal.ZERO);
            BigDecimal perp = perpHoldings.getOrDefault(symbol, BigDecimal.ZERO);
            log.error("⚠️ 单边敞口：{} 上一轮两腿配对，本轮只剩{}腿（疑似强平 / ADL / 手工操作），立即平掉残留腿",
                    symbol, spotOnly ? "现货" : "合约");
            var result = spotOnly
                    ? executionService.closePosition(coin, spot, BigDecimal.ZERO)
                    : executionService.closePosition(coin, BigDecimal.ZERO, perp);
            String note = spotOnly
                    ? "只剩现货 " + spot.toPlainString()
                    : "只剩合约 " + perp.toPlainString();
            eventLog.log("system", result.success() ? "WARN" : "ERROR", "reconcile",
                    (spotOnly ? "单边敞口-只剩现货 " : "单边敞口-只剩合约 ") + symbol,
                    note + "：" + (result.success() ? "已市价平掉残留腿" : "平腿失败，仍有敞口！" + result.message()));
            if (!result.success()) {
                log.error("⚠️ 单边敞口平腿失败 {}：{}", symbol, result.message());
            }
            detail.append(symbol).append('(').append(spotOnly ? "只剩现货" : "只剩合约").append(')').append(' ');
        }
        // 尾部事件一律止损离场 + 熔断，交给人确认后再恢复
        riskService.halt("检测到单边敞口（疑似强平/ADL），已平掉残留腿：" + detail.toString().trim());
        return true;
    }

    /**
     * 首轮的单腿持仓只记录、不自动平仓。
     *
     * <p>只报"在篮子里"的币：篮子里的币正常应该是"两腿配对或完全没有"，
     * 只剩一条腿说明有历史遗留，值得人看一眼。非篮子的单腿多是手工持仓或零碎余额，不打扰。
     *
     * @param current 本轮两腿状态
     * @param coins   当前篮子
     */
    private void reportFirstRoundSingles(Map<String, Legs> current, Map<String, WatchCoin> coins) {
        List<String> suspicious = new ArrayList<>();
        for (Map.Entry<String, Legs> entry : current.entrySet()) {
            if (entry.getValue().single() && coins.containsKey(entry.getKey())) {
                suspicious.add(entry.getKey());
            }
        }
        if (suspicious.isEmpty()) {
            return;
        }
        log.warn("启动体检：篮子里有 {} 个币只有一条腿（{}），首轮不自动平仓，请人工确认是否历史遗留",
                suspicious.size(), String.join(", ", suspicious));
        eventLog.log("system", "WARN", "reconcile", "启动体检发现单腿持仓",
                String.join(", ", suspicious) + "（首轮不自动平仓，需人工确认）");
    }

    /**
     * 把"现货余额 + 合约持仓"整理成"每个交易对的两条腿是否有量"。
     *
     * <p>现货余额以基础币为键（如 {@code BTC}），合约持仓以交易对为键（如 {@code BTCUSDT}），
     * 这里统一到交易对；现货多出来的币（DOT、BGB 等）按 {@code 基础币 + USDT} 补一条只有现货腿的记录。
     *
     * @param spotHoldings 现货币种余额（键为基础币）
     * @param perpHoldings 合约持仓（键为交易对）
     * @return 交易对 → 两腿状态
     */
    static Map<String, Legs> legsOf(Map<String, BigDecimal> spotHoldings,
                                    Map<String, BigDecimal> perpHoldings) {
        Map<String, Legs> legs = new LinkedHashMap<>();
        for (Map.Entry<String, BigDecimal> entry : perpHoldings.entrySet()) {
            String symbol = entry.getKey();
            boolean spot = positive(spotHoldings.get(baseCoinOf(symbol)));
            legs.put(symbol, new Legs(spot, positive(entry.getValue())));
        }
        for (Map.Entry<String, BigDecimal> entry : spotHoldings.entrySet()) {
            if (!positive(entry.getValue())) {
                continue;
            }
            String symbol = entry.getKey() + "USDT";
            if (!legs.containsKey(symbol)) {
                legs.put(symbol, new Legs(true, false));
            }
        }
        return legs;
    }

    /**
     * 找出"上一轮配对、这一轮退化成单腿"的交易对（纯计算，便于单测）。
     *
     * @param previous 上一轮两腿状态
     * @param current  本轮两腿状态
     * @return 交易对 → 残留的是哪条腿；无异常时为空 Map
     */
    static Map<String, BrokenLeg> brokenLegs(Map<String, Legs> previous, Map<String, Legs> current) {
        Map<String, BrokenLeg> broken = new LinkedHashMap<>();
        for (Map.Entry<String, Legs> entry : previous.entrySet()) {
            if (!entry.getValue().paired()) {
                continue;   // 上一轮本来就不配对，不归这里管
            }
            Legs now = current.getOrDefault(entry.getKey(), Legs.NONE);
            if (now.paired()) {
                continue;   // 仍然配对，正常
            }
            if (now.spot()) {
                broken.put(entry.getKey(), BrokenLeg.SPOT_ONLY);
            } else if (now.perp()) {
                broken.put(entry.getKey(), BrokenLeg.PERP_ONLY);
            }
            // 两条腿都没了 = 已完全平仓，不是事故
        }
        return broken;
    }

    /** @return 该值是否有量（null 视为 0） */
    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    /**
     * 两条腿是否有量。
     *
     * @param spot 现货腿是否有量
     * @param perp 合约腿是否有量
     */
    record Legs(boolean spot, boolean perp) {

        /** 两腿都没有。 */
        static final Legs NONE = new Legs(false, false);

        /** @return 是否两腿配对（delta 中性的正常状态） */
        boolean paired() {
            return spot && perp;
        }

        /** @return 是否只剩一条腿 */
        boolean single() {
            return spot != perp;
        }
    }

    /** 单边敞口的类型：残留的是哪条腿。 */
    enum BrokenLeg {
        /** 只剩现货腿（合约腿消失，多见于 ADL / 强平）。 */
        SPOT_ONLY,
        /** 只剩合约腿（现货腿消失）。 */
        PERP_ONLY
    }

    /** @return 每个交易对的 24h 成交额 */
    private Map<String, BigDecimal> turnoverBySymbol() {
        Map<String, BigDecimal> map = new HashMap<>();
        for (Ticker ticker : publicClient.tickers(BitgetPublicClient.USDT_FUTURES)) {
            if (ticker.turnover24h() != null && !ticker.turnover24h().isBlank()) {
                try {
                    map.put(ticker.symbol(), new BigDecimal(ticker.turnover24h()));
                } catch (NumberFormatException ignored) {
                    // 忽略异常值
                }
            }
        }
        return map;
    }

    /**
     * 把交易所的真实持仓换算成"占账户权益的权重"。
     *
     * <p>遍历的是交易所的<b>全部</b>永续持仓，而不是只遍历篮子——这样"已掉出篮子但仍持仓"
     * 的孤儿仓位也会被看见，进而在下次调仓时被平掉。
     */
    private Map<String, BigDecimal> currentWeights(BigDecimal equity, Map<String, BigDecimal> spotHoldings,
                                                   Map<String, BigDecimal> perpHoldings) {
        Map<String, BigDecimal> weights = new LinkedHashMap<>();
        if (equity.signum() <= 0) {
            return weights;
        }
        for (Map.Entry<String, BigDecimal> entry : perpHoldings.entrySet()) {
            String symbol = entry.getKey();
            BigDecimal perp = entry.getValue();
            if (perp.signum() <= 0) {
                continue;
            }
            BigDecimal spot = spotHoldings.getOrDefault(baseCoinOf(symbol), BigDecimal.ZERO);
            if (spot.signum() <= 0) {
                continue;
            }
            // 权重用合约腿的名义价值近似（两腿本该等值）
            BigDecimal price = lastPrice(symbol);
            if (price.signum() <= 0) {
                continue;
            }
            weights.put(symbol, perp.multiply(price).divide(equity, 8, RoundingMode.HALF_UP));
        }
        return weights;
    }

    /** USDT 计价交易对里，把 "BTCUSDT" 还原成基础币 "BTC"。 */
    private static String baseCoinOf(String symbol) {
        return symbol.endsWith("USDT") ? symbol.substring(0, symbol.length() - 4) : symbol;
    }

    /**
     * 给"已不在篮子里但仍有持仓"的币拼一个最小 {@link WatchCoin}，好让它走平仓逻辑。
     *
     * <p>现货与永续的交易对符号在 USDT 计价下相同（如 FARTCOINUSDT），
     * 所以这里两条腿都用同一个符号即可。
     */
    private static WatchCoin orphanCoin(String futuresSymbol) {
        WatchCoin coin = new WatchCoin();
        coin.setBaseCoin(baseCoinOf(futuresSymbol));
        coin.setSpotSymbol(futuresSymbol);
        coin.setFuturesSymbol(futuresSymbol);
        coin.setFuturesCategory(BitgetPublicClient.USDT_FUTURES);
        return coin;
    }

    private BigDecimal lastPrice(String symbol) {
        for (Ticker ticker : publicClient.tickers(BitgetPublicClient.USDT_FUTURES)) {
            if (symbol.equals(ticker.symbol()) && ticker.lastPrice() != null) {
                return decimal(ticker.lastPrice());
            }
        }
        return BigDecimal.ZERO;
    }

    private static BigDecimal decimal(String value) {
        return value == null || value.isBlank() ? BigDecimal.ZERO : new BigDecimal(value);
    }

    private static String pct(BigDecimal value) {
        return value.multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP) + "%";
    }

    private static String render(Map<String, BigDecimal> weights) {
        if (weights.isEmpty()) {
            return "空仓";
        }
        StringBuilder sb = new StringBuilder();
        weights.forEach((symbol, weight) -> sb.append(symbol).append('=').append(pct(weight)).append(' '));
        return sb.toString().trim();
    }
}
