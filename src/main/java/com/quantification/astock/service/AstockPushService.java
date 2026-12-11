package com.quantification.astock.service;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.entity.AstockPoolEvent;
import com.quantification.astock.entity.AstockPushLog;
import com.quantification.astock.entity.AstockQuote;
import com.quantification.astock.mapper.AstockPushLogMapper;
import com.quantification.astock.model.AstockEventType;
import com.quantification.astock.model.AstockReasonType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 每日推送（设计 6.3）：组邮件、幂等、落 {@code astock_push_log}。
 *
 * <p><b>格式要求</b>（每行一眼看完，按股息率降序）：
 * <pre>
 * 【入池 2 只】
 * 600036 招商银行   11:30 38.20  股息率 5.42%   财务准入: 通过
 *
 * 【出池 1 只】
 * 600900 长江电力   11:30 31.40  股息率 4.55%   出池原因: 股息率跌破（价格因素）
 *
 * 【⚠️ 分红变化 1 只】
 * 002884 凌霄泵业   11:30 16.79  股息率 4.20%   分红预案 1.00 → 0.70 元
 *
 * 【数据异常 1 只】
 * 000002 万科A      2026 三季报缺失        状态冻结（不判入池/出池）
 * </pre>
 *
 * <p><b>幂等</b>：同一 (日期, 时点) 只发一次。失败（FAILED）不算"发过"，允许当天重跑补发。
 * <p><b>截断</b>：池子大时按股息率降序只列前 N 只（默认 30），末尾写"另有 N 只，见后台"。
 */
@Service
public class AstockPushService {

    private static final Logger log = LoggerFactory.getLogger(AstockPushService.class);

    /** 推送记录数据访问。 */
    private final AstockPushLogMapper pushLogMapper;

    /** 邮件发送器。 */
    private final AstockMailSender mailSender;

    /** 模块参数（时点、条数上限、dry-run）。 */
    private final AstockProperties properties;

    public AstockPushService(AstockPushLogMapper pushLogMapper, AstockMailSender mailSender,
                             AstockProperties properties) {
        this.pushLogMapper = pushLogMapper;
        this.mailSender = mailSender;
        this.properties = properties;
    }

    /**
     * 一条"数据异常"（不判入池/出池，状态冻结）。
     *
     * @param stockCode 股票代码
     * @param stockName 股票简称
     * @param reason    原因，如「2026 三季报缺失」「除权期（股息率波动不计）」
     */
    public record Anomaly(String stockCode, String stockName, String reason) {
    }

    /**
     * 一次推送的结果。
     *
     * @param sent    是否真的发出去了
     * @param skipped 是否因为当天已发过而跳过
     * @param subject 主题
     */
    public record PushResult(boolean sent, boolean skipped, String subject) {
    }

    /**
     * 组装并发送当日推送。
     *
     * @param pushDate  交易日
     * @param events    未确认事件（可能为空）
     * @param quotes    当日 11:30 行情（用来显示价格）；不在其中的股票显示 —
     * @param anomalies 数据异常列表
     * @return 推送结果
     */
    public PushResult push(LocalDate pushDate, List<AstockPoolEvent> events, List<AstockQuote> quotes,
                           List<Anomaly> anomalies) {
        return push(pushDate, events, quotes, anomalies, false);
    }

