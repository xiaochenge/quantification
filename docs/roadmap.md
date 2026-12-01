# 路线图与待办

> **这份文档回答"接下来做什么、做到什么程度算完成"。**
> 已完成的部分见 [`project.md`](project.md) 第 4 节；策略口径见 [`strategy.md`](strategy.md)。
>
> 最后核对：2026-11-29

---

## 1. 现在在跑什么

| 项 | 状态 |
| --- | --- |
| 模式 | 自建 mock（`simulation.enabled=true`） |
| 资金 | 初始 **3 万 USDT**（第一期拟投入规模） |
| 托管 | launchd（开机自启 + 崩溃自愈）+ 防休眠 |
| 目标 | 连续跑 **≥3 个月**、滚动年化 ≥8%、最大回撤 ≤5% |

## 2. 待办总览（按优先级）

| # | 事项 | 优先级 | 说明 |
| --- | --- | --- | --- |
| 1 | **下单 / 换仓逻辑**：只调权重不换腿的再平衡 | 高 | 现在持仓集合 == 目标集合就直接跳过，权重漂移不校正 |
| 2 | **模块 8 完整盈亏核算** | 高 | 按"一组策略仓位"结算、滚动 7/30/90 天、归因、基准 |
| 3 | **maker（post-only）下单改造** | 中高 | 摩擦成本里手续费占一半以上，是唯一能"把盈亏拉正"的机械杠杆（见第 4 节） |
| 4 | **实盘落地前置**（订单落库 + 反查状态机） | 中 | 不补这个，"一键切实盘"是假的（见第 5 节） |
| 5 | **A股投资池筛选（模块 11）** | 低 | ✅ 一期已落地（`V10` + `com.quantification.astock`）；剩余：后台页、E4/E5 数据源，见第 6 节 |
| 6 | risk 的 5 秒持仓轮询 / 标记价偏离 | 低 | 与第 7 节单边敞口体检部分重叠 |
| 7 | 下架公告监控 | 低 | 一期人工处理 |
| 8 | 部署细节：定期备份、UPS、服务器落地 | 低 | 换服务器时一起做 |

## 3. 事项 1：只调权重不换腿的再平衡

**现状**：`TradingLoopService` 里"当前持仓集合 == 目标集合 → 直接结束"，权重漂移不处理。

**要做**：

- 引入"偏离阈值"（设计里提过 20%）：单币当前权重与目标权重的相对偏离超过阈值才动。
- 只**加/减已有腿的数量**，不整组平掉重建（省一次双边摩擦）。
- 加减仓要**两腿同步**，仍走 `OrderExecutionService` 的盘口定量 + FOK + 反查。
- 与最短持有期、换仓滞回的关系要理清：再平衡**不受** `switch-gap` 约束，但**受** `min-holding-days` 约束。

**验收**：mock 里能观察到"权重偏离 >20% → 两腿各加减一点 → 权重回到目标附近"，且
`/api/admin/pnl` 的手续费增量与减仓幅度匹配。

## 4. 事项 3：maker（post-only）改造

### 4.1 目标

在**不牺牲两腿确定性与幂等**的前提下，尽量用 maker 单成交，把手续费 + 价差省下来。
做不成 maker 就自动退回现在的 taker 路径。

**数据支撑**（2026-10-16 全周期实测）：累计成交名义约 22.3 万 USDT，
手续费 **-108.6**、两腿价差/基差 **-83.4**、资金费仅 **+44.1**；
每 1 USDT 名义额摩擦 ≈ **0.086%**，其中手续费占一半以上。
maker 单不吃对手价差、费率更低，保守估计能把摩擦压到 0.02%~0.03%。

### 4.2 设计要点

**建仓**：两腿发 post-only 限价（现货挂在买一附近、合约挂在卖一附近）→
在 `maker-timeout-ms` 内轮询成交状态 → 双成结束；超时则撤未成腿、**完整走回退 taker 路径**；
一腿成一腿未成 → 撤未成腿，优先用 taker 补齐，兜底市价回退已成腿。

**平仓**：时间预算更短（`maker-close-timeout-ms`），未成交立刻市价回退。
平仓优先级是"尽快消除敞口"。

**什么时候不用 maker**：熔断 / 已有单边敞口 / 薄盘币（成交额接近 10M 退出门槛）→ 一律 taker。

### 4.3 实施阶段（一次只做一个，单独提交）

