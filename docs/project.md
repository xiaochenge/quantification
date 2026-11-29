# 项目总览（业务目标 · 架构 · 模块进度）

> **这份文档回答"这个项目是什么、现在长什么样、做到哪了"。**
> 策略与执行的具体口径见 [`strategy.md`](strategy.md)；表结构见 [`database-tables.md`](database-tables.md)；
> 运行部署见 [`operations.md`](operations.md)；待办见 [`roadmap.md`](roadmap.md)。
>
> 最后核对：2026-11-29（对应代码 HEAD `f4ca3a0`）

---

## 1. 一句话

在 **Bitget 单交易所**做**资金费率套现**：监控多个币的资金费率，对费率处于高位的币建立
**现货多 + 永续空**的 delta 中性仓位吃资金费，按费率变化动态轮换。

## 2. 业务目标与铁律

| 项 | 内容 |
| --- | --- |
| 收益目标 | **理想总体年化 8%**（弹性目标，非保底） |
| **铁律** | **宁可空仓，也不亏钱**。任何分支的最坏结果必须是"少赚"，不能是"亏" |
| 收益来源 | 做空永续**收取正资金费**；现货腿只用来对冲方向风险 |
| 验证门槛（上实盘前） | 连续 ≥3 个月、滚动年化（含成本）≥8%、最大回撤 ≤5%、无未解释对账差异 |
| 当前阶段 | **自建 mock 长期验证**（初始 3 万 USDT），尚未启用实盘 |

## 3. 边界（明确不做什么）

- **只在 Bitget 一家**做，账户类型为统一账户（UTA），走 `/api/v3`。
- **绝不使用杠杆放大收益**：现货全额 + 合约 1 倍，靠现货资产做保证金。
- **不做 K 线、不做定时行情轮询**（行情快照只在交易事件前后写）。
- 管理后台**只读、免登录**（本机访问，无公网入站），一期不支持后台改配置或下单。
- 策略参数改动走"改配置文件 + 重启"，不做热更新。

## 4. 模块全景与实现进度

| # | 模块 | 状态 | 说明 |
| --- | --- | --- | --- |
| 1 | exchange-gateway 交易所接入 | ✅ | 自建轻量客户端（公共 + 私有、签名、网络重试）+ `ExchangeGateway` 隔离层 |
| 2 | data-model 数据模型 | ✅ | Flyway `V1`~`V9`，18 张业务表 |
| 3 | funding-analysis 费率分析 | ✅ | 10 天窗口净年化 + 恢复轮数过滤 + 篮子过滤 |
| 4 | strategy 策略与调仓 | ✅ | 建仓门槛 + 换仓滞回 + 最短持有期 + 成交额加权 + 单币上限 |
| 5 | execution 交易执行 | ✅ | 盘口定量 + FOK 两腿 + 成交反查 + 补单/回退 |
| 6 | risk 风控 | ⚠️ 部分 | 回撤熔断 / 保证金率预警 / 熔断分级 / 邮件告警已做；**5 秒持仓轮询、标记价偏离未做** |
| 7 | reconciliation 对账与恢复 | ⚠️ 部分 | 启动接管 + 孤儿仓位平仓 + **单边敞口体检**已做；跨重启的"策略仓位"依赖模块 8 |
| 8 | pnl 盈亏核算 | ⚠️ 最小版 | `/api/admin/pnl` 有损耗分解；按组结算 / 滚动 7-30-90 天 / 归因 / 基准未做 |
| 9 | simulation 模拟交易 | ✅ | 自建 mock 长期运行中；**官方模拟盘（DEMO）已弃用** |
| 10 | admin 管理后台 | ✅ | 免登录只读，7 个页面 + 机器监控 |
| 11 | **astock A股情报监控** | 📋 **规划** | 见第 9 节；与交易系统完全隔离 |
| — | 运维：日志归档 | ✅ | 每周把 `logs/app*.log` 压缩归档，保留 90 天（见 `operations.md` 第 6 节） |

## 5. 系统架构

### 5.1 分层与数据流

