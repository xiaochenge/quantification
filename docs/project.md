# 项目总览（业务目标 · 架构 · 模块进度）

> **这份文档回答"这个项目是什么、现在长什么样、做到哪了"。**
> 策略与执行的具体口径见 [`strategy.md`](strategy.md)；表结构见 [`database-tables.md`](database-tables.md)；
> 运行部署见 [`operations.md`](operations.md)；待办见 [`roadmap.md`](roadmap.md)。
>
> 最后核对：2026-12-17（A股模块与测试/迁移计数；其余沿用 2026-11-29，对应旧 HEAD `f4ca3a0`）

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
| 2 | data-model 数据模型 | ✅ | Flyway `V1`~`V14`，25 张业务表 |
| 3 | funding-analysis 费率分析 | ✅ | 10 天窗口净年化 + 恢复轮数过滤 + 篮子过滤 |
| 4 | strategy 策略与调仓 | ✅ | 建仓门槛 + 换仓滞回 + 最短持有期 + 成交额加权 + 单币上限 |
| 5 | execution 交易执行 | ✅ | 盘口定量 + FOK 两腿 + 成交反查 + 补单/回退 |
| 6 | risk 风控 | ⚠️ 部分 | 回撤熔断 / 保证金率预警 / 熔断分级 / 邮件告警已做；**5 秒持仓轮询、标记价偏离未做** |
| 7 | reconciliation 对账与恢复 | ⚠️ 部分 | 启动接管 + 孤儿仓位平仓 + **单边敞口体检**已做；跨重启的"策略仓位"依赖模块 8 |
| 8 | pnl 盈亏核算 | ⚠️ 最小版 | `/api/admin/pnl` 有损耗分解；按组结算 / 滚动 7-30-90 天 / 归因 / 基准未做 |
| 9 | simulation 模拟交易 | ✅ | 自建 mock 长期运行中；**官方模拟盘（DEMO）已弃用** |
| 10 | admin 管理后台 | ✅ | 免登录只读，7 个页面 + 机器监控 |
| 11 | **astock A股投资池** | ✅ **一期已实现** | 见第 9 节；与交易系统完全隔离 |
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
| `astock` | A股投资池（一期已实现，与交易系统零耦合） |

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
| 结构迁移 | **Flyway 12.4.0**（`V1`~`V14`） |
| JSON | Jackson 3（`tools.jackson`，注解仍是 `com.fasterxml.jackson.annotation`） |
| 前端 | Vue 3 + Element Plus + ECharts，**CDN 引入、免构建**（无 node 依赖），静态托管 |
| 交易所接入 | **自建轻量客户端**（不引官方 SDK：未发布到 Maven，且是 Java 8 老依赖，JDK 24 编不过） |
| 测试 | JUnit 5，当前 **123 个单测** / 16 个测试类 |
| 主机监控 | JDK `OperatingSystemMXBean`（CPU/内存）+ `File` 容量（磁盘）+ `sysctl vm.swapusage`（macOS 交换区） |

## 8. 部署形态

| 环境 | 形态 |
| --- | --- |
| 开发 | `./mvnw spring-boot:run`；前端直接改静态页 |
| 生产 | 前端构建为静态资源由 Spring Boot 托管，`--spring.profiles.active=prod` |
| profile | `local`（测试库）/ `prod`（生产库） |
| 托管 | macOS launchd：开机自启 + 崩溃自愈 + 日志落 `logs/`；另有防休眠 |

不写死本机路径；服务器落地后再定 launchd / Docker。详见 [`operations.md`](operations.md)。

## 9. 模块 11：A股投资池筛选（一期已实现）

> **详细设计见 [`astock-design.md`](astock-design.md)。** 本节只留结论与落位，不重复细节。

### 9.1 定位

**只做两件事**：

1. 用**财务数据**判断某只 A 股能否进入投资池（财务准入 + 股息率 ≥ 5%）；
2. **每天定时**拉取股价与财务数据，把池子的**入池 / 出池**变化推送到邮件；点「已接收」只暂停 N 天（默认 7），
   真正不再推要靠「持仓」入口（持仓期间静默，移出后重新推）。

**明确不做**：下单（手机手工操作）、仓位与资金分配、公司质地判断（由另一个独立 agent 负责）、
除 C3 按行业分档之外的行业排序/配额、除股息率外的估值判断。

> **输出语义是「财务准入通过 / 不通过 + 原因」，不是「可以买」**——本模块只负责"排除"，
> 另一个 agent 负责"确认"。

### 9.2 关键结论

- 入池 = 财务准入通过 **且** 股息率（DPS ÷ 11:30 收盘价）≥ **5%**；池子随股价每天进出。
- 每交易日 **12:00** 计算并推送（中午看、下午可操作）。
- 推送状态机：任一状态（入池/出池）**未确认就每天推**；「已接收」= 暂停 N 天（可手填，默认 7；0=次日再推），
  确认只对"当前这一次状态"有效，状态一变重新每天推；**「持仓」是唯一永久静默入口**，移出持仓后事件重置为未确认。
