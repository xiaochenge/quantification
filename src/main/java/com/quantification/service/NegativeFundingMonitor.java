package com.quantification.service;

import com.quantification.bitget.BitgetPrivateClient.Position;
import com.quantification.bitget.BitgetPublicClient;
import com.quantification.entity.FundingRateHistory;
import com.quantification.exchange.ExchangeGateway;
import com.quantification.mapper.FundingRateHistoryMapper;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 负资金费监控：盯"持仓币的费率连续为负"这一种持续失血。
 *
 * <p><b>为什么只发邮件、不自动平仓</b>：策略吃的是"做空永续收正资金费"，费率转负意味着
 * 这个仓位每天都在倒贴钱。但费率偶尔会因行情抖动在某几次结算点归零甚至转负，单点不足以说明问题；
 * 一旦真正"连续几天都为负"，则需要人来判断（可能是结构性转空，也可能是暂时性回撤）。
 * 所以这里只做两件事：<b>识别"最近 N 小时每一次结算费率都非正、且至少一次为负"</b>，
 * 然后<b>发邮件</b>，把"平还是留"的决定权交给人工。
 *
 * <p>配置见 {@code alert.negative-funding} 段。
 */
@Service
public class NegativeFundingMonitor {

    private static final Logger log = LoggerFactory.getLogger(NegativeFundingMonitor.class);

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ExchangeGateway exchange;
    private final FundingRateHistoryMapper historyMapper;
    private final MailAlertService mailAlert;
    private final boolean enabled;
    private final int lookbackHours;
    private final int minSettlements;
    private final int maxDataAgeHours;

    public NegativeFundingMonitor(ExchangeGateway exchange,
                                  FundingRateHistoryMapper historyMapper,
                                  MailAlertService mailAlert,
                                  @Value("${alert.negative-funding.enabled:true}") boolean enabled,
                                  @Value("${alert.negative-funding.lookback-hours:72}") int lookbackHours,
                                  @Value("${alert.negative-funding.min-settlements:3}") int minSettlements,
                                  @Value("${alert.negative-funding.max-data-age-hours:12}") int maxDataAgeHours) {
        this.exchange = exchange;
        this.historyMapper = historyMapper;
        this.mailAlert = mailAlert;
        this.enabled = enabled;
        this.lookbackHours = lookbackHours;
        this.minSettlements = minSettlements;
        this.maxDataAgeHours = maxDataAgeHours;
    }

    /** 周期检查（默认每天一次，见 application.yml）。 */
    @Scheduled(initialDelayString = "${alert.negative-funding.initial-delay-ms:3600000}",
               fixedDelayString = "${alert.negative-funding.check-interval-ms:86400000}")
    public void check() {
        if (!enabled) {
            return;
        }
        try {
            List<Position> positions = exchange.positions(BitgetPublicClient.USDT_FUTURES, null);
            for (Position position : positions) {
                if (position == null || position.total() == null
                        || new BigDecimal(position.total()).signum() <= 0) {
                    continue;
                }
                SustainedNegative detail = sustainedNegative(position.symbol());
                if (detail != null) {
                    String subject = "持仓币连续负资金费：" + position.symbol();
                    log.warn("{}：最近 {} 小时 {} 个结算点费率均非正、至少一次为负，最近费率 {}",
                            subject, detail.hours(), detail.samples(), plain(detail.lastRate()));
                    mailAlert.send(subject,
                            "该币最近 " + detail.hours() + " 小时里的 " + detail.samples()
                                    + " 个结算点，资金费率没有一次为正、且至少一次为负（最近一次 "
                                    + plain(detail.lastRate()) + "）。\n"
                                    + "含义：当前是做空永续收正费率的策略，负费率意味着这个仓位在持续付费。\n"
                                    + "本监控只告警、不自动平仓，请你决定是继续持有、平仓还是换仓。\n"
                                    + "发现时间：" + LocalDateTime.now(ZONE));
                }
            }
        } catch (Exception e) {
            // 监控绝不能因为自己抛错而影响调度
            log.warn("负资金费监控检查异常（忽略，下个周期继续）：{}", e.getMessage());
        }
    }

    /**
     * 判断某个币是否处于"持续负费率"。
     *
     * @return 命中时返回细节；未命中返回 null
     */
    private SustainedNegative sustainedNegative(String symbol) {
        LocalDateTime now = LocalDateTime.now(ZONE);
        LocalDateTime from = now.minusHours(lookbackHours);
        List<FundingRateHistory> points = historyMapper.findSettlementsBetween(symbol, from, now);
        if (points == null || points.size() < minSettlements) {
            return null;   // 结算点太少，不足以判断
        }
        LocalDateTime lastTime = points.get(points.size() - 1).getFundingTime();
        if (lastTime == null || Duration.between(lastTime, now).toHours() > maxDataAgeHours) {
            return null;   // 数据太旧（可能采集断档），宁可少报也不误报
        }
        boolean anyNegative = false;
        for (FundingRateHistory point : points) {
            BigDecimal rate = point.getFundingRate();
            if (rate == null) {
                continue;
            }
            if (rate.signum() > 0) {
                return null;   // 出现过正费率，说明不是持续为负
            }
            if (rate.signum() < 0) {
                anyNegative = true;
            }
        }
        if (!anyNegative) {
            return null;   // 全是 0，不算"负"
        }
        return new SustainedNegative(lookbackHours, points.size(), points.get(points.size() - 1).getFundingRate());
    }

    /** @return 费率文本，空值兜底为 0，避免邮件里出现 null */
    private static String plain(BigDecimal value) {
        return value == null ? "0" : value.toPlainString();
    }

    private record SustainedNegative(int hours, int samples, BigDecimal lastRate) {
    }
}