单体应用，按包分层（单人维护，不拆多模块）：

```
Bitget ⇄ bitget(自建客户端) ⇄ exchange(网关) → strategy / risk → persistence(MySQL)
                                                              ↓
                                                    admin(只读 REST) → 静态 Vue 看板
```

**两条硬约束**：

1. **后台不直接连交易所**，只读数据库。
2. **所有交易所读写只经 `exchange` 层**，业务代码不 import 具体实现。

### 5.2 包结构（`com.quantification`）

| 包 | 职责 |
| --- | --- |
| `bitget` | 交易所底层客户端：`BitgetPublicClient`（行情/费率/盘口/折扣率/交易对规则，含模拟盘变体）、`BitgetPrivateClient`（账户/持仓/下单/撤单/查单/费率，含签名）、`HttpRetry`（只重试 IO 类异常）、`RestClientFactory`、`BitgetApiException` |
| `exchange` | **模式隔离层**：`ExchangeGateway`（接口）、`RealExchangeGateway`（实盘/官方模拟盘）、`MockExchangeGateway`（自建 mock）、`MatchEngine`（逐档撮合纯算法）、`TradeMode` |
| `service` | 业务层（采集 / 分析 / 决策 / 执行 / 风控 / 模拟账务 / 后台装配 / 告警） |
| `mapper` | MyBatis Mapper（注解 SQL） |
| `entity` | 与表一一对应的实体 |
| `admin` | 只读 REST 控制器 |
| `astock` | **规划中**：A股情报监控（与交易系统零耦合） |

### 5.3 已弃用：Bitget 官方模拟盘（DEMO）

实测结论（2026-09-23/24）：现货仅 25 个、合约 45 个（真实币交集只有 BTC/ETH/DOGE/SOL）；
部分现货报价是坏的（ETH 卖一偏离 20 倍）；**资金费到账金额与"费率 × 名义"差 2.7 倍**，口径不可信。
→ 官方模拟盘只能验证"程序链路"，**验证不了策略收益**，收益验证改由自建 mock 承担。
代码里 `RealExchangeGateway` 的 DEMO 分支仍保留，但不再使用。

## 6. 运行模式与"一键切换"铁律

### 6.1 三种模式 `TradeMode`

| 模式 | 含义 | 是否使用 |
| --- | --- | --- |
| `REAL` | 实盘，真钱真单；需 `strategy.allow-real-trading=true` 才真下单 | ❌ 未启用 |
| `DEMO` | Bitget 官方模拟盘（`bitget.paptrading=true` + demo 密钥） | ❌ 已弃用 |
| `MOCK` | **自建 mock**（`simulation.enabled=true`）：行情读真实接口，下单本地撮合 | ✅ **当前模式** |

### 6.2 铁律：mock 与实盘永远共用同一套下单逻辑

- `OrderExecutionService` / `TradingLoopService` **只依赖 `ExchangeGateway` 接口**，
  装配由 `simulation.enabled` 决定；**不允许出现 mock 专属分支**。
- mock 可以有"近似模型"当测试替身，但语义必须与实盘一致。
- **一键切换的定义**：只改 `simulation.enabled` + 密钥 + 安全闸，下单代码零改动即可走实盘，
  且订单/成交/对账/后台全部正常。
- ⚠️ **当前缺口**（切实盘的前置条件）：
  ① 实盘路径不写 `trade_order` / `trade_fill`；
  ② 实盘路径没有"反查订单 → 更新本地状态机"。
  详见 [`roadmap.md`](roadmap.md)。

### 6.3 两道安全闸（防误下真单）

1. `strategy.enabled=false` → 只评估、永不下单；
2. `strategy.allow-real-trading=false`（默认）→ 即使模式是 `REAL`，也只打日志不下单。

模式为 `MOCK` / `DEMO` 时不需要第二道闸（本来不动真钱）。

## 7. 技术栈（实际使用版本）

