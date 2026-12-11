package com.quantification.astock.web;

import com.quantification.astock.entity.AstockPoolEvent;
import com.quantification.astock.entity.AstockPushLog;
import com.quantification.astock.job.AstockDailyJob;
import com.quantification.astock.mapper.AstockPushLogMapper;
import com.quantification.astock.service.AstockAdmissionService;
import com.quantification.astock.service.AstockPoolService;
import com.quantification.astock.service.AstockQuoteService;
import com.quantification.astock.service.AstockHoldingService;
import com.quantification.astock.service.AstockScanService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A 股投资池的后台接口（设计第 7 章）。
 *
 * <p><b>本模块唯一的写操作</b>就是这里的「已接收」（{@code POST /ack}）：
 * 把事件标记为 confirmed，之后该股从推送里消失；状态一变会重新产生新事件、重新每天推。
 *
 * <p><b>访问方式</b>：沿用现有"免登录只读后台"的模型 —— 靠网络层隔离
 * （手机连 Tailscale 访问 {@code http://100.x.x.x:8080}，<b>不开放公网</b>）。
 * 若要暴露到公网，必须先加鉴权，否则任何人都能替你点「已接收」，把提醒关掉。
 */
@RestController
@RequestMapping("/api/admin/astock")
public class AstockController {

    /** 池子状态机（事件读 + 确认）。 */
    private final AstockPoolService poolService;

    /** 行情（全市场扫描：股息率排行与池子覆盖）。 */
    private final AstockQuoteService quoteService;

    private final AstockScanService scanService;

    /** 持仓（持仓中的股票不再推送）。 */
    private final AstockHoldingService holdingService;

    /** 模块参数（接收默认暂停天数等）。 */
    private final com.quantification.astock.AstockProperties properties;

    /** 每日任务（手工触发一轮，运维/上线验证用）。 */
    private final AstockDailyJob dailyJob;

    /** 「为什么没进池」诊断（只读，用缓存数据跑规则）。 */
    private final AstockAdmissionService admissionService;

    /** 推送记录（核对"当时推了什么"）。 */
    private final AstockPushLogMapper pushLogMapper;

    public AstockController(AstockPoolService poolService, AstockQuoteService quoteService,
                            AstockScanService scanService, AstockHoldingService holdingService,
                            AstockDailyJob dailyJob, AstockAdmissionService admissionService,
                            com.quantification.astock.AstockProperties properties,
                            AstockPushLogMapper pushLogMapper) {
        this.poolService = poolService;
        this.quoteService = quoteService;
        this.scanService = scanService;
        this.holdingService = holdingService;
        this.properties = properties;
        this.dailyJob = dailyJob;
        this.admissionService = admissionService;
        this.pushLogMapper = pushLogMapper;
    }

    /**
     * 手工跑一轮（运维/上线验证用）。
     *
     * <p>异步执行、立即返回：一轮要拉全市场行情 + 分红 + 候选财务，可能跑几分钟到几十分钟，
     * 同步 HTTP 会超时。跑完刷新「全市场扫描」与「投资池与确认」就能看到结果。
     *
     * <p><b>幂等</b>：当天已经推过时，默认跳过（设计 6.3）；传 {@code force=true}
     * 则只补数据、<b>不会重复发信</b>（发信仍由推送层自己拦）。
     *
     * @param force true = 今天已推送过也继续跑（补数据，不发第二封）
     * @param mail  true = 连邮件幂等也跳过，强行再发一封（手工运维专用，日常别用）
     * @return accepted=true 表示已入队；false 表示已有一轮在跑或模块未启用
     */
    @PostMapping("/run")
    public Map<String, Object> run(@RequestParam(defaultValue = "false") boolean force,
                                   @RequestParam(name = "mail", defaultValue = "false") boolean mail) {
        boolean accepted = dailyJob.triggerNow(force, mail);
        return Map.of(
                "accepted", accepted,
                "force", force,
                "mail", mail,
                "note", accepted
                        ? "已入队，约 12 分钟（2 秒/次节流；首轮补财务最多约 1 小时）；之后刷新页面看结果"
                        : "未受理：上一轮还在跑，或 astock.enabled=false");
    }

    /**
     * 「为什么没进池」诊断：用库里已有的行情 + 分红 + 财务快照当场跑一遍 A~E 规则。
     *
     * <p>池子空的时候光看"入池 0 只"没有信息量。这个接口把每条规则的
     * 通过/不通过/未核验摊开，回答"是股息率没到、还是财务哪条卡住了、还是压根没评估"。
     *
     * @param code 6 位股票代码
     * @param date 基准日（yyyy-MM-dd）；不传 = 今天
     * @return 诊断结果
     */
    @GetMapping("/admission")
    public AstockAdmissionService.AdmissionView admission(@RequestParam String code,
                                                          @RequestParam(required = false) String date) {
        LocalDate asOf = date == null || date.isBlank() ? null : LocalDate.parse(date);
        return admissionService.inspect(code, asOf);
    }

    /**
     * 全市场扫描（后台"A股 / 全市场扫描"页）：行情覆盖统计 + 股息率排行。
     *
     * <p>这是唯一能"看到全市场"的地方：5000+ 只都算了股息率，但**财务准入只对候选算过**，
     * 所以高股息却没进池的股票，可能是财务没过、也可能只是还没评估 ——
     * 页面上的"在池"标记就是区分它们的锚。
     *
     * @param date        交易日（yyyy-MM-dd）；不传 = 库里最近一个交易日
     * @param minYield    股息率下限（%，默认 0 = 只要有分红）
     * @param page        页码（从 1 开始；后台分页用，避免一次渲染几百行）
     * @param size        每页条数（默认 50，最多 200）
     * @return 扫描结果
     */
    @GetMapping("/scan")
    public AstockScanService.ScanResult scan(@RequestParam(required = false) String date,
                                              @RequestParam(name = "min-yield", defaultValue = "0") double minYield,
                                              @RequestParam(defaultValue = "1") int page,
                                              @RequestParam(defaultValue = "50") int size) {
        LocalDate day = date == null || date.isBlank() ? null : LocalDate.parse(date);
        return scanService.scan(day, minYield, page, size);
    }

    /**
     * 事件列表（含已确认）。
     *
     * <p><b>排序规则（设计第 7 章）</b>：分红变化 / 财务失效置顶，然后按事件时间倒序 ——
     * 这两类是你必须当天看的（分红下调直接击穿现金流目标，财务失效是红灯），
     * 不该被一堆"涨了不划算"的价格事件埋掉。
     *
     * @param limit 最多几条，默认 200
     * @return 事件列表
     */
    @GetMapping("/events")
    public List<AstockPoolEvent> events(@RequestParam(defaultValue = "200") int limit) {
        List<AstockPoolEvent> rows = new ArrayList<>(poolService.recent(Math.min(Math.max(limit, 1), 1000)));
        rows.sort(Comparator.comparingInt(AstockController::priority)
                .thenComparing(AstockPoolEvent::getEventTime, Comparator.reverseOrder()));
        return rows;
    }

    /** 排序权重：分红变化 0（最严重）、财务失效 1、其它 2。 */
    private static int priority(AstockPoolEvent event) {
        if ("DIVIDEND".equals(event.getReasonType())) {
            return 0;
        }
        if ("FINANCIAL".equals(event.getReasonType())) {
            return 1;
        }
        return 2;
    }

    /**
     * 未确认事件（= 每天在推的那些）。
     *
     * @return 未确认事件
     */
    @GetMapping("/unconfirmed")
    public List<AstockPoolEvent> unconfirmed() {
        return poolService.unconfirmed();
    }

    /**
     * 当前在池的股票（最新事件是 ENTER 的那些）。
     *
     * @return 在池股票的最新事件
     */
    @GetMapping("/pool")
    public List<AstockPoolEvent> pool() {
        return poolService.latestByStock().values().stream()
                .filter(e -> "ENTER".equals(e.getEventType()))
                .sorted((a, b) -> b.getEventTime().compareTo(a.getEventTime()))
                .collect(Collectors.toList());
    }

    /**
     * 「已接收」：把指定事件标记为已确认（可批量）。
     *
     * <p>设计 6.5 的代价要知道：确认 = 我知道了，不等于我买了。确认后该股不再推送，
     * 即使股息率涨到 8% 也不会提醒 —— 直到它的状态发生变化（出池/再入池）。
     *
     * @param request 要确认的事件 ID
     * @return 实际确认条数
     */
    @PostMapping("/ack")
    public Map<String, Object> ack(@RequestBody(required = false) AckRequest request) {
        Integer requested = request == null ? null : request.days();
        // 没指定就按配置的默认值（astock.repush-after-days），并夹在 0~365 天之间
        int days = requested == null ? properties.repushAfterDays() : requested;
        int confirmed = poolService.confirm(request == null ? null : request.ids(), days);
        return Map.of("confirmed", confirmed, "snoozeDays", days);
    }

    /**
     * 持仓列表。
     *
     * @return 持仓（新加入的在前）
     */
    @GetMapping("/holdings")
    public java.util.List<com.quantification.astock.mapper.AstockHoldingMapper.HoldingRow> holdings() {
        return holdingService.list();
    }

    /**
     * 加入持仓：<b>此后不再推送这只股票</b>。
     *
     * @param code 6 位代码
     * @param name 简称（可空）
     * @param note 备注（可空）
     * @return 操作结果
     */
    @PostMapping("/holding")
    public Map<String, Object> addHolding(@RequestParam String code,
                                          @RequestParam(required = false) String name,
                                          @RequestParam(required = false) String note) {
        boolean added = holdingService.add(code, name, note);
        return Map.of("code", code, "added", added,
                "note", added ? "已加入持仓，之后不再推送" : "已在持仓中，备注已更新");
    }

    /**
     * 移出持仓：<b>重新回到推送队列</b>。
     *
     * @param code 6 位代码
     * @return 操作结果
     */
    @DeleteMapping("/holding")
    public Map<String, Object> removeHolding(@RequestParam String code) {
        boolean removed = holdingService.remove(code);
        return Map.of("code", code, "removed", removed,
                "note", removed ? "已移出持仓，下次运行会重新推送" : "该股票不在持仓中");
    }

    /**
     * 某天的推送明细（含批次标记行），用于核对"那天推了什么、发成功没有"。
     *
     * @param date 推送日期（yyyy-MM-dd），默认今天
     * @return 推送记录
     */
    @GetMapping("/push-log")
    public List<AstockPushLog> pushLog(@RequestParam(required = false) String date) {
        LocalDate day = date == null || date.isBlank() ? LocalDate.now() : LocalDate.parse(date);
        return pushLogMapper.findByDate(day);
    }

    /**
     * 「已接收」的请求体。
     *
     * @param ids  事件 ID 列表
     * @param days 几天后重新提醒（不传 = 配置的默认值，通常 7 天）
     */
    public record AckRequest(List<Long> ids, Integer days) {
    }
}
