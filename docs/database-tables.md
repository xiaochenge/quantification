# 数据表说明书（Table Dictionary）

> 本仓库**每张数据库表的作用说明书**，给人和 AI 一起查。
> **规则：每次改表结构（新建表、加/删/改字段、改唯一键、改注释），都必须同步更新本文档。**
>
> 最后核对：2026-12-17（对应 Flyway `V14`；A股模块共 7 张表）

## 0. 总览

当前共 **25 张业务表**（交易系统 18 张 + A股模块 7 张；另有 Flyway 自带的
`flyway_schema_history`，不算业务表）。
按性质分类：

| 类别 | 表 | 一句话作用 |
| --- | --- | --- |
| 元数据 | `instrument` | 每个交易对的规格字典（精度/最小量/乘数），下单前必查 |
| 元数据 | `watch_coin` | 监控篮子（哪些币可做，含折扣率、支持标记、退出滞回计数） |
| 费率 | `funding_rate_history` | 每个结算点的历史资金费率（策略的原材料）⭐ |
| 费率 | `funding_rate_current` | 每个币的最新实时费率 + 结算周期 + 下次结算时间 |
| 行情 | `ticker_snapshot` | 事件时的行情快照（最新价/买卖一/标记价/成交额） |
| 账户持仓 | `account_balance_snapshot` | 账户总权益快照（净值曲线来源） |
| 账户持仓 | `account_asset_snapshot` | 账户分币种资产快照 |
| 账户持仓 | `position_snapshot` | 合约持仓快照（交易所视角） |
| 事件 | `account_financial_record` | 账户资金流水（资金费真实到账的权威来源）⭐ |
| 事件 | `fee_rate` | 手续费率快照 |
| 交易 | `trade_order` | 订单账本 + 状态机（幂等靠 `client_oid`） |
| 交易 | `trade_fill` | 成交明细（成本与盈亏的原始依据） |
| 策略 | `funding_income` | 资金费逐笔入账（mock 自算 / real 流水核对） |
| 模拟 | `mock_account` | 自建 mock 的账户现金（单行表） |
| 模拟 | `mock_position` | 自建 mock 的持仓（重启恢复用） |
| 策略 | `strategy_position` | 一组"现货多 + 永续空"对冲组合（业务视角，**未写入**） |
| 运营 | `event_log` | 事件日志：熔断 / 邮件 / 下单失败 / 对账接管 |
| 监控 | `host_metric_snapshot` | 主机资源快照（CPU / 内存 / 磁盘 / 负载 / 交换区） |

**迁移脚本**：

| 版本 | 内容 |
| --- | --- |
| `V1` | 一期 10 张数据层表 |
| `V2` | 篮子种子数据 |
| `V3` | `watch_coin` 加 `discount_rate` |
| `V4` | `watch_coin` 加 `real_supported` / `demo_supported` |
| `V5` | `trade_order`、`trade_fill`、`funding_income`、`mock_account`、`mock_position`、`strategy_position` |
| `V6` | `event_log` |
| `V7` | `mock_position` 加 `spot_avg_price` |
| `V8` | `host_metric_snapshot` |
| `V9` | `watch_coin` 加 `below_threshold_days`（退出滞回用） |
| `V10` | A股 5 张表（分红 / 财务 / 行情 / 池子事件 / 推送记录） |
| `V11` | `astock_dividend` 唯一键改为 `(stock_code, report_period, plan_notice_date)` |
| `V12` | `astock_industry`（行业映射，C3 按行业分档的依据） |
| `V13` | `astock_holding`（持仓；持仓期间不推送，是唯一永久静默入口） |
| `V14` | `astock_pool_event` 加 `snooze_until`（「已接收」后暂停到哪一天） |

**通用约定**（详见 `AGENTS.md` 第 5 节）：时间用 `DATETIME`（Asia/Shanghai，不用毫秒时间戳）；
金额/数量用 `DECIMAL(38,18)`；`created_at` / `updated_at` 由数据库自动维护；每个字段都写 `COMMENT`。

---

## 1. 元数据表

### 1.1 `instrument` — 交易对规则

- **作用**：Bitget 上每个交易对的静态规格字典（现货、合约各一行）。下单量必须满足
  `min_order_qty`、是 `quantity_multiplier` 的整数倍、价格符合 `price_precision`，否则被拒单。