    /**
     * 推送（可强制重发）。
     *
     * @param pushDate     推送日
     * @param events       未确认事件
     * @param quotes       当日行情
     * @param anomalies    数据异常
     * @param forceResend  true = 忽略"当天已推过"的幂等（只给手工运维用，别让定时任务走这条路）
     * @return 推送结果
     */
    public PushResult push(LocalDate pushDate, List<AstockPoolEvent> events, List<AstockQuote> quotes,
                           List<Anomaly> anomalies, boolean forceResend) {
        String pushTime = properties.pushTime();
        if (!forceResend && pushLogMapper.countBatch(pushDate, pushTime) > 0) {
            log.info("A股推送：{} {} 已经发过，跳过（幂等）", pushDate, pushTime);
            return new PushResult(false, true, null);
        }

        Map<String, AstockQuote> quoteByCode = quotes.stream()
                .collect(Collectors.toMap(AstockQuote::getStockCode, q -> q, (a, b) -> a));
        List<AstockPoolEvent> sorted = events.stream()
                .sorted(Comparator.comparing((AstockPoolEvent e) -> nz(e.getDividendYield())).reversed()
                        .thenComparing(AstockPoolEvent::getStockCode))
                .toList();
        List<AstockPoolEvent> shown = sorted.size() > properties.mailTopN()
                ? sorted.subList(0, properties.mailTopN()) : sorted;
        int omitted = sorted.size() - shown.size();

        String subject = buildSubject(pushDate, events, anomalies);
        String body = buildBody(shown, omitted, quoteByCode, anomalies);

        if (properties.dryRun()) {
            log.info("A股推送（dry-run，不发信）：{}\n{}", subject, body);
            logBatch(pushDate, pushTime, shown, "SKIPPED", "dry-run");
            return new PushResult(false, false, subject);
        }

        boolean ok = mailSender.send(subject, body);
        logBatch(pushDate, pushTime, shown, ok ? "SUCCESS" : "FAILED", ok ? null : "SMTP 发送失败");
        return new PushResult(ok, false, subject);
    }

    /**
     * 每只股票最后一次被推送的日期（"已接收 N 天后重新推"要用）。
     *
     * @return 股票代码 → 最后推送日期
     */
    public Map<String, java.time.LocalDate> lastPushDates() {
        Map<String, java.time.LocalDate> result = new HashMap<>();
        for (AstockPushLog row : pushLogMapper.findLastPushByStock()) {
            if (row.getStockCode() != null && row.getPushDate() != null) {
                result.put(row.getStockCode(), row.getPushDate());
            }
        }
        return result;
    }

    /** 组装主题：`2026-11-30 投资池：入池 2 / 出池 1 / 数据异常 0`。 */
    static String buildSubject(LocalDate date, List<AstockPoolEvent> events, List<Anomaly> anomalies) {
        long enter = events.stream().filter(e -> AstockEventType.ENTER.name().equals(e.getEventType())).count();
        long exit = events.stream().filter(e -> AstockEventType.EXIT.name().equals(e.getEventType())).count();
        return date + " 投资池：入池 " + enter + " / 出池 " + exit + " / 数据异常 " + anomalies.size();
    }

    /**
     * 组装正文（分四段，段内按股息率降序）。
     *
     * <p>分段不是装饰：只在"出池"里混着写，你分不清是"涨了不划算"还是"公司变坏了"。
     */
    String buildBody(List<AstockPoolEvent> shown, int omitted, Map<String, AstockQuote> quoteByCode,
                     List<Anomaly> anomalies) {
        Map<String, List<AstockPoolEvent>> sections = new LinkedHashMap<>();
        sections.put("【入池", new ArrayList<>());
        sections.put("【出池", new ArrayList<>());
        sections.put("【⚠️ 分红变化", new ArrayList<>());
        for (AstockPoolEvent event : shown) {
            if (AstockEventType.ENTER.name().equals(event.getEventType())) {
                sections.get("【入池").add(event);
            } else if (AstockReasonType.DIVIDEND.name().equals(event.getReasonType())) {
                sections.get("【⚠️ 分红变化").add(event);
            } else {
                sections.get("【出池").add(event);
            }
        }

        StringBuilder body = new StringBuilder();
        appendSection(body, "【入池", sections.get("【入池"), quoteByCode, false);
        appendSection(body, "【出池", sections.get("【出池"), quoteByCode, true);
        appendSection(body, "【⚠️ 分红变化", sections.get("【⚠️ 分红变化"), quoteByCode, true);

        if (!anomalies.isEmpty()) {
            body.append("【数据异常 ").append(anomalies.size()).append(" 只】\n");
            for (Anomaly anomaly : anomalies) {
                body.append(anomaly.stockCode()).append(' ').append(nvl(anomaly.stockName()))
                        .append("   ").append(anomaly.reason())
                        .append("   状态冻结（不判入池/出池）\n");
            }
            body.append('\n');
        }
        if (omitted > 0) {
            body.append("另有 ").append(omitted).append(" 只，见后台。\n");
        }
        if (body.isEmpty()) {
            body.append("今天没有入池/出池变化，数据异常 ").append(anomalies.size()).append(" 只。\n");
        }
        body.append("\n—— 价格基准 ").append(properties.priceTime())
                .append("，财务准入通过 ≠ 可以买，最终判断由人工/另一个 agent 负责。\n");
        return body.toString();
    }