| 阶段 | 内容 |
| --- | --- |
| 1 | **给 mock 补"挂单"能力**：`pendingOrders` 挂单簿；post-only 会穿越盘口则拒单，否则记 `live` 不立即成交；`unfilledOrders` 返回 live 单；`cancelOrder` 置 `cancelled` |
| 2 | **给 mock 加成交模型**：轮询时以概率 `p`（`maker-fill-probability`）判定成交，按委托价记成交，手续费走 **maker 费率** |
| 3 | **改 `OrderExecutionService`**：加 maker 尝试 + 超时轮询 + 回退，复用现有 `filledQty` 反查逻辑（不要复制粘贴） |
| 4 | **实盘透传 + 验收**：确认 `timeInForce=post_only` 能透传到 `/api/v3/trade/place-order`；补单测；观察手续费项是否下降 |

### 4.4 新增配置（建议默认值）

```yaml
execution:
  maker-enabled: true
  maker-timeout-ms: 20000          # 建仓 maker 最长等待
  maker-close-timeout-ms: 10000    # 平仓 maker 最长等待
  maker-fill-probability: 0.8      # 仅 mock 成交模型使用，实盘忽略
funding-yield:
  spot-maker-fee-rate: 0.0002      # 先查 Bitget 实际档位再填，别拍脑袋
  perp-maker-fee-rate: 0.0002
```

### 4.5 铁律（不能破）

- `clientOid` 幂等规则**复用现有**，不新造一套；
- 任何时刻发现只剩一条腿，优先"消除敞口"，不是"继续挂 maker 单"；
- 数量向下取整、价格按规则取整，沿用现有工具方法；
- **成交以反查为准**，maker 更要靠 `orderInfo` 轮询；
- **不许改** `funding-yield.*-taker-fee-rate` 或 mock 计费口径去"美化"成本。

### 4.6 验收标准

- [ ] `./mvnw clean test` 通过（含新增单测：post-only 拒单、超时撤单、一腿成一腿撤的回退）
- [ ] mock 跑一次完整建平仓，日志能看到 `maker 尝试 → 成交 / 超时回退`，**无单边残留**
- [ ] post-only 会穿越盘口时**被拒**，不是偷偷变 taker
- [ ] `/api/admin/pnl` 手续费项相对改造前**下降**，且 `现货已实现 + 永续已实现` 未恶化

### 4.7 认知边界

> mock 的成交概率模型**只能验证控制流**（挂 → 轮询 → 超时 → 撤 → 回退），
> **验证不了真实成交率**。maker 到底省不省成本，最终要在实盘小单试。

## 5. 事项 4：实盘落地前置

现在 `trade_order` / `trade_fill` **只有 mock 在写**，实盘路径只转发不落库、也没有
"反查订单 → 更新本地状态机"。直接切实盘会导致：对账、盈亏核算、后台成交页、资金费入账全部断掉。

要做：

1. `RealExchangeGateway.placeOrder` 之后**落 `trade_order`**（参考 `MockExchangeGateway.applyFill`）；
2. 用 `orderInfo` **反查状态**并回写（`live → filled/cancelled/rejected`）；
3. 用 `trade/fills` 拉成交明细落 `trade_fill`（`dedup_key = real:<execId>`）；
4. 补 `positionOpenedAt()`，让"最短持有期"在实盘也生效；
5. **上实盘前必须核实**：账户抵押品模式是否为"只认 USDT/USDC"。
   若是，现货不贡献保证金 → "现货全额 + 合约 1 倍"实际占用 **2 倍资金**，
   年化要打对折（11.71% → 约 5.9%），**达不到 8% 目标，收益模型需重算**。

## 6. 事项 5：A股投资池筛选（模块 11）

**状态：✅ 一期已实现并上线（2026-11-30 代码 / 2026-12-01 部署到 Mac mini）**，与交易系统完全隔离。

**定位**：用**财务数据**判断 A 股能否进入投资池 + 每天推送池子进出，不下单。
**详细设计：[`astock-design.md`](astock-design.md)（上线记录见 13.6）。部署流程：[`operations.md`](operations.md) 第 8 节。**

已交付：