- **数据来源**：`/api/v3/market/instruments`（SPOT 和 USDT-FUTURES 各拉一次）。
- **谁写**：`InstrumentService`（启动 + 每小时同步，只同步篮子里的币）。
- **谁读**：`OrderExecutionService`（下单前校验）、`MockExchangeGateway`（模拟拒单规则）。
- **更新方式**：按 `(category, symbol)` 覆盖写（upsert）；**只增不删**
  （币掉出篮子后旧规则仍在，这是为了还能平掉旧仓位）。
- **唯一键**：`(category, symbol)`。
- **关键字段**：`category`、`symbol`、`base_coin`、`quote_coin`、`min_order_qty`、`max_order_qty`、
  `price_precision`、`quantity_precision`、`price_multiplier`、`quantity_multiplier`。

### 1.2 `watch_coin` — 监控篮子

- **作用**：我们"主动选出来要做"的币种清单。一个币对应现货 + 永续两个交易对（USDT 计价下符号相同）。
  `enabled` 是开关；`real_supported` / `demo_supported` 标记实盘/官方模拟盘能不能交易。
- **数据来源**：`WatchCoinService` 自动同步（启动 + 每天一次）。
- **谁写**：`WatchCoinService`（重建式：先全部置停用，再按准入规则重新启用）。
- **谁读**：`FundingRateService` / `InstrumentService`（决定采集哪些 symbol）、
  `StrategyService`（只在篮子里选标的）、`MockExchangeGateway`（取折扣率算有效权益）。
- **更新方式**：`upsert`（按 `base_coin`），配合 `disableAll()` 重建。
- **准入规则**：现货与永续都有 + 24h 成交额 ≥ `min-turnover`（2000 万）+ 折扣率 ≥ 0.8 +
  排除 RWA / Reality 股票代币。
- **退出规则（滞回）**：已启用的币，成交额 ≥ `exit-turnover`（1000 万）就继续留着；
  跌破退出线后进入宽限期，**连续 `exit-grace-days`（3）天**都低于退出线才真正踢出。
  计数器存在 `below_threshold_days`，任何一次回到退出线以上即清零。
  > 为什么：成交额日频抖动，单日跌破就踢出会让持仓被反复强平，每次进出都白交摩擦成本。
- **唯一键**：`base_coin`。
- **关键字段**：`base_coin`、`spot_symbol`、`futures_symbol`、`futures_category`、
  `discount_rate`、`real_supported`、`demo_supported`、`enabled`、`below_threshold_days`。

---

## 2. 资金费率表（策略的原材料）

### 2.1 `funding_rate_history` — 历史资金费率 ⭐

- **作用**：每个交易对在每个结算点的资金费率（结算周期因币而异），是一条时间序列。
  策略的"10 天窗口综合费率、正负累加"、恢复轮数过滤、mock 资金费结算，全基于它。
- **数据来源**：`/api/v3/market/history-fund-rate`（首次回补 90 天，之后增量）。
- **谁写**：`FundingRateService`（每 1 小时增量补采，"碰到已有即停"，不断档）。
- **谁读**：`FundingAnalysisService`（净年化、恢复轮数）、`MockExchangeGateway`（结算点）、
  `NegativeFundingMonitor`（负费率判断）、后台费率曲线。
- **更新方式**：只追加；**从不删除**（接口只给 90 天，但本地保留更早记录）。
- **唯一键**：`(symbol, funding_time)`（幂等去重）。
- **关键字段**：`symbol`、`funding_rate`（小数，如 0.0001 = 0.01%）、`funding_time`。

### 2.2 `funding_rate_current` — 实时资金费率快照

- **作用**：每个币"此刻"的费率 + **结算周期** + **下次结算时间** + 费率上下限。
  它是"每个币按什么节奏结算"的**唯一依据**（各币 1/2/4/8 小时不等，4h 为主流）。
- **数据来源**：`/api/v3/market/current-fund-rate`（每 10 分钟轮询）。
- **谁写**：`FundingRateService`。
- **谁读**：`FundingAnalysisService`（取结算周期折算年化）。
- **更新方式**：按 `symbol` 覆盖写，只保留最新一条。
- **唯一键**：`symbol`。
- **关键字段**：`funding_rate`、`funding_rate_interval`（小时）、`next_update_time`。

---

## 3. 行情与账户/持仓快照

### 3.1 `ticker_snapshot` — 行情快照

