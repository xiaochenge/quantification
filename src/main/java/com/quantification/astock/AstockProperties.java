package com.quantification.astock;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * A 股投资池模块的可调参数（前缀 {@code astock}，见 application.yml）。
 *
 * <p>用 record + 构造器绑定：参数只读、不会被谁中途改掉，判断就不再"跑着跑着口径变了"。
 * 默认值写在 application.yml 里，这里只做类型声明 —— 改阈值请改 YAML，不要改代码。
 *
 * <p><b>比率类参数都是百分数</b>（{@code 5.0} 表示 5.0%），与库表字段口径一致。
 *
 * @param enabled                   总开关：false = 定时任务直接跳过（调试/停用用）
 * @param dryRun                    true = 只算不落库、不发邮件（首次上线先观察用）
 * @param priceTime                 用哪个价格基准算股息率，固定 11:30（上午收盘）
 * @param pushTime                  推送时点标记，固定 12:00，同时是幂等键的一部分
 * @param entryYield                入池股息率门槛（%，5.0）
 * @param exitYield                 出池股息率门槛（%，4.7）。比入池低形成滞回，防边界天天进出
 * @param mailTopN                  邮件正文按股息率降序最多列多少只（30），其余写"另有 N 只，见后台"
 * @param requestIntervalMs         东财请求间隔（毫秒，300 ≈ 3 次/秒），必须节流，否则会被限流
 * @param maxRetries                单次请求失败的重试次数
 * @param maxFinancialFetchPerRun   单次运行最多拉多少只股票的财务（冷启动保护，防一轮跑几小时）
 * @param dpsMaxAgeMonths           分红"新鲜度"上限（月，15）：超过这个窗口的旧分红不当作当前股息率。
 *                                  不设上限会让停发多年的公司一直用几年前的 DPS 除今天的低价，
 *                                  算出 20%~60% 的假高股息（2026-12-01 首轮真实运行踩过）
 * @param rules                     财务准入阈值（第 4 章 A~E 组）
 */
@ConfigurationProperties(prefix = "astock")
public record AstockProperties(
        boolean enabled,
        boolean dryRun,
        String priceTime,
        String pushTime,
        double entryYield,
        double exitYield,
        int mailTopN,
        int repushAfterDays,
        int requestIntervalMs,
        int maxRetries,
        int maxFinancialFetchPerRun,
        int dpsMaxAgeMonths,
        Rules rules) {

    /**
     * 财务准入规则阈值（设计第 4 章）。
     *
     * <p>每条都留了余量：阈值以凌霄泵业标定，但刻意宽于它的实测值，
     * 避免用一家公司把标准定死（过拟合）。
     *
     * @param dividendStreakYears       A1 连续现金分红年数下限（年）
     * @param dpsLookbackYears          A2 倒查年数（5；上市不足 5 年时按实际年数，最少 4）
     * @param dpsDropMinPct             A2 单年 DPS 不得低于上年的百分比（80 = 最多允许回落 20%）
     * @param dpsDrawdownMaxPct         A2 回看窗口内 DPS 最大回撤上限（%，40）：从任一前期高点回落超过它才失效；
     *                                  连续增长不惩罚（与旧的"窗口极差"区别）
     * @param dpsJumpMaxPct             A2 单年 DPS 超过上年的百分比（200）→ 标记"突击分红"，只提示不拦截
     * @param payoutMax                 A3 分红率上限（%，95），高于此不可持续；>100% 直接排除
     * @param cashShareMin              A4 现金分红占分配方案比例下限（%，80），排除高送转充数；分母不含利润
     * @param dividendToFcfMax          A5 分红 / 自由现金流上限（倍数，1.0）
     * @param payoutChangeMax           A6 分红率 3 年变化幅度上限（百分点，30）
     * @param ocfToNp5yMin              B1 经营现金流 / 净利润 5 年累计下限（倍数，0.9）
     * @param deductedRatioMin          B2 扣非净利润 / 净利润下限（%，85）
     * @param receivablesGapMax         B3 应收账款增速 − 营收增速上限（百分点，30；2026-12-17 由 10 放宽）
     * @param inventoryGapMax           B4 存货增速 − 营收增速上限（百分点，10）
     * @param goodwillRatioMax          B5 商誉余额 / 净资产上限（%，10）。是资产负债表上的商誉，不是收购溢价率
     * @param debtToEbitdaMax           C1 有息负债 / EBITDA 上限（倍数，1.5）
     * @param debtRatioMax              C3 资产负债率上限（%，50）
     * @param listedYearsMin            E3 上市年数下限（年，4）
     * @param grossMarginDeclineMax     D1 近 3 年毛利率累计下滑上限（百分点，>5 即失效）
     * @param grossMarginDeclineYears   D1 回看的年数（3）
     * @param profitYoyFail             D2 净利润同比失效线（%，-15）
     * @param profitYoyFailPeriods      D2 连续多少期低于失效线才算失效（2）
     * @param ocfToNpFail               D3 经营现金流/净利失效线（倍数，0.8）
     * @param ocfToNpFailPeriods        D3 连续多少期低于失效线才算失效（2）
     * @param roeTrendMin               D4 ROE 趋势下限（%，10）：3 年斜率向下且低于此值即失效
     * @param roeTrendYears             D4 回看的年数（3）
     */
    public record Rules(
            int dividendStreakYears,
            int dpsLookbackYears,
            double dpsDropMinPct,
            double dpsDrawdownMaxPct,
            double dpsJumpMaxPct,
            double payoutMax,
            double cashShareMin,
            double dividendToFcfMax,
            double payoutChangeMax,
            double ocfToNp5yMin,
            double deductedRatioMin,
            double receivablesGapMax,
            double inventoryGapMax,
            double goodwillRatioMax,
            double debtToEbitdaMax,
            double debtRatioMax,
            int listedYearsMin,
            double grossMarginDeclineMax,
            int grossMarginDeclineYears,
            double profitYoyFail,
            int profitYoyFailPeriods,
            double ocfToNpFail,
            int ocfToNpFailPeriods,
            double roeTrendMin,
            int roeTrendYears) {
    }
}