| 项 | 落点 |
| --- | --- |
| 5 张表 | `V10__create_astock_tables.sql`（见 `database-tables.md` 第 9 节） |
| 采集 | `astock/client/AstockEastMoneyClient`（行情/分红/指标/资产负债/现金流/交易日；入口降级 + gzip + 重定向） |
| 规则 A~E | `astock/rule/AstockRuleEngine`（以凌霄标定，47 个 A股单测覆盖） |
| 状态机 + 三类出池原因 | `astock/service/AstockPoolService` |
| 12:00 推送（幂等） | `astock/job/AstockDailyJob` + `AstockPushService`（专用单线程，不占调度池） |
| 后台「已接收」+ 可视化 | 后台拆成 **资金费率套利 / A股投资池 / 系统** 三组菜单；A股含 投资池与确认（单条/批量）、全市场扫描（行情层全量 + 股息率排行）、推送记录 |
| 运维接口 | `POST /api/admin/astock/run[?force=true]`（手工跑/补数据）、`GET /api/admin/astock/admission?code=`（为什么没进池）、`GET /api/admin/astock/{scan,events,unconfirmed,pool,push-log}`、`POST /api/admin/astock/ack` |

验收对照（设计 12.2）：

- [x] 凌霄 2023-2025 在池内（`AstockRuleEngineTest.lingxiaoPassesWith2025AnnualReport`）
- [x] 凌霄 2026Q3 因 D1 毛利率 −6.05pct 出池（`AstockRuleEngineTest.lingxiaoFailsOnGrossMarginDecline`）
- [x] 同一天重复跑只发一封（`astock_push_log` 批次标记行 + `countBatch`）
- [x] 除权日 ±3 个交易日内不产生事件（`AstockDividendServiceTest`）
- [x] 后台「已接收」后从推送消失、状态变化后重新出现（事件只追加，确认只对当前状态有效）
- [x] 全市场实测（2026-12-01，Mac）：行情 5216 只、有分红 3390 只、≥4.7% 238 只、
      评估 232 只、入池 1 只（600007 中国国贸 5.01%）；**首轮冷启动约 85 分钟**，
      其中财务补数 ~78 分钟 —— 稳态待次日验证，见 `astock-design.md` 13.6

**仍未做**（不阻塞，见 `project.md` 9.4 与 `astock-design.md` 13.6）：

| # | 事项 | 说明 |
| --- | --- | --- |
| 1 | **首轮冷启动 85 分钟** | 建议先用分红规则（A1/A2/A3/A4 只依赖分红表）预筛，只对预筛通过的补财务，可压到几分钟 |
| 2 | 诊断结果没进 UI | `/astock/admission` 接口已有，扫描页缺"为什么没进池"弹窗 |
| 3 | 池子规模复核 | 首日只入池 1 只；若长期 0~2 只，要复核 A3（银行 40% 下限）与 B1（银行口径）是否误杀 |
| 4 | 质押比例（E4）、立案/谴责（E5）数据源 | 现标「未核验」，不阻断结论 |
| 5 | 特别分红剔除（设计 10.1-2） | 靠 A3/A6 兜底 |
| 6 | 银行/公用事业特判 | 先不特判，跑一段时间看误杀率 |
| 7 | 出池滞回 4.7% 复核 | 跑一个月再定 |
| 8 | 生产库切换 | 当前 launchd 用 `local` profile（`quantification_test`），切 `prod` 要改 plist |
| 9 | 邮件一键确认 | 设计明确暂不做 |

## 7. 事项 6：risk 的高频轮询

- `risk.position-watch-interval-ms`（5 秒）未接线；
- `risk.mark-index-deviation-*`（标记价与指数价偏离 1%/3%/5%）未接线；
- "回撤触发即全平"未实现（现在只停新仓）。

> 单边敞口这个最危险的场景已由 `TradingLoopService` 的**配对体检**覆盖（每小时一次），
> 但有三点仍待补：① 频率是小时级，不是 5 秒级；② 重启后首轮只报告不处理（没有跨重启的
> 策略仓位基线，依赖模块 8 的 `strategy_position`）；③ 平腿失败的自动重试没有做（当前靠人工）。

## 8. 明确不做（已定结论，别再纠结）

| 项 | 结论 |
| --- | --- |
| Bitget 官方模拟盘（DEMO） | **弃用**，只保留代码分支 |
| 引入官方 Java SDK | **不做**（未上 Maven + Java 8 老依赖） |
| WebSocket 私有订单频道 | **不做**，轮询足够（资金费是 4~8 小时的慢变量） |
| K 线采集与落库 | **不做** |
| 后台改配置 / 后台下单 | **不做**，一期只读 |
| 加杠杆放大收益 | **不做**，现货全额 + 合约 1 倍 |
| "强平后持有现货等反弹" | **不做**，尾部事件一律止损离场 |