- **作用**：某交易对在某一刻的价格与流动性状态。用于估值、算基差/价差、事后精确算滑点。
- **数据来源**：`/api/v3/market/tickers`。设计为"只在事件时写"，当前**尚未接入写入**，表已建好备用。
- **谁读**：将来 `pnl`（估值）、`strategy`（基差）、后台。
- **更新方式**：追加。
- **关键字段**：`last_price`、`bid1_price`、`ask1_price`、`mark_price`、`index_price`、
  `turnover24h`、`source_time`。

### 3.2 `account_balance_snapshot` — 账户权益快照

- **作用**：账户整体权益（总权益、有效权益、维持保证金、保证金率、仓位价值）。**净值曲线就是它**。
- **数据来源**：实盘/官方模拟盘来自 `/api/v3/account/assets`（采集**尚未实现**）；
  **自建 mock 由 `SimulationService` 每小时写一条**（`source='mock'`）。
- **谁读**：`SimulationService`（算滚动年化、画净值曲线）。
- **更新方式**：追加。
- **关键字段**：`source`、`account_equity_usd`、`eff_equity`、`mmr`、`mgn_ratio`、
  `position_value`、`source_time`。
- **注意**：强平看的是 `eff_equity`（打折后），不是 `account_equity_usd`（真实净值）。

### 3.3 `account_asset_snapshot` — 币种资产快照

- **作用**：账户里每个币种的明细（余额/可用/锁定/折 USD）。开仓前算"能买多少现货"用。
- **数据来源**：`/api/v3/account/assets` 的 `assets` 数组（采集**尚未实现**）。
- **谁读**：将来 `strategy`、`risk`、后台。
- **更新方式**：追加，用 `balance_snapshot_id` 关联 3.2。
- **关键字段**：`balance_snapshot_id`、`coin`、`balance`、`available`、`usd_value`。

### 3.4 `position_snapshot` — 持仓快照

- **作用**：合约持仓在某一刻的状态（方向/数量/均价/未实现盈亏）。"交易所视角"的原始持仓，
  与业务视角的 `strategy_position` 互补。
- **数据来源**：`/api/v3/position/current-position`（采集**尚未实现**）。
- **谁读**：将来 `reconciliation`、`pnl`、后台。
- **更新方式**：追加。
- **关键字段**：`source`、`symbol`、`pos_side`、`total`、`avg_price`、`unrealised_pnl`。

---

## 4. 事件表（账本）

### 4.1 `account_financial_record` — 账户资金流水 ⭐

- **作用**：账户里所有资金变动的流水。**资金费"真实到账"的唯一权威来源**（靠 `type` 字段筛）。
  `current-fund-rate` 只是预测值，真正加钱扣钱发生在流水里。
- **数据来源**：`/api/v3/account/financial-records`（实盘才写；采集**尚未实现**）。
- **谁读**：将来 `pnl`（资金费收入核算）。
- **更新方式**：只追加；唯一键 `record_id` 去重。
- **关键字段**：`record_id`、`type`、`symbol`、`coin`、`amount`、`balance`、`source_time`。

### 4.2 `fee_rate` — 手续费率快照

- **作用**：手续费率（maker / taker）会随 VIP / 活动变化，不能写死，要记录"当时的费率"。
- **数据来源**：实盘/官方模拟盘来自 `/api/v3/account/all-fee-rate`；
  **自建 mock 不写这张表**（mock 的费率是配置常量，没有快照价值）。
- **谁写**：`FeeRateService`（每天一次，只写篮子里的币）。
- **谁读**：将来 `pnl`（成本计算）。
- **更新方式**：追加。
- **注意**：这张表**没有 `source` 列**，所以不能让 mock 和 real 混写（mock 已跳过写入）。
- **关键字段**：`symbol`、`category`、`maker_fee_rate`、`taker_fee_rate`、`source_time`。

---

## 5. 交易与策略表

### 5.1 `trade_order` — 订单

- **作用**：每笔订单的本地记录 + 状态机。两个关键理由：① `client_oid` 唯一键做幂等
  （断网/重启后能判断"这笔单到底下没下"）；② 状态变化落库便于对账与排查。
- **数据来源**：实盘来自 `place-order` 返回 + `order-info` 回查（**实盘路径尚未接落库**）；
  **自建 mock 已完整落库**（`source='mock'`）。
- **谁写**：`MockExchangeGateway`。
- **谁读**：`MockExchangeGateway`（幂等查重、反查成交量）、后台订单列表。
- **更新方式**：插入 + 更新状态。
- **唯一键**：`client_oid`。
- **关键字段**：`source`、`client_oid`、`symbol`、`side`、`order_type`、`price`、`qty`、
  `cum_exec_qty`、`avg_price`、`order_status`、`reject_reason`。

