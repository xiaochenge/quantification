package com.quantification.astock;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * 配置绑定测试：确认 {@code application.yml} 的 {@code astock} 段真的能绑到
 * {@link AstockProperties}（record + 嵌套 record）。
 *
 * <p><b>为什么值得单独测</b>：这个模块的参数是构造器绑定的，Key 拼错一个字母，
 * 不是"用默认值"，而是**启动直接失败**。生产环境由 launchd KeepAlive 托管，
 * 启动失败会变成重启风暴 —— 所以在部署前把 YAML 与 record 对齐这件事测掉，
 * 比上线后再排错便宜得多。
 *
 * <p>这个用例不需要数据库、不需要 Spring 上下文，跑得很快。
 */
class AstockPropertiesBindingTest {

    @Test
    @DisplayName("application.yml 的 astock 段能完整绑定（含嵌套 rules）")
    void bindsFromApplicationYaml() throws Exception {
        List<PropertySource<?>> sources = new ArrayList<>(new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml")));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));

        // 回归：record 必须标 @ConfigurationProperties，否则 @EnableConfigurationProperties 启动即失败
        // （2026-12-01 部署踩过：只写了 @EnableConfigurationProperties、漏了注解，应用直接起不来）
        assertThat(AstockProperties.class.getAnnotation(ConfigurationProperties.class))
                .as("AstockProperties 缺少 @ConfigurationProperties 注解，启动会失败")
                .isNotNull();

        AstockProperties props = binder.bind("astock", AstockProperties.class)
                .orElseThrow(() -> new AssertionError("application.yml 里没有可用的 astock 段"));

        assertThat(props.enabled()).isTrue();
        assertThat(props.dryRun()).isFalse();
        assertThat(props.priceTime()).isEqualTo("11:30");
        assertThat(props.pushTime()).isEqualTo("12:00");
        assertThat(props.entryYield()).isEqualTo(5.0);
        assertThat(props.exitYield()).isEqualTo(4.7);
        assertThat(props.mailTopN()).isEqualTo(30);
        assertThat(props.requestIntervalMs()).as("30 秒一次：直连出口会被东财限流，宁慢勿被封").isEqualTo(30000);
        assertThat(props.repushAfterDays()).as("已接收后多少天重新推").isEqualTo(7);
        assertThat(props.maxFinancialFetchPerRun()).isEqualTo(400);
        assertThat(props.dpsMaxAgeMonths()).as("分红新鲜度窗口，防停发公司的假高股息").isEqualTo(15);

        AstockProperties.Rules rules = props.rules();
        assertThat(rules).as("astock.rules 没绑上，启动会直接失败").isNotNull();
        assertThat(rules.dividendStreakYears()).isEqualTo(5);
        assertThat(rules.dpsLookbackYears()).isEqualTo(5);
        assertThat(rules.dpsDropMinPct()).isEqualTo(80.0);
        assertThat(rules.dpsDrawdownMaxPct()).isEqualTo(40.0);
        assertThat(rules.dpsJumpMaxPct()).isEqualTo(200.0);
        assertThat(rules.payoutMax()).isEqualTo(95.0);
        assertThat(rules.cashShareMin()).isEqualTo(80.0);
        assertThat(rules.dividendToFcfMax()).isEqualTo(1.0);
        assertThat(rules.payoutChangeMax()).isEqualTo(30.0);
        assertThat(rules.ocfToNp5yMin()).isEqualTo(0.9);
        assertThat(rules.deductedRatioMin()).isEqualTo(85.0);
        assertThat(rules.receivablesGapMax()).isEqualTo(30.0);
        assertThat(rules.inventoryGapMax()).isEqualTo(10.0);
        assertThat(rules.goodwillRatioMax()).isEqualTo(10.0);
        assertThat(rules.debtToEbitdaMax()).isEqualTo(1.5);
        assertThat(rules.debtRatioMax()).isEqualTo(50.0);
        assertThat(rules.listedYearsMin()).isEqualTo(4);
        assertThat(rules.grossMarginDeclineMax()).isEqualTo(8.0);
        assertThat(rules.grossMarginDeclineYears()).isEqualTo(3);
        assertThat(rules.profitYoyFail()).isEqualTo(-15.0);
        assertThat(rules.profitYoyFailPeriods()).isEqualTo(2);
        assertThat(rules.ocfToNpFail()).isEqualTo(0.8);
        assertThat(rules.ocfToNpFailPeriods()).isEqualTo(2);
        assertThat(rules.roeTrendMin()).isEqualTo(10.0);
        assertThat(rules.roeTrendYears()).isEqualTo(3);
    }
}
