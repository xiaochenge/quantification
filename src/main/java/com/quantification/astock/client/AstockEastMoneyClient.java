package com.quantification.astock.client;

import com.quantification.astock.AstockProperties;
import com.quantification.astock.model.AstockRawRows.BalanceRow;
import com.quantification.astock.model.AstockRawRows.CashflowRow;
import com.quantification.astock.model.AstockRawRows.DividendPlan;
import com.quantification.astock.model.AstockRawRows.IndicatorRow;
import com.quantification.astock.model.AstockRawRows.IncomeRow;
import com.quantification.astock.model.AstockRawRows.QuoteSnapshot;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 东方财富免费公开接口的客户端（设计第 9 章）。
 *
 * <p><b>为什么是东财</b>：无需注册、无需 key、返回 JSON，Java 直接 HTTP 就能用。
 * Tushare 财务要 2000 积分、Baostock/AkShare 只有 Python 客户端，都不适合这个纯 Java 项目。
 *
 * <p><b>实测确认过的接口</b>（2026-11-30 联网核对过字段名，改之前请再核对一次）：
 * <ul>
 *   <li>全市场行情：{@code push2.eastmoney.com/api/qt/clist/get}，
 *       字段 f2=最新价 f5=成交量 f6=成交额 f12=代码 f14=简称 f20=总市值 f26=上市日期；</li>
 *   <li>分红明细：{@code datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_SHAREBONUS_DET}，
 *       字段 PRETAX_BONUS_RMB=每 10 股派息、BONUS_RATIO/IT_RATIO=送转、EX_DIVIDEND_DATE=除权日、
 *       ASSIGN_PROGRESS=方案进度、REPORT_DATE=报告期；</li>
 *   <li>主要指标：{@code emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/ZYZBAjaxNew}，
 *       XSMLL=毛利率、ROEJQ=加权 ROE、NCO_NETPROFIT=经营现金流/净利、ZCFZL=资产负债率、PER_EBIT=每股 EBIT；</li>
 *   <li>资产负债表：{@code RPT_F10_FINANCE_GBALANCE}，GOODWILL/MONETARYFUNDS/SHORT_LOAN/OPINION_TYPE；</li>
 *   <li>现金流量表：{@code RPT_DMSK_FN_CASHFLOW}，NETCASH_OPERATE=经营现金流、CONSTRUCT_LONG_ASSET=资本开支；</li>
 *   <li>交易日判定：{@code push2his.eastmoney.com/api/qt/stock/kline/get} 上证指数最后一根日线的日期。</li>
 * </ul>
 *
 * <p><b>节流与重试</b>：默认 300ms 一次（约 3 次/秒），失败按指数退避重试。
 * 这里<b>不做缓存</b>：缓存放库里（表就是缓存），进程重启不丢。
 */
@Component
public class AstockEastMoneyClient {

    private static final Logger log = LoggerFactory.getLogger(AstockEastMoneyClient.class);

    /** 行情分页大小：东财单页最多 100 条，5000+ 只约 56 页。 */
    private static final int QUOTE_PAGE_SIZE = 100;

    /** 行情整轮重试次数（每轮内部还有分页级重试与入口切换）。 */
    private static final int QUOTE_FETCH_ATTEMPTS = 3;

    /** 整轮重试之间的等待秒数：给东财节点恢复的时间，宁可慢也不要整轮报废。 */
    private static final int QUOTE_RETRY_SLEEP_SECONDS = 90;

    /** 分红分页大小（500 条一页，一年全市场约 10 页）。 */
    private static final int DIVIDEND_PAGE_SIZE = 500;

    /** 沪深 A 股（深主板 + 创业板 + 沪主板 + 科创板），不含 ETF / 北交所。 */
    private static final String MARKET_FILTER = "m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23";

    /** 上证指数 secid（1 = 沪市）。 */
    private static final String SH_INDEX_SECID = "1.000001";