### 5.2 `trade_fill` — 成交明细

- **作用**：每一笔成交（价、量、金额、手续费、滑点）。**模拟与真实共用一张表**，用 `source` 区分。
  这是"手续费磨损 / 滑点成本 / 已实现盈亏"的原始依据。
- **数据来源**：真实来自 `/api/v3/trade/fills`（**未接入**）；mock 来自本地撮合。
- **谁写**：`MockExchangeGateway`。
- **谁读**：`SimulationService`（汇总手续费）、`DashboardService`（盈亏分解）、后台成交明细。
- **更新方式**：只追加。
- **唯一键**：`dedup_key`（mock 用 `mock:<clientOid>`；real 用 `real:<execId>`）。
- **关键字段**：`source`、`dedup_key`、`leg`（spot/perp）、`trade_side`（open/close）、
  `exec_price`、`exec_qty`、`exec_value`、`fee`、`slippage`、`exec_pnl`
  （现货腿与永续腿的平仓已实现盈亏都已记录）。

### 5.3 `funding_income` — 资金费入账

- **作用**：每组持仓在每个结算点收/付的资金费，逐笔记录。策略的核心收益来源。
- **数据来源**：mock 由 `MockExchangeGateway` 按"真实费率 × 真实仓位"自算；
  real 用交易所流水核对（未做）。
- **谁写**：`MockExchangeGateway`。
- **谁读**：`SimulationService`（累计资金费）、后台资金费列表。
- **更新方式**：只追加；**幂等靠唯一键，重启不重复入账**。
- **唯一键**：`(source, symbol, settlement_time)`。
- **关键字段**：`source`、`symbol`、`funding_rate`、`position_qty`、`mark_price`、
  `funding_amount`、`settlement_time`。

### 5.4 `strategy_position` — 策略仓位（对冲组合）

- **作用**：我们自己定义的"一组现货多 + 永续空"对冲仓位（业务视角）。交易所只知道两条腿，
  不知道它们是一对；这张表回答"这组开仓时间、两条腿数量/成本、是否还配对"。收益核算按"组"来。
- **数据来源**：策略开/平仓时写入（**模块 8 落地后才写，当前表已建好、暂无数据**）。
- **谁读**：将来 `pnl`、后台。
- **更新方式**：开仓插入，平仓更新 `status`。
- **关键字段**：`base_coin`、`spot_symbol`、`futures_symbol`、`status`、`open_time`、`close_time`、
  `spot_qty`、`futures_qty`、`spot_entry_price`、`futures_entry_price`。

> **未建的表**：`pnl_daily`（每日盈亏汇总）属模块 8，落地时随新迁移补。

---

## 6. 自建 mock 专用表

### 6.1 `mock_account` — 模拟账户现金（单行）

- **作用**：自建 mock 的"交易所账户"现金余额。只有 `simulation.enabled=true` 时有意义。
  **程序重启后从它恢复现金，接着上一次继续跑**，不会重置收益。
- **数据来源**：首次运行按 `simulation.initial-usdt` 初始化；之后每次买卖/收资金费时覆盖写余额。
- **谁写 / 谁读**：`MockExchangeGateway`（启动时 `loadState()` 恢复）。
- **更新方式**：单行 `upsert`。
- **主键**：`account_key`（固定 `mock`）。
- **关键字段**：`usdt_balance`、`initial_usdt`（初始资金，收益率分母，**首次初始化后不再覆盖**）。
- **重置方法**：删掉这一行（或把 `usdt_balance` 改回 `initial_usdt`），
  并删 `mock_position` / `trade_*` / `funding_income` / `account_balance_snapshot` 里的 `source='mock'` 行。

### 6.2 `mock_position` — 模拟持仓（每币一行）

- **作用**：自建 mock 的"交易所视角"持仓：现货腿数量 + 永续空头数量 + 两腿开仓均价。
  **重启后从它恢复持仓**（与实盘"重启对账接管"同一条纪律）。
- **数据来源**：每次成交后 `upsert`；两条腿都归零时删除该行。
- **谁写 / 谁读**：`MockExchangeGateway`。
- **更新方式**：`upsert` / `delete`。
- **主键**：`base_coin`。
- **关键字段**：`spot_qty`、`spot_avg_price`（现货开仓均价，算现货已实现盈亏用）、
  `perp_qty`、`perp_avg_price`、`opened_at`（资金费只结算它之后的结算点）。

