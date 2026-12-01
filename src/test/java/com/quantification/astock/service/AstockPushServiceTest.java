package com.quantification.astock.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.quantification.astock.AstockTestSupport;
import com.quantification.astock.entity.AstockPoolEvent;
import com.quantification.astock.entity.AstockQuote;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 邮件格式测试（设计 6.3）。
 *
 * <p>邮件是这个模块唯一的"用户界面"，格式错了等于没实现：每行要能一眼看完，
 * 出池必须写清原因，池子大时要截断并告诉人去后台看。
 */
class AstockPushServiceTest {

    private final AstockPushService pushService =
            new AstockPushService(null, null, AstockTestSupport.props());

    @Test
    @DisplayName("正文分四段：入池 / 出池 / 分红变化 / 数据异常")
    void rendersAllSections() {
        List<AstockPoolEvent> events = List.of(
                enter("600036", "招商银行", "5.42", "38.20"),
                exitPrice("600900", "长江电力", "4.55", "31.40"),
                exitDividend("002884", "凌霄泵业", "4.20", "16.79"));
        Map<String, AstockQuote> quotes = new LinkedHashMap<>();
        quotes.put("600036", quote("600036", "招商银行", "38.20"));
        quotes.put("600900", quote("600900", "长江电力", "31.40"));
        quotes.put("002884", quote("002884", "凌霄泵业", "16.79"));

        String body = pushService.buildBody(events, 0, quotes,
                List.of(new AstockPushService.Anomaly("000002", "万科A", "2026 三季报缺失")));

        assertThat(body).contains("【入池 1 只】", "【出池 1 只】", "【⚠️ 分红变化 1 只】", "【数据异常 1 只】");
        assertThat(body).contains("600036 招商银行").contains("股息率 5.42%").contains("财务准入: 通过");
        assertThat(body).contains("出池原因: 股息率 4.55% 跌破出池线 4.7%");
        assertThat(body).contains("000002 万科A").contains("状态冻结");
        assertThat(body).contains("11:30");
    }

    @Test
    @DisplayName("超过上限时末尾写「另有 N 只，见后台」")
    void showsOmittedCount() {
        String body = pushService.buildBody(
                List.of(enter("600036", "招商银行", "5.42", "38.20")), 67, Map.of(), List.of());

        assertThat(body).contains("另有 67 只，见后台");
    }

    @Test
    @DisplayName("主题写明入池/出池/异常数量，便于手机上看一眼")
    void subjectSummarisesCounts() {
        String subject = AstockPushService.buildSubject(LocalDate.of(2026, 11, 30),
                List.of(enter("600036", "招商银行", "5.42", "38.20"),
                        exitPrice("600900", "长江电力", "4.55", "31.40")),
                List.of(new AstockPushService.Anomaly("000002", "万科A", "缺数据")));

        assertThat(subject).isEqualTo("2026-11-30 投资池：入池 1 / 出池 1 / 数据异常 1");
    }

    @Test
    @DisplayName("中文字符按 2 列计算宽度，保证每行对齐")
    void chineseWidthIsTwo() {
        assertThat(AstockPushService.displayWidth("凌霄泵业")).isEqualTo(8);
        assertThat(AstockPushService.displayWidth("002884")).isEqualTo(6);
        assertThat(AstockPushService.displayWidth(AstockPushService.padRight("凌霄泵业"))).isEqualTo(12);
    }

    @Test
    @DisplayName("没有事件也没有异常时给一句明确说明，不发空白邮件")
    void emptyDaySaysSo() {
        String body = pushService.buildBody(List.of(), 0, Map.of(), List.of());

        assertThat(body).contains("今天没有入池/出池变化");
        assertThat(body).contains("财务准入通过 ≠ 可以买");
    }

    private static AstockPoolEvent enter(String code, String name, String yield, String price) {
        return event(code, name, "ENTER", "QUALIFIED", "ENTER_QUALIFIED",
                "财务准入通过，股息率 " + yield + "% ≥ 5.0%", yield, price);
    }

    private static AstockPoolEvent exitPrice(String code, String name, String yield, String price) {
        return event(code, name, "EXIT", "PRICE", "YIELD_BELOW_EXIT",
                "股息率 " + yield + "% 跌破出池线 4.7%", yield, price);
    }

    private static AstockPoolEvent exitDividend(String code, String name, String yield, String price) {
        return event(code, name, "EXIT", "DIVIDEND", "DIVIDEND_DOWNGRADE",
                "分红预案 1.00 → 0.70 元", yield, price);
    }

    private static AstockPoolEvent event(String code, String name, String type, String reasonType,
                                         String reasonCode, String detail, String yield, String price) {
        AstockPoolEvent event = new AstockPoolEvent();
        event.setId(1L);
        event.setStockCode(code);
        event.setStockName(name);
        event.setEventType(type);
        event.setReasonType(reasonType);
        event.setReasonCode(reasonCode);
        event.setReasonDetail(detail);
        event.setDividendYield(new BigDecimal(yield));
        event.setPrice(new BigDecimal(price));
        event.setEventTime(LocalDateTime.of(2026, 11, 30, 12, 0));
        event.setConfirmed(0);
        return event;
    }

    private static AstockQuote quote(String code, String name, String close) {
        AstockQuote quote = new AstockQuote();
        quote.setStockCode(code);
        quote.setStockName(name);
        quote.setClose(new BigDecimal(close));
        quote.setPriceTime("11:30");
        quote.setTradeDate(LocalDate.of(2026, 11, 30));
        return quote;
    }
}