    /**
     * 行情入口候选（按优先级）。东财会按出口 IP / 时段把请求 302 到不同节点，
     * 而且不同节点可用性不一样：2026-12-01 在 Mac 上实测
     * push2(https)=302 → push2delay、push2(http)=502、82.push2(http)=200。
     *
     * <p>所以这里做"入口降级"：先试上次成功的入口，再按顺序试其它入口，
     * 谁能用就记住谁。硬编码单一入口是撑不住的，这类 CDN 调度随时会变。
     */
    private static final String[] QUOTE_ENTRY_POINTS = {
            "http://82.push2.eastmoney.com",
            "https://push2delay.eastmoney.com",
            "https://push2.eastmoney.com"
    };

    /** 上市日期格式（yyyyMMdd）。 */
    private static final DateTimeFormatter COMPACT_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** HTTP 客户端（连接超时必须有：对端半开时不能把采集线程永久挂住）。 */
    private final HttpClient http;

    /** JSON 解析器。 */
    private final ObjectMapper mapper = new ObjectMapper();

    /** 请求间隔（毫秒）。 */
    private final long requestIntervalMs;

    /** 重试次数。 */
    private final int maxRetries;

    /** 上一次请求时间（毫秒），用于节流。 */
    private long lastRequestAt;

    /** 上次成功的行情入口（进程内记忆，省掉每页都试错）。 */
    private volatile String quoteEntryPoint;

    /**
     * @param properties       模块参数（取节流间隔与重试次数）
     * @param connectTimeoutMs 连接超时（毫秒），默认 5000
     */
    public AstockEastMoneyClient(AstockProperties properties,
                                 @Value("${astock.connect-timeout-ms:5000}") int connectTimeoutMs) {
        this.requestIntervalMs = Math.max(0, properties.requestIntervalMs());
        this.maxRetries = Math.max(1, properties.maxRetries());
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                // 行情接口不支持 HTTP/2，强制 1.1 避免偶发协商问题
                .version(HttpClient.Version.HTTP_1_1)
                // 东财会按出口 IP 把请求 302 到"就近节点"（Mac 出口实测踩到过）。
                // JDK HttpClient 默认不跟随重定向，不设这一项行情接口会直接失败。
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .build();
    }

    // ------------------------------------------------------------------
    // 行情
    // ------------------------------------------------------------------

    /**
     * 拉全市场行情（分批翻页）。
     *
     * <p>11:30 之后调用，返回的「最新价」就是上午收盘价 —— 设计要求用这个价算股息率，
     * 因为你要中午看完、下午开盘就能操作。
     *
     * @return 全部 A 股行情快照（停牌股 close 可能为空，由调用方过滤）
     * @throws AstockDataException 任意一页拉取失败
     */
    public List<QuoteSnapshot> fetchQuotes() {
        // 行情是整轮任务的地基：某一页失败会让整轮报废（2026-12-11 实测：东财三个入口同时挂了 7 分钟，
        // 当天 A股任务直接中止、邮件没发出去）。这里做"整轮重试"，每轮内部已经有分页级的重试与入口切换。
        RuntimeException last = null;
        for (int attempt = 1; attempt <= QUOTE_FETCH_ATTEMPTS; attempt++) {
            try {
                return fetchQuotesOnce();
            } catch (RuntimeException e) {
                last = e;
                log.warn("行情拉取第 {}/{} 次失败：{}", attempt, QUOTE_FETCH_ATTEMPTS, e.getMessage());
                if (attempt < QUOTE_FETCH_ATTEMPTS) {
                    sleepQuietly(QUOTE_RETRY_SLEEP_SECONDS * 1000L);
                }
            }
        }
        throw last;
    }