---

## 7. 运营与监控表

### 7.1 `event_log` — 事件日志

- **作用**：把"必须让人知道"的事件落一条，供后台"异常与告警"页展示与事后追溯。
- **数据来源**：`EventLogService.log(...)`，由 `RiskService`（熔断）、`MailAlertService`（邮件成败）、
  `OrderExecutionService`（下单失败）、`TradingLoopService`（对账接管 / 单边敞口）调用。
- **谁读**：后台 `GET /api/admin/events`。
- **更新方式**：只追加（写失败静默降级为日志，**绝不影响主流程**）。
- **关键字段**：`source`、`level`（INFO/WARN/ERROR）、`type`（halt/mail/order/reconcile）、
  `title`、`detail`、`created_at`。

### 7.2 `host_metric_snapshot` — 主机资源快照

- **作用**：记录这台 Mac 的 CPU / 内存 / 磁盘 / 负载 / 交换区，画历史曲线，判断机器够不够用。
- **数据来源**：`HostMonitorService`，默认**每 1 分钟**一条。来自 JVM MXBean（CPU/物理内存）、
  `File.getTotalSpace/getUsableSpace`（磁盘）、`sysctl vm.swapusage`（macOS 交换区，JDK 不暴露）。
- **谁读**：后台 `GET /api/admin/host`（当前值）、`GET /api/admin/host-history`（历史）。
- **更新方式**：只追加（90 天约 13 万行，可长期保留）。
- **注意**：macOS 的"内存已用"含文件缓存，接近 100% 属正常；判断内存压力应看
  `swap_used_bytes` 是否增长。功耗无法以普通权限读取（`powermetrics` 需 root），未采集。
- **关键字段**：`cpu_load_pct`、`process_cpu_load_pct`、`cpu_cores`、`load_average`、
  `mem_total_bytes`、`mem_used_bytes`、`heap_used_bytes`、`heap_max_bytes`、
  `swap_total_bytes`、`swap_used_bytes`、`disk_total_bytes`、`disk_used_bytes`、`sampled_at`。

---

## 8. 数据流（谁写、谁读）

| 表 | 写 | 读 |
| --- | --- | --- |
| `instrument` | `InstrumentService` | `OrderExecutionService` / `MockExchangeGateway` |
| `watch_coin` | `WatchCoinService` | `StrategyService` / `FundingRateService` / `InstrumentService` / `MockExchangeGateway` |
| `funding_rate_history` | `FundingRateService` | `FundingAnalysisService` / `MockExchangeGateway` / `NegativeFundingMonitor` / 后台 |
| `funding_rate_current` | `FundingRateService` | `FundingAnalysisService` |
| `ticker_snapshot` | （未接入） | （未接入） |
| `account_balance_snapshot` | `SimulationService`（mock）/ real 未接入 | `SimulationService` |
| `account_asset_snapshot` | （未接入） | （未接入） |
| `position_snapshot` | （未接入） | （未接入） |
| `account_financial_record` | （未接入） | （未接入） |
| `fee_rate` | `FeeRateService`（非 mock） | （模块 8 用） |
| `trade_order` | `MockExchangeGateway`（real 未接入） | `MockExchangeGateway` / 后台 |
| `trade_fill` | `MockExchangeGateway`（real 未接入） | `SimulationService` / `DashboardService` / 后台 |
| `funding_income` | `MockExchangeGateway` | `SimulationService` / 后台 |
| `mock_account` | `MockExchangeGateway` | `MockExchangeGateway` |
| `mock_position` | `MockExchangeGateway` | `MockExchangeGateway` |
| `strategy_position` | （模块 8 用） | （模块 8 用） |
| `event_log` | `RiskService` / `MailAlertService` / `OrderExecutionService` / `TradingLoopService` | 后台 `/api/admin/events` |
| `host_metric_snapshot` | `HostMonitorService` | 后台 `/api/admin/host`、`/host-history` |
| `astock_dividend` | `AstockDividendService` | `AstockDividendService` / `AstockRuleEngine`（算 DPS、连续分红、下调检测） |
| `astock_financial` | `AstockFinancialService` | `AstockRuleEngine`（A~E 规则） |
| `astock_quote` | `AstockQuoteService` | `AstockDailyJob` / 后台 |
| `astock_pool_event` | `AstockPoolService` | `AstockDailyJob` / 后台 `/api/admin/astock/*` |
| `astock_push_log` | `AstockPushService` | 后台 `/api/admin/astock/push-log` |
| `astock_industry` | `AstockIndustryService`（每日同步） | `AstockDailyJob` / `AstockRuleEngine`（C3 分档） |
| `astock_holding` | `AstockHoldingService` | `AstockDailyJob`（推送过滤）/ 后台 `/api/admin/astock/holdings` |