| 项 | 取值 |
| --- | --- |
| JDK | **24**（launchd 里用绝对路径） |
| 构建 | Maven 3.9.16，项目自带 `./mvnw` |
| 框架 | **Spring Boot 4.1.1**（web / flyway / mail / test） |
| 持久层 | **MyBatis 4.1.0**，注解 SQL，`map-underscore-to-camel-case` |
| 数据库 | **MySQL 8.4.11**，库 `quantification_test` / `quantification_prod` |
| 结构迁移 | **Flyway 12.4.0**（`V1`~`V9`） |
| JSON | Jackson 3（`tools.jackson`，注解仍是 `com.fasterxml.jackson.annotation`） |
| 前端 | Vue 3 + Element Plus + ECharts，**CDN 引入、免构建**（无 node 依赖），静态托管 |
| 交易所接入 | **自建轻量客户端**（不引官方 SDK：未发布到 Maven，且是 Java 8 老依赖，JDK 24 编不过） |
| 测试 | JUnit 5，当前 **47 个单测** / 7 个测试类 |
| 主机监控 | JDK `OperatingSystemMXBean`（CPU/内存）+ `File` 容量（磁盘）+ `sysctl vm.swapusage`（macOS 交换区） |

## 8. 部署形态

| 环境 | 形态 |
| --- | --- |
| 开发 | `./mvnw spring-boot:run`；前端直接改静态页 |
| 生产 | 前端构建为静态资源由 Spring Boot 托管，`--spring.profiles.active=prod` |
| profile | `local`（测试库）/ `prod`（生产库） |
| 托管 | macOS launchd：开机自启 + 崩溃自愈 + 日志落 `logs/`；另有防休眠 |

不写死本机路径；服务器落地后再定 launchd / Docker。详见 [`operations.md`](operations.md)。

## 9. 模块 11：A股情报监控（规划中，未实现）

### 9.1 定位

**只读情报 + 邮件通知**。与交易系统**完全隔离**：不下单、不碰交易资金、不影响策略运行。

### 9.2 功能范围（框架，细节待专项讨论后定稿）

1. **自选股行情监控**：交易时段定时采价（价格 / 涨跌幅 / 成交额 / 量比），命中关注条件则发邮件。
2. **财报监控**：定时检查自选股的新财报与公告；有新财报时抓取关键指标
   （营收、净利、同比增速、毛利率、ROE、经营现金流等）+ 摘要 + 原文链接，发邮件。
3. **财报沉淀（可选）**：财报关键指标落表，便于横向对比与后续筛选。

> 具体口径（监控哪些股、用什么阈值、财报看哪些指标、数据源选型）**尚未定稿**，
> 待与负责人专项讨论后补充到本节并另行出具实施设计。

### 9.3 技术落位

- 新包 `com.quantification.astock`，独立 HTTP 客户端，**不注入** `ExchangeGateway` / `RiskService`。
- 独立调度任务；异常只记日志 + 自己的邮件主题（前缀 `[A股]`），**绝不调用 `riskService.halt()`**。
- 第三方数据源不可用时**只降级为跳过**，不影响主程序与交易链路。
- 规划表：`astock_watchlist`、`astock_quote_snapshot`、`astock_report`（数据源确认后随 `V10` 建）。

### 9.4 隔离红线（与交易系统同级）

> A股模块的任何失败**不得**导致：策略熔断、下单被阻塞、定时任务线程池被占满、邮件告警被淹没。

## 10. 术语

| 术语 | 含义 |
| --- | --- |
| delta 中性 | 现货多头与永续空头数量对冲，价格涨跌互抵，只赚资金费 |
| 资金费 | 永续合约多空之间周期性支付的费用；做空方在正费率时收取 |
| 结算周期 | 各币不同（1/2/4/8 小时），**主力是 4 小时**，年化必须按各自周期折算 |
| 折扣率（haircut） | 现货充当保证金时的折算比例；太低则强平风险高 |
| 净年化 | 毛年化（纯资金费）− 年化换仓成本 |
| 孤儿仓位 | 币掉出监控篮子但仍有持仓，必须平掉，否则资金被锁死 |
| 篮子 | `watch_coin` 表里 `enabled=1` 的币，按成交额 + 折扣率自动同步 |