    /**
     * 拉一轮全市场行情（不含整体重试）。
     *
     * @return 全部行情快照
     * @throws AstockDataException 某一页重试后仍失败
     */
    private List<QuoteSnapshot> fetchQuotesOnce() {
        List<QuoteSnapshot> all = new ArrayList<>();
        int total = -1;
        for (int page = 1; page <= 200; page++) {
            String path = "/api/qt/clist/get"
                    + "?pn=" + page
                    + "&pz=" + QUOTE_PAGE_SIZE
                    + "&po=0&np=1&fltt=2&invt=2&fid=f12"
                    + "&fs=" + MARKET_FILTER
                    + "&fields=f2,f5,f6,f12,f14,f20,f26";
            JsonNode root = getQuoteJson(path);
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                break;
            }
            if (total < 0) {
                total = data.path("total").asInt(0);
            }
            JsonNode diff = data.path("diff");
            if (!diff.isArray() || diff.isEmpty()) {
                break;
            }
            for (JsonNode row : diff) {
                QuoteSnapshot snapshot = toQuote(row);
                if (snapshot != null) {
                    all.add(snapshot);
                }
            }
            if (all.size() >= total || diff.size() < QUOTE_PAGE_SIZE) {
                break;
            }
        }
        if (total >= 0 && all.size() < total) {
            log.warn("行情分页只取到 {} / {} 只，可能被限流或接口分页变化", all.size(), total);
        }
        return all;
    }

    // ------------------------------------------------------------------
    // 分红
    // ------------------------------------------------------------------

    /**
     * 拉某个会计年度的全市场分红方案（按报告期区间过滤，不是逐只查）。
     *
     * <p>设计 9.1 要求「按公告日拉新增，不是逐只查」；这里按<b>报告期年度</b>批量取，
     * 顺带覆盖中期分红（REPORT_DATE = 06-30 / 09-30 的记录），一次几十页搞定。
     *
     * @param reportYear 会计年度，如 2025
     * @return 该年度的分红方案列表
     * @throws AstockDataException 拉取失败
     */
    public List<DividendPlan> fetchDividendPlans(int reportYear) {
        String filter = "(REPORT_DATE>='" + reportYear + "-01-01')(REPORT_DATE<='" + reportYear + "-12-31')";
        List<DividendPlan> all = new ArrayList<>();
        int pages = 1;
        for (int page = 1; page <= pages; page++) {
            String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                    + "?reportName=RPT_SHAREBONUS_DET&columns=ALL"
                    + "&pageNumber=" + page + "&pageSize=" + DIVIDEND_PAGE_SIZE
                    + "&sortColumns=REPORT_DATE&sortTypes=-1"
                    + "&filter=" + encode(filter);
            JsonNode root = getJson(url);
            JsonNode result = root.path("result");
            if (result.isMissingNode() || result.isNull()) {
                break;
            }
            pages = Math.max(pages, result.path("pages").asInt(1));
            JsonNode data = result.path("data");
            if (!data.isArray()) {
                break;
            }
            for (JsonNode row : data) {
                DividendPlan plan = toDividend(row);
                if (plan != null) {
                    all.add(plan);
                }
            }
            if (data.isEmpty()) {
                break;
            }
        }
        return all;
    }

    // ------------------------------------------------------------------
    // 财务
    // ------------------------------------------------------------------

    /**
     * 拉一只股票的主要指标（合并两个窗口）。
     *
     * <p><b>为什么是两个窗口</b>：F10 这个接口虽然返回 {@code pages}，但 page/pageNumber/pageSize
     * 参数一律**无效**（实测：传什么都没变），每种 {@code type} 只给一页 9 行：
     * <ul>
     *   <li>{@code type=0}：按报告期，最近 9 个季度（覆盖最新一期与"连续 2 期"判断）；</li>
     *   <li>{@code type=1}：按年度，最近 9 个年报（B1 要 5 年、D1/D4 要 3 年）。</li>
     * </ul>
     * 2026-12-01 部署踩过：只取 type=0 时，年报最多 2 期，B1 永远报"年报不足 5 期"，
     * 结果全市场一只都进不了池。所以必须两个窗口都拉，再按报告期去重。
     *
     * @param stockCode 6 位代码
     * @return 指标行（按报告期倒序）
     * @throws AstockDataException 拉取失败或返回体异常
     */
    public List<IndicatorRow> fetchIndicators(String stockCode) {
        List<IndicatorRow> rows = new ArrayList<>();
        rows.addAll(fetchIndicators(stockCode, 0));
        rows.addAll(fetchIndicators(stockCode, 1));
        // 同一报告期只留一条（type=0 与 type=1 在年报上会重叠）
        java.util.Map<LocalDate, IndicatorRow> byPeriod = new java.util.LinkedHashMap<>();
        rows.stream()
                .sorted(java.util.Comparator.comparing(IndicatorRow::reportPeriod).reversed())
                .forEach(row -> byPeriod.putIfAbsent(row.reportPeriod(), row));
        return new ArrayList<>(byPeriod.values());
    }

    /**
     * 拉某一个窗口的主要指标。
     *
     * @param stockCode 6 位代码
     * @param type      0 = 按报告期（近 9 个季度），1 = 按年度（近 9 个年报）
     * @return 指标行
     */
    private List<IndicatorRow> fetchIndicators(String stockCode, int type) {
        String url = "https://emweb.securities.eastmoney.com/PC_HSF10/NewFinanceAnalysis/ZYZBAjaxNew"
                + "?type=" + type + "&code=" + toSecuCode(stockCode);
        JsonNode root = getJson(url);
        JsonNode data = root.path("data");
        List<IndicatorRow> rows = new ArrayList<>();
        if (!data.isArray()) {
            return rows;
        }
        for (JsonNode row : data) {
            LocalDate period = readDatetimeDate(row, "REPORT_DATE");
            if (period == null) {
                continue;
            }
            rows.add(new IndicatorRow(
                    period,
                    text(row, "REPORT_TYPE"),
                    readDatetimeDate(row, "NOTICE_DATE"),
                    dec(row, "TOTALOPERATEREVE"),
                    dec(row, "TOTALOPERATEREVETZ"),
                    dec(row, "PARENTNETPROFIT"),
                    dec(row, "PARENTNETPROFITTZ"),
                    dec(row, "KCFJCXSYJLR"),
                    dec(row, "XSMLL"),
                    dec(row, "ROEJQ"),
                    dec(row, "NCO_NETPROFIT"),
                    dec(row, "ZCFZL"),
                    dec(row, "PER_EBIT")));
        }
        return rows;
    }

    /**
     * 拉一只股票的资产负债表（全部报告期）。
     *
     * @param stockCode 6 位代码
     * @return 资产负债要点
     * @throws AstockDataException 拉取失败
     */
    public List<BalanceRow> fetchBalanceSheets(String stockCode) {
        List<BalanceRow> rows = new ArrayList<>();
        String filter = "(SECUCODE=\"" + secuCodeWithMarket(stockCode) + "\")";
        String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                + "?reportName=RPT_F10_FINANCE_GBALANCE&columns=ALL"
                + "&pageNumber=1&pageSize=200&sortColumns=REPORT_DATE&sortTypes=-1"
                + "&filter=" + encode(filter);
        JsonNode root = getJson(url);
        JsonNode data = root.path("result").path("data");
        if (!data.isArray()) {
            return rows;
        }
        for (JsonNode row : data) {
            LocalDate period = readDatetimeDate(row, "REPORT_DATE");
            if (period == null) {
                continue;
            }
            rows.add(new BalanceRow(
                    period,
                    dec(row, "MONETARYFUNDS"),
                    dec(row, "ACCOUNTS_RECE"),
                    dec(row, "ACCOUNTS_RECE_YOY"),
                    dec(row, "INVENTORY"),
                    dec(row, "INVENTORY_YOY"),
                    dec(row, "GOODWILL"),
                    dec(row, "TOTAL_ASSETS"),
                    dec(row, "TOTAL_LIABILITIES"),
                    dec(row, "TOTAL_PARENT_EQUITY"),
                    dec(row, "SHARE_CAPITAL"),
                    dec(row, "UNASSIGN_RPOFIT"),
                    interestBearingDebt(row),
                    text(row, "OPINION_TYPE")));
        }
        return rows;
    }

    /**
     * 拉一只股票的现金流量表（全部报告期）。
     *
     * @param stockCode 6 位代码
     * @return 现金流要点
     * @throws AstockDataException 拉取失败
     */
    public List<CashflowRow> fetchCashflows(String stockCode) {
        List<CashflowRow> rows = new ArrayList<>();
        String filter = "(SECURITY_CODE=\"" + stockCode + "\")";
        String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                + "?reportName=RPT_DMSK_FN_CASHFLOW&columns=ALL"
                + "&pageNumber=1&pageSize=200&sortColumns=REPORT_DATE&sortTypes=-1"
                + "&filter=" + encode(filter);
        JsonNode root = getJson(url);
        JsonNode data = root.path("result").path("data");
        if (!data.isArray()) {
            return rows;
        }
        for (JsonNode row : data) {
            LocalDate period = readDatetimeDate(row, "REPORT_DATE");
            if (period == null) {
                continue;
            }
            rows.add(new CashflowRow(period, dec(row, "NETCASH_OPERATE"), dec(row, "CONSTRUCT_LONG_ASSET")));
        }
        return rows;
    }

    /**
     * 批量拉全市场的「股票代码 → 行业名」映射（业绩报表接口，约 12 页请求）。
     *
     * <p>为什么要按行业分档：资产负债率一把尺子量不了所有行业 —— 银行天生 90%+、
     * 地产建筑 80% 属常态、消费制造 50% 才合理。每天批量拉一次，比逐只查省得多。
     *
     * @param reportDate 取哪个报告期的行业数据（如 2026-09-30）
     * @return 股票代码 → 东财行业名（如 银行Ⅱ / 化学制品）；接口没数据返回空 Map
     * @throws AstockDataException 拉取失败
     */
    public Map<String, String> fetchIndustries(LocalDate reportDate) {
        Map<String, String> result = new LinkedHashMap<>();
        int pages = 1;
        for (int page = 1; page <= pages && page <= 60; page++) {
            String filter = "(REPORTDATE='" + reportDate + "')";
            String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                    + "?reportName=RPT_LICO_FN_CPD&columns=SECURITY_CODE,PUBLISHNAME"
                    + "&pageNumber=" + page + "&pageSize=500"
                    + "&sortColumns=SECURITY_CODE&sortTypes=1"
                    + "&filter=" + encode(filter);
            JsonNode root = getJson(url);
            JsonNode res = root.path("result");
            if (res.isMissingNode() || res.isNull()) {
                break;
            }
            pages = Math.max(pages, res.path("pages").asInt(1));
            JsonNode data = res.path("data");
            if (!data.isArray()) {
                break;
            }
            for (JsonNode row : data) {
                String code = row.path("SECURITY_CODE").asText("");
                String industry = row.path("PUBLISHNAME").asText("");
                if (!code.isEmpty() && !industry.isEmpty()) {
                    result.put(code, industry);
                }
            }
        }
        return result;
    }

    /**
     * 轻量探测：这只股票<b>最新一期的报告期</b>是什么（业绩报表接口，单只约 2KB）。
     *
     * <p><b>为什么需要它</b>：财报可能提前披露。如果只在"法定截止日"才去查，
     * 一家 10 月初就出了三季报的公司，要等到 10 月底才会被纳入判定，中间两三周的好买点就错过了。
     * 每天对观察池跑一次这个探测（2KB/只），发现报告期变新了才去拉 4 个详情接口。
     *
     * @param stockCode 6 位代码
     * @return 最新报告期与公告日；接口没数据时返回 null
     * @throws AstockDataException 拉取失败
     */
    public LatestReport fetchLatestReport(String stockCode) {
        String filter = "(SECURITY_CODE=\"" + stockCode + "\")";
        String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                + "?reportName=RPT_LICO_FN_CPD&columns=SECURITY_CODE,REPORTDATE,NOTICE_DATE"
                + "&pageNumber=1&pageSize=1&sortColumns=REPORTDATE&sortTypes=-1"
                + "&filter=" + encode(filter);
        JsonNode root = getJson(url);
        JsonNode data = root.path("result").path("data");
        if (!data.isArray() || data.isEmpty()) {
            return null;
        }
        JsonNode row = data.get(0);
        LocalDate period = readDatetimeDate(row, "REPORTDATE");
        if (period == null) {
            return null;
        }
        return new LatestReport(period, readDatetimeDate(row, "NOTICE_DATE"));
    }

    /**
     * 最新报告期的探测结果。
     *
     * @param reportPeriod 最新报告期（如 2026-09-30）
     * @param noticeDate   该报告期的公告日（可能为空）
     */
    public record LatestReport(LocalDate reportPeriod, LocalDate noticeDate) {
    }

    /**
     * 拉一只股票的利润表要点（全部报告期，实测回溯到 2014 年、约 47 期）。
     *
     * <p><b>与 fetchIndicators 的分工</b>：主要指标接口只给 9 期（且无法翻页），
     * 够做"最新一期"，不够做"同报告期 4 年同比"；这里补的是<b>深度</b>。
     * 两边都有的报告期以指标接口为准（它有毛利率、ROE 等比率），
     * 这里只负责补指标接口覆盖不到的老报告期。
     *
     * @param stockCode 6 位代码
     * @return 利润表要点（报告期倒序）
     * @throws AstockDataException 拉取失败
     */
    public List<IncomeRow> fetchIncomeStatements(String stockCode) {
        List<IncomeRow> rows = new ArrayList<>();
        String filter = "(SECURITY_CODE=\"" + stockCode + "\")";
        String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                + "?reportName=RPT_DMSK_FN_INCOME&columns=ALL"
                + "&pageNumber=1&pageSize=200&sortColumns=REPORT_DATE&sortTypes=-1"
                + "&filter=" + encode(filter);
        JsonNode root = getJson(url);
        JsonNode data = root.path("result").path("data");
        if (!data.isArray()) {
            return rows;
        }
        for (JsonNode row : data) {
            LocalDate period = readDatetimeDate(row, "REPORT_DATE");
            if (period == null) {
                continue;
            }
            rows.add(new IncomeRow(period,
                    dec(row, "TOTAL_OPERATE_INCOME"),
                    dec(row, "PARENT_NETPROFIT"),
                    dec(row, "DEDUCT_PARENT_NETPROFIT"),
                    readDatetimeDate(row, "NOTICE_DATE")));
        }
        return rows;
    }

    // ------------------------------------------------------------------
    // 交易日
    // ------------------------------------------------------------------

    /**
     * 取上证指数最近一根日线的日期，用来判断"今天是不是交易日"。
     *
     * <p>为什么不用工作日判断：节假日（春节、国庆）调休很复杂，硬编码日历迟早过期。
     * 指数有当天日线 = 今天开过市，这是最省事也最准的判据。
     *
     * @return 最近交易日；取不到返回 null
     */
    public LocalDate fetchLatestIndexTradeDate() {
        String url = "https://push2his.eastmoney.com/api/qt/stock/kline/get"
                + "?secid=" + SH_INDEX_SECID + "&klt=101&fqt=0&lmt=1&end=20500101"
                + "&fields1=f1,f2,f3&fields2=f51,f53";
        JsonNode root = getJson(url);
        JsonNode klines = root.path("data").path("klines");
        if (!klines.isArray() || klines.isEmpty()) {
            return null;
        }
        String last = klines.get(klines.size() - 1).asText("");
        int comma = last.indexOf(',');
        String dateText = comma > 0 ? last.substring(0, comma) : last;
        try {
            return LocalDate.parse(dateText);
        } catch (RuntimeException e) {
            log.warn("解析指数日线日期失败：{}", last);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 内部：HTTP
    // ------------------------------------------------------------------

    /**
     * 请求行情接口，失败时自动换入口（见 {@link #QUOTE_ENTRY_POINTS}）。
     *
     * <p>记住上次成功的入口，正常情况只走一个；只有它挂了才会逐个试其它入口。
     * 任何一个入口成功就直接返回，避免"一页失败整轮重来"。
     *
     * @param pathAndQuery 路径 + 查询串（以 / 开头）
     * @return 解析好的 JSON
     * @throws AstockDataException 所有入口都失败
     */
    private JsonNode getQuoteJson(String pathAndQuery) {
        List<String> candidates = new ArrayList<>();
        if (quoteEntryPoint != null) {
            candidates.add(quoteEntryPoint);
        }
        for (String entry : QUOTE_ENTRY_POINTS) {
            if (!candidates.contains(entry)) {
                candidates.add(entry);
            }
        }
        AstockDataException last = null;
        for (String entry : candidates) {
            try {
                JsonNode node = getJson(entry + pathAndQuery);
                if (!entry.equals(quoteEntryPoint)) {
                    log.info("行情入口切换为 {}（其余入口不可用）", entry);
                    quoteEntryPoint = entry;
                }
                return node;
            } catch (AstockDataException e) {
                last = e;
            }
        }
        throw last == null ? new AstockDataException("行情接口无可用入口") : last;
    }

    /** 发送 GET 并解析 JSON，带节流与退避重试。 */
    private JsonNode getJson(String url) {
        URI uri = URI.create(url);
        AstockDataException last = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                throttle();
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", "Mozilla/5.0 (compatible; quantification-astock/1.0)")
                        .header("Referer", "https://quote.eastmoney.com/")
                        .GET()
                        .build();
                HttpResponse<byte[]> response =
                        http.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() >= 300 && response.statusCode() < 400) {
                    // 正常情况下 followRedirects 已经处理了；还走到这里说明是"绕圈"或缺少必要 Cookie，
                    // 把 Location 打出来，免得只看到一个干巴巴的 302。
                    String location = response.headers().firstValue("Location").orElse("?");
                    throw new AstockDataException("HTTP " + response.statusCode() + "（重定向到 " + location
                            + "）：" + shortUrl(url));
                }
                if (response.statusCode() != 200) {
                    throw new AstockDataException("HTTP " + response.statusCode() + "：" + shortUrl(url));
                }
                String body = decodeBody(response);
                if (body == null || body.isBlank()) {
                    throw new AstockDataException("空响应：" + shortUrl(url));
                }
                try {
                    JsonNode node = mapper.readTree(body);
                    if (node == null) {
                        throw new AstockDataException("响应不是合法 JSON：" + shortUrl(url));
                    }
                    return node;
                } catch (RuntimeException e) {
                    // Jackson 3 的 JacksonException 是非受检异常，统一收成 AstockDataException
                    throw new AstockDataException("解析 JSON 失败：" + e.getMessage(), e);
                }
            } catch (AstockDataException e) {
                last = e;
            } catch (IOException e) {
                last = new AstockDataException("网络异常：" + e.getMessage() + "（" + shortUrl(url) + "）", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AstockDataException("采集线程被中断", e);
            }
            if (attempt < maxRetries) {
                sleepQuietly(300L * attempt);
            }
        }
        throw last == null ? new AstockDataException("未知失败：" + shortUrl(url)) : last;
    }

    /**
     * 解码响应体：东财某些接口会返回 gzip 压缩（字段多的银行股更常见）。
     *
     * <p>JDK HttpClient 不会自动解压；把压缩字节当 UTF-8 文本交给 JSON 解析器会报
     * {@code Illegal character ((CTRL-CHAR, code 31))} —— 0x1f 正是 gzip 魔数的首字节。
     * 2026-12-01 实测：招商银行（600036）的财务指标接口就踩了这个坑。
     *
     * @param response HTTP 响应（字节体）
     * @return UTF-8 文本
     * @throws IOException 解压失败
     */
    private static String decodeBody(HttpResponse<byte[]> response) throws IOException {
        byte[] bytes = response.body();
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        String encoding = response.headers().firstValue("Content-Encoding").orElse("");
        boolean gzip = encoding.toLowerCase().contains("gzip")
                || (bytes.length > 2 && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B);
        if (!gzip) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 节流：保证两次请求之间至少 requestIntervalMs 毫秒。 */
    private synchronized void throttle() {        long wait = lastRequestAt + requestIntervalMs - System.currentTimeMillis();
        if (wait > 0) {
            sleepQuietly(wait);
        }
        lastRequestAt = System.currentTimeMillis();
    }

    /** 睡眠（中断时恢复中断位并抛出）。 */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 截断 URL 只保留接口名，避免日志里出现超长查询串。 */
    private static String shortUrl(String url) {
        int q = url.indexOf('?');
        return q > 0 ? url.substring(0, q) : url;
    }

    /** URL 编码（filter 参数里有引号、等号、括号）。 */
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // 内部：解析
    // ------------------------------------------------------------------

    /** 行情行 → DTO；代码或价格缺失时返回 null。 */
    private static QuoteSnapshot toQuote(JsonNode row) {
        String code = text(row, "f12");
        if (code == null || code.isBlank()) {
            return null;
        }
        return new QuoteSnapshot(code, text(row, "f14"), dec(row, "f2"), dec(row, "f5"), dec(row, "f6"),
                dec(row, "f20"), readCompactDate(row, "f26"));
    }

    /** 分红行 → DTO；报告期缺失时返回 null。 */
    private static DividendPlan toDividend(JsonNode row) {
        String code = text(row, "SECURITY_CODE");
        LocalDate period = readDatetimeDate(row, "REPORT_DATE");
        if (code == null || period == null) {
            return null;
        }
        return new DividendPlan(
                code,
                text(row, "SECURITY_NAME_ABBR"),
                period,
                dec(row, "PRETAX_BONUS_RMB"),
                nz(dec(row, "BONUS_RATIO")).add(nz(dec(row, "IT_RATIO"))),
                dec(row, "BASIC_EPS"),
                text(row, "ASSIGN_PROGRESS"),
                readDatetimeDate(row, "PLAN_NOTICE_DATE"),
                readDatetimeDate(row, "EX_DIVIDEND_DATE"),
                readDatetimeDate(row, "PAY_CASH_DATE"));
    }

    /**
     * 有息负债 = 短期借款 + 长期借款 + 应付债券 + 一年内到期非流动负债
     * + 短期应付债券 + 短期融资券 + 租赁负债。
     *
     * <p>口径说明：这些都是要付利息的刚性负债；应付账款、合同负债不算（无息）。
     *
     * <p><b>null 当 0</b>：东财对"没有这一项"的科目返回 null（不是 0）。凌霄这类
     * 一分钱借款都没有的公司，7 个科目全是 null —— 如果当成"数据缺失"，
     * 所有无负债的优质公司都会被 C1/C2 误杀。所以这里一律按 0 累加。
     */
    private static BigDecimal interestBearingDebt(JsonNode row) {
        BigDecimal sum = BigDecimal.ZERO;
        for (String field : new String[]{"SHORT_LOAN", "LONG_LOAN", "BOND_PAYABLE", "NONCURRENT_LIAB_1YEAR",
                "SHORT_BOND_PAYABLE", "SHORT_FIN_PAYABLE", "LEASE_LIAB"}) {
            sum = sum.add(nz(dec(row, field)));
        }
        return sum;
    }

    /** 取小数；"-"、空、非数字都返回 null（停牌股的价格就是 "-"）。 */
    private static BigDecimal dec(JsonNode row, String field) {
        JsonNode node = row.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        String value = node.asText("").trim();
        if (value.isEmpty() || "-".equals(value) || "--".equals(value)) {
            return null;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 取文本；空返回 null。 */
    private static String text(JsonNode row, String field) {
        JsonNode node = row.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        String value = node.asText("").trim();
        return value.isEmpty() ? null : value;
    }

    /** 读 "yyyy-MM-dd HH:mm:ss" 形式的日期。 */
    private static LocalDate readDatetimeDate(JsonNode row, String field) {
        String value = text(row, field);
        if (value == null || value.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(value.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 读 "yyyyMMdd" 形式的日期（f26 上市日期）。 */
    private static LocalDate readCompactDate(JsonNode row, String field) {
        String value = text(row, field);
        if (value == null || value.length() < 8) {
            return null;
        }
        try {
            return LocalDate.parse(value.substring(0, 8), COMPACT_DATE_FMT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** null 安全。 */
    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 6 位代码 → 东财 F10 接口的 code 参数（如 002884 → SZ002884）。
     *
     * <p>规则：6 开头是沪市（含 688 科创板），其余（0/3）是深市。
     */
    private static String toSecuCode(String stockCode) {
        return (stockCode.startsWith("6") ? "SH" : "SZ") + stockCode;
    }

    /**
     * 6 位代码 → 东财 SECUCODE（如 002884 → 002884.SZ、600036 → 600036.SH）。
     *
     * <p>datacenter 系列接口（资产负债表等）用它做过滤条件，格式与 F10 系列不同，别混用。
     */
    private static String secuCodeWithMarket(String stockCode) {
        return stockCode + (stockCode.startsWith("6") ? ".SH" : ".SZ");
    }
}