- 出池必须区分原因：**价格因素**（涨了不划算了）／**分红变化**（下调，最严重）／
  **财务因素**（公司变坏了，红灯）。
- 财务准入规则（分红/现金流/负债/趋势四组）以**凌霄泵业 002884** 标定，见设计文档第 4、5 章。

### 9.3 技术落位

- 新包 `com.quantification.astock`，独立 HTTP 客户端，**不注入** `ExchangeGateway` / `RiskService`。
- 独立调度任务；异常只记日志 + 自己的邮件主题（前缀 `[A股]`），**绝不调用 `riskService.halt()`**。
- 第三方数据源不可用时**只降级为跳过**，不影响主程序与交易链路。
- 表：`astock_dividend`、`astock_financial`、`astock_quote`、`astock_pool_event`、`astock_push_log`、
  `astock_industry`（V12 行业映射）、`astock_holding`（V13 持仓），共 7 张（`V10`~`V14`；见
  [`database-tables.md`](database-tables.md) 第 9 节）。
- **本模块首个写操作**：后台「已接收」暂停天数（`POST /api/admin/astock/ack`）与持仓增删（`POST/DELETE /api/admin/astock/holding`）。
- 运维接口：`POST /api/admin/astock/run[?force=true&mail=true]`（手工跑一轮 / 当天补数据不重发信 / 强制重发）、
  `GET /api/admin/astock/admission?code=`（**为什么没进池**：A~E 每条规则明细）。
- 后台已按业务拆成三个菜单组：**资金费率套利** / **A股投资池**（投资池与确认〔待处理 / 当前在池 / 持仓 / 全部事件〕、全市场扫描、推送记录）/ **系统**（两模块共用）。
- 部署：开发机（当前为 macOS）改码 → mac-mini 拉取/打包/重启。流程见 [`operations.md`](operations.md) 第 8 节。

包结构（`src/main/java/com/quantification/astock/`）：

| 子包 | 内容 |
| --- | --- |
| `client` | `AstockEastMoneyClient`：东财 6 个接口 + 节流 + 重试 + 入口降级 + gzip + 交易日判定 |
| `entity` / `mapper` | 7 张表对应的实体与 MyBatis Mapper |
| `rule` | `AstockRuleEngine`（A~E 规则）、`AstockDividendMath`（DPS 口径）、`AstockAdmission` |
| `service` | 分红/行情/财务采集与落库、`AstockPoolService`（状态机）、`AstockPushService`（邮件）、`AstockMailSender`、`AstockAdmissionService`（诊断） |
| `job` | `AstockDailyJob`：每交易日 12:00 的完整流水线（跑在专用单线程里） |
| `web` | `AstockController`：后台读取 + 「已接收」+ 手工跑 + 诊断 |

### 9.4 一期已知限制（写进文档，别当成 bug）

| 限制 | 影响 | 后续 |
| --- | --- | --- |
| **质押比例（E4）、立案/公开谴责（E5）没有免费数据源** | 规则引擎标「未核验」，不阻断结论；邮件里由人工核验 | 接公告类数据源后再补 |
| 特别分红/一次性分红**未剔除**（设计 10.1 第 2 条） | 极端情况下 DPS 被单年特别分红抬高；靠 A3（分红率≤95%）、A6（3 年波动≤30pct）兜底 | 需要更细的分红明细口径 |
| 银行/公用事业**不特判**（设计 10.2） | 银行可能被 B1（OCF/净利）误杀 | 实测分布后再定 |
| 每日请求数：稳态约 350 次（行情 53 + 分红约 70 + 观察池探测约 230）；**季报季会突发**（候选股补拉财务） | 东财限流风险 | 已有单轮上限 `astock.max-financial-fetch-per-run` 与 2 秒节流（2026-12-11 由 300ms 放慢）；实测稳态 15~29 分钟 |
| 除权期用"工作日 ≤3"近似交易日 | 节假日会多冻结一两天（偏保守，不会误报） | 需要精确时接入交易日历 |
| 没有池子变化的交易日**不发邮件** | 少收噪声邮件（设计 6.3 说"每交易日发一封"，这里刻意收敛） | 想每天收一封就把 `AstockDailyJob` 的跳过分支去掉 |
| **首轮冷启动约 85 分钟**（2026-12-01 实测：分红 2.5 + 行情 4.5 + 财务 78） | 只影响第一次跑/清缓存后 | 用分红规则预筛后再补财务，可压到几分钟 |
| 当前 launchd 服务跑 **`local` profile → `quantification_test` 库** | 数据在测试库，不是生产库 | 切 `prod` 改 plist，不改代码 |
| 首日只入池 1 只（600007 中国国贸 5.01%，2026-12-01 实测） | 当时规则偏严（银行 A3 40% 下限、公用事业负债率）；A3 下限已于 2026-12-11 删除，池子规模继续观察 | B1 银行口径仍待验证；2026-12-17 在池 3 只 |

### 9.5 隔离红线（与交易系统同级）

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