---

## 9. A股投资池（模块 11，`V10`~`V14` 建）

> 设计与口径见 [`astock-design.md`](astock-design.md)。表结构与交易系统零耦合：
> 不进 `/api/admin/pnl`、不参与任何交易核算。命名统一 `astock_` 前缀。
>
> **口径约定**：金额单位「元」，`DECIMAL(38,18)`；所有比率字段存**百分数**（`31.86` = 31.86%）。

### 9.1 七张表

| 表 | 作用 | 唯一键 |
| --- | --- | --- |
| `astock_dividend` | 分红记录（每股票每个报告期的一份方案一行）。`dps_cash` 是税前每股现金分红（公告"10派X元"→X/10，送转不计入）；`plan_status` 区分预案/实施；`ex_date` 用于除权期冻结 | `(stock_code, report_period, plan_notice_date)`（V11 起；此前是 `(stock_code, report_year, plan_type)`，会把同一报告期的多条方案合并成一条） |
| `astock_financial` | 财务快照，**版本化**（`data_version`）：财报更正后追加新版本，旧版本留着复现"当时为什么判进/判出" | `(stock_code, report_period, data_version)` |
| `astock_quote` | 每日行情与派生值。`price_time` 区分 11:30（推送用）与 15:00；`dividend_yield` = `dps_used / close`；`in_pool` 记录当日池子构成 | `(stock_code, trade_date, price_time)` |
| `astock_pool_event` | 池子事件，**只追加**。当前状态 = 每只股票最新一条事件；`confirmed` = 后台点过「已接收」；`snooze_until` = 暂停推送的到期日（V14），`NULL` 时按全局复推周期 | `(stock_code, event_time)` |
| `astock_push_log` | 推送批次与送达追踪。`event_id = 0` 是批次标记行，是当日幂等的依据 | `(push_date, push_time, event_id)` |
| `astock_industry` | 行业映射（V12）：`stock_code` → 东财行业名，每日由业绩报表接口批量同步；C3 资产负债率按行业分档的依据 | 主键 `stock_code` |
| `astock_holding` | 持仓（V13）：真正持有的股票。持仓期间不进推送；移出后最新事件重置为未确认、下一轮重新推 | 主键 `stock_code` |

### 9.2 与设计草案（v0.2 第 8 章）的差异

| 差异 | 原因 |
| --- | --- |
| `astock_financial` 多出 `total_assets / total_liabilities / debt_ratio / accounts_rece / accounts_rece_yoy / inventory / inventory_yoy / revenue_yoy / net_profit_yoy / ocf_to_net_profit / ebit / share_capital / audit_opinion / report_type` | 设计只列了"关键字段"，B3/B4（增速差）、C3（资产负债率）、C1（EBITDA）、E2（审计意见）都要用到 |
| `astock_dividend` 多出 `cash_share_ratio / eps / total_cash_dividend / bonus_share_10 / plan_notice_date / data_version` | A3/A4/A5 与"高送转充数"判断要用；方案更正需要版本 |
| `astock_quote` 多出 `stock_name / list_date / is_st / total_market_cap / volume / amount` | ST（E1）与上市年数（E3）从行情里直接取，不另建股票主数据表 |
| `reason_type` 增加取值 `QUALIFIED` | 设计只定义了出池三类原因；入池事件需要写明"凭什么进来的" |
| 新增 `astock_industry` | C3 资产负债率按行业分档（V12），行业名来自东财 `PUBLISHNAME` |
| 新增 `astock_holding` | 持仓是"用户状态"，与只追加的事件生命周期不同，独立成表（V13）；持仓是唯一永久静默入口 |
| `astock_pool_event.snooze_until` | 「已接收」可手填暂停天数，到期日按事件记录（V14），与全局复推周期并存 |

**注意**：这七张表**不参与**任何交易核算，也不进 `/api/admin/pnl`。
调度上跑在 `astock-worker-*` 独立单线程里，不占用交易调度线程池（隔离红线见 [`project.md`](project.md) 9.4）。