    /** 追加一段（空段不输出）。 */
    private void appendSection(StringBuilder body, String title, List<AstockPoolEvent> events,
                               Map<String, AstockQuote> quoteByCode, boolean withReason) {
        if (events.isEmpty()) {
            return;
        }
        body.append(title).append(' ').append(events.size()).append(" 只】\n");
        for (AstockPoolEvent event : events) {
            AstockQuote quote = quoteByCode.get(event.getStockCode());
            String price = quote == null || quote.getClose() == null
                    ? "—" : quote.getClose().stripTrailingZeros().toPlainString();
            String time = quote == null ? "—" : quote.getPriceTime();
            String yield = event.getDividendYield() == null
                    ? "—" : event.getDividendYield().stripTrailingZeros().toPlainString() + "%";
            body.append(event.getStockCode()).append(' ').append(padRight(nvl(event.getStockName())))
                    .append(' ').append(time).append(' ').append(padLeft(price, 8))
                    .append("   股息率 ").append(padRight(yield, 8));
            if (withReason) {
                body.append("   出池原因: ").append(nvl(event.getReasonDetail()));
            } else {
                body.append("   财务准入: 通过");
            }
            body.append('\n');
        }
        body.append('\n');
    }

    /** 落推送日志：一条批次标记行（event_id=0）+ 每个事件一行。 */
    private void logBatch(LocalDate pushDate, String pushTime, List<AstockPoolEvent> events,
                          String status, String failReason) {
        AstockPushLog marker = new AstockPushLog();
        marker.setPushDate(pushDate);
        marker.setPushTime(pushTime);
        marker.setStockCode("-");
        marker.setEventId(0L);
        marker.setSentAt(LocalDateTime.now());
        marker.setSendStatus(status);
        marker.setFailReason(failReason);
        pushLogMapper.insert(marker);

        for (AstockPoolEvent event : events) {
            AstockPushLog row = new AstockPushLog();
            row.setPushDate(pushDate);
            row.setPushTime(pushTime);
            row.setStockCode(event.getStockCode());
            row.setEventId(event.getId() == null ? 0L : event.getId());
            row.setSentAt(LocalDateTime.now());
            row.setSendStatus(status);
            row.setFailReason(failReason);
            pushLogMapper.insert(row);
        }
    }

    /** 中文按显示宽度补齐（中文字符算 2 列），让每行对齐好读。 */
    static String padRight(String text) {
        return padRight(text, 12);
    }

    /** 右侧补空格到指定显示宽度。 */
    static String padRight(String text, int width) {
        return text + " ".repeat(Math.max(0, width - displayWidth(text)));
    }

    /** 左侧补空格到指定显示宽度。 */
    static String padLeft(String text, int target) {
        return " ".repeat(Math.max(0, target - displayWidth(text))) + text;
    }

    /** 显示宽度：中文/全角算 2，其它算 1。 */
    static int displayWidth(String text) {
        int width = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            width += c > 0x2E7F ? 2 : 1;
        }
        return width;
    }

    /** null → 空串。 */
    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    /** null → 0，便于排序。 */
    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
