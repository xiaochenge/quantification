# maker（post-only）下单改造——交接文档

> 这是一份**给下一个会话直接照做**的改造说明书。目标：把现在的"taker FOK 立即成交"
> 改成"**maker（post-only）优先 + 限时 + 超时回退 taker**"，降低每笔交易的摩擦成本。
> 写代码前先读 `docs/order-handling.md`（订单与资金纪律），再读本文档。
> 最后更新：2026-10-16。

## 0. 一句话目标

在**不牺牲两条腿确定性与幂等**的前提下，尽量用 maker 单成交，把手续费 + 价差这一块
（当前约占摩擦的一半以上）省下来。做不成 maker 就自动退回现在的 taker 路径。

## 0.1 最重要的一条前提：mock 与实盘必须永远是**同一套下单逻辑**（一键切换）

> 这是本项目最不能含糊的红线。我们**当前所有交易都走自建 mock**（`simulation.enabled=true`），
> 但目标是：等 mock 里全部调试通过后，**只改配置、不改一行下单代码**，就能切到真正的交易所下单接口。
> 绝不允许出现"mock 里调试了几个月，最后发现真正下单逻辑没接、或和 mock 已经分叉"的情况。

**为什么现在架构已经支持"一键切换"：**

- 下单代码（`OrderExecutionService`、`TradingLoopService`）**只依赖 `ExchangeGateway` 接口**，
  从不直接 import `MockExchangeGateway` 或 `RealExchangeGateway`；
- `ExchangeGateway` 有两个实现，靠配置装配：
  - `simulation.enabled=true` → `MockExchangeGateway`（行情读真实接口、下单本地模拟）；
  - `simulation.enabled=false` → `RealExchangeGateway`（原样转发给 `BitgetPrivateClient`，实盘/官方模拟盘）。
- 所以"切换"本质是改 `application.yml` 里的 `simulation.enabled`（再加实盘密钥、开安全闸），
  **代码路径不变**。

**但当前还有两个缺口，是这次 maker 改造必须一并补上的，否则"一键切换"是假的：**

1. **实盘路径不落订单**：`trade_order` / `trade_fill` 目前只有 `MockExchangeGateway` 在写，
   `RealExchangeGateway.placeOrder` 只是转发、不写库。一切过去后，对账、盈亏核算、后台成交页、
   资金费入账的"反查订单 → 更新本地状态机"全会断掉（AGENTS.md 第 2/11/14 节已记录这个缺口）。
2. **实盘路径没有"成交反查状态机"**：mock 是"立即成交"，实盘会有 `live → filled/cancelled/rejected`。
   现在实盘没接"下单后用 `orderInfo` 反查、再把结果写回本地"这一步。

**因此，maker 改造必须满足以下几条，才算"不丢真正下单逻辑"：**

- [ ] maker 的"尝试 → 轮询 → 超时撤单 → 回退 taker"整台**状态机写在 `OrderExecutionService`**，
      只通过 `ExchangeGateway` 的 `placeOrder` / `cancelOrder` / `orderInfo` / `unfilledOrders` 四个方法完成，
      **不出现任何 mock 专属字段或分支**；
- [ ] `timeInForce=post_only` 的契约**同时**加到 `MockExchangeGateway`（模拟拒单/挂单）和
      `RealExchangeGateway` + `BitgetPrivateClient`（真实透传给 `/api/v3/trade/place-order`），
      两边语义一致：会穿越对手价就拒单，不穿越就挂单；
- [ ] mock 里的"成交概率模型"**只当作实盘"挂单可能成交/可能不成交"的测试替身**，
      实盘那一侧必须用 `orderInfo` 轮询真实成交状态，不能把 mock 的概率写死进下单逻辑；
- [ ] **实盘订单落库 + 反查状态机一并补上**（这一步不在本份 maker 文档的 4 个阶段里，但属于
      "一键切换"的前置项，应作为独立任务排期；参考 `MockExchangeGateway.applyFill` 里的
      `recordOrder` + `tradeFillMapper` 的落库方式，把同样的落库接到实盘成交反查之后）；
- [ ] 最终验收："一键切换"的定义是——只改 `simulation.enabled` 与密钥/安全闸，
      `OrderExecutionService` 与 `TradingLoopService` **零改动**即可走实盘，且订单/成交/对账都正常。

## 1. 为什么值得做（背景数据）

2026-10-16 全周期实测（`/api/admin/pnl` 与成交明细）：

- 累计成交名义额约 22.3 万 USDT，手续费 **-108.6**，两腿价差/基差 **-83.4**，资金费仅 **+44.1**；
- 每交易 1 USDT 名义额的摩擦成本 ≈ **0.086%**，其中**手续费约占一半以上**（taker 费率
  `funding-yield.spot-taker-fee-rate=0.0006`、`perp-taker-fee-rate=0.000375`）；
- 而流动性好的币（XRP/DOGE/NEAR 等）价差损耗很小（0.006%~0.01%），说明**手续费是当前最大、
  也最可压缩的一块**。

maker 单不吃对手价差、且 maker 费率远低于 taker（Bitget 通常 0.02% 甚至 0），
保守估计能把摩擦从 0.086% 压到 0.02%~0.03%，是机械层面唯一能"把盈亏从负拉到零以上"的杠杆。

## 2. 现状（先搞清楚现在的执行路径）

核心代码在 `service/OrderExecutionService.java`，两条腿纪律见 `docs/order-handling.md` 第 5 节。

**建仓 `openPosition(...)`：**

1. 取真实盘口，按滑点上限算出"能吃多少"（`affordableNotional`）；
2. 两腿同时发 **FOK 限价单**（`placeQuietly` 里 `timeInForce=fok`）；
3. 用 `clientOid` **反查实际成交量**（`filledQty` → `exchange.orderInfo(null, clientOid)`）；
4. 一腿没成 → 用 3 倍缓冲重下那一腿；
5. 仍有一腿空 → 市价回退已成交腿（`marketBuyBackQuietly` / `marketSellQuietly`），绝不残留单边。

**平仓 `closePosition(...)`：**

- 直接用市价单（`marketSellQuietly` 卖现货 / `marketBuyBackQuietly` 买回合约）。

**下单入口（模式隔离层）`exchange/ExchangeGateway`：**

- `placeOrder(fields)` / `cancelOrder(fields)` / `orderInfo(orderId, clientOid)` / `unfilledOrders(category)`。

**自建 mock 现状（`exchange/MockExchangeGateway.java`）：**

- `placeOrder` **立即撮合**（`MatchEngine.matchLimitFok` / `matchMarket`），**没有"挂单等待"的概念**；
- `unfilledOrders` 恒返回空、`cancelOrder` 注释里写"正常不会留下挂单"；
- 资金费、账本都依赖"立即成交"，没有"live 挂单"的状态。

→ 所以要做 maker，**必须先给 mock 补一个"挂单 → 等待成交 → 撤单"的能力**（见第 5 节），
否则只能在实盘验证、mock 里验证不了。

## 3. 目标设计（maker 优先 + 超时回退）

给"下单"加一个前置的 maker 尝试阶段，失败就退回现有 taker 路径。两条腿的**幂等、反查、回退纪律不变**。

### 3.1 建仓

1. 按现有逻辑算出目标数量与滑点上限；
2. **maker 尝试**：两条腿都发 post-only 限价单：
   - 现货买单：挂在**买一（best bid）**附近、不越卖一（被动等卖盘来吃）；
   - 合约空单：挂在**卖一（best ask）**附近、不越买一。
   - 要求"post-only"语义：一旦会穿越对手价就由交易所**拒单**，而不是变成 taker 成交
     （Bitget v3 用 `timeInForce=post_only`；**先到 `docs/api-endpoints.md` 和官方文档确认确切参数值**，
     不确认就查 `BitgetPrivateClient` 现有的字段透传，别硬编码猜测值）。
3. **限时轮询**：在 `execution.maker-timeout-ms`（建议 15~30s）内反复查两条腿的成交状态
   （复用 `filledQty` 的逻辑）；
4. **双成** → 结束（享受 maker 费率 + 不吃价差）；
5. **超时未成** → 撤掉还没成交的腿（`cancelOrder`），然后**完整走现在的 taker FOK 路径**（含反查、补单、回退）；
6. **一条腿已成、另一条未成** → 撤未成腿，然后：
   - 首选：用 taker 把缺的那条腿补上（比整笔回退省一次往返）；
   - 兜底：市价回退已成腿（现有 `marketBuyBackQuietly`/`marketSellQuietly`），绝不留单边。

### 3.2 平仓

平仓是"降风险"动作，时间预算要比建仓短。同样先试 maker（post-only），
`execution.maker-close-timeout-ms`（建议 10~15s）内未成交就**立刻市价回退**（现逻辑）。
平仓优先级是"尽快消除敞口"，所以宁可 taker 也不要等。

### 3.3 什么时候根本不该用 maker

- 平仓 / 回退腿：优先确定性，不用 maker（或只在极短时间试一次）；
- 熔断状态 / 出现单边敞口时：一律 taker，先保命；
- 薄盘币（成交额接近退出门槛 10M 的）：post-only 成交概率低、价差还大，直接走 taker 或跳过。

## 4. 铁律（改造时不能破）

1. **幂等不破**：maker 和 taker 都用同一个可复现 `clientOid` 规则；下单前先查同 ID 是否已存在
   （现有 `clientOid(...)` 与 `findByClientOid` 必须复用，不要新造一套 ID）；
2. **两腿要么都对冲、要么都不做**：任何时刻发现只剩一条腿，优先级是"消除敞口"，不是"把 maker 单继续挂着"；
3. **数量向下取整到精度**（`normalizeQty`），价格按规则取整（`normalizePrice`），一律沿用现有工具方法；
4. **成交以反查为准**：API 返回"已受理"不等于"已成交"，maker 更要靠 `orderInfo` 轮询；
5. **不擅自改费率常量**：`funding-yield.*-taker-fee-rate` 与 mock 的计费逻辑必须和交易所真实费率对齐，
   这是成本核算的口径，别为了"看起来省"去改数字。

## 5. 实施步骤（建议按这个顺序，一次只做一个阶段并单独提交）

### 阶段 1：给 mock 补"挂单"能力（最硬的一块，先做）

目标：让 `MockExchangeGateway` 能表达 `live → filled/cancelled`，而不是只能"立即成交"。

- 在 `MockExchangeGateway` 增加一个内存挂单簿 `pendingOrders`（重启可丢，但 `trade_order` 落库要用 `live` 状态，重启后按"交易所为准"原则把这些挂单当作已撤或继续，先选"重启即视为已撤"这种简单口径，并在文档里写明）；
- `placeOrder`：当 `timeInForce=post_only`（或新增 `postOnly` 标志）时——
  - 判断委托价是否会**穿越当前真实盘口**：会 → 拒单（模拟真实 post-only 的"只做 maker"语义）；
  - 不会 → 写一条 `trade_order`（status=`live`），放进 `pendingOrders`，**不立即成交**；
- `unfilledOrders(category)`：返回当前 `pendingOrders` 里的 live 单；
- `cancelOrder`：把 live 单改成 `cancelled` 并移出 `pendingOrders`（现有 `updateStatus` 已有，复用）。

### 阶段 2：给 mock 加"成交模型"（近似即可，用于验证控制流）

因为没有真实对手盘，maker 单"什么时候成交"必须靠一个**可配置的近似模型**，例如：

- 每次 `unfilledOrders` 被轮询时（或一个定时器），以概率 `p` 判定"该挂单被对手成交"，
  `p` 由 `execution.maker-fill-probability`（默认如 0.8）控制；
- 判定成交时，按**委托价**记成交（maker 成交价=挂单价，不吃价差，这正是 maker 的收益来源）；
- 同时落 `trade_fill`，手续费用配置里的 **maker 费率**（新增 `funding-yield.spot-maker-fee-rate` / `perp-maker-fee-rate`，默认按 Bitget 实际档位填，别拍脑袋）。

> 重要认知：这个模型**只能验证控制流**（挂→轮询→超时→撤→回退），**验证不了真实成交率**。
> maker 到底省不省成本，最终要在官方模拟盘 / 实盘小单试，mock 只负责把状态机跑通、不留单边。

### 阶段 3：改 `OrderExecutionService` 接入 maker

在 `openPosition` / `closePosition` 前加"maker 尝试 + 超时回退"，逻辑按第 3 节。
新增配置见第 6 节。轮询复用 `filledQty`（把现有"下单后反查"抽成可复用方法，别复制粘贴）。

### 阶段 4：实盘路径透传 + 验收

- `BitgetPrivateClient` / `RealExchangeGateway` 确保 `timeInForce=post_only` 能正确透传到 `/api/v3/trade/place-order`；
- 跑 `./mvnw clean test`，补充单测覆盖：post-only 拒单、超时撤单、一腿成一腿撤的回退；
- 用 mock 观察 `/api/admin/pnl` 的**手续费项是否下降**，以及日志确认"没有任何单边残留"。

## 6. 需要改动的文件

| 文件 | 改动 |
| --- | --- |
| `exchange/MockExchangeGateway.java` | 挂单簿、post-only 拒单/挂单、unfilledOrders/cancelOrder、成交模型 |
| `exchange/MatchEngine.java` | 可能加一个纯函数 `wouldCross(levels, limit, isBuy)` 判断 post-only 是否穿越盘口 |
| `service/OrderExecutionService.java` | maker 尝试 + 超时轮询 + 回退 taker（主改点） |
| `exchange/ExchangeGateway.java` | 如需要，补充 maker 相关方法（尽量复用现有 placeOrder/cancelOrder/orderInfo/unfilledOrders） |
| `exchange/RealExchangeGateway.java` + `bitget/BitgetPrivateClient.java` | 透传 `timeInForce=post_only` |
| `application.yml` | 新增 `execution.maker-*`、`funding-yield.*-maker-fee-rate` 配置 |
| `docs/order-handling.md` | 补充"maker 优先 + 超时回退"纪律与状态机说明 |

## 7. 配置项（建议默认值）

```yaml
execution:
  maker-enabled: true              # 总开关
  maker-timeout-ms: 20000          # 建仓 maker 单最长等待
  maker-close-timeout-ms: 10000    # 平仓 maker 单最长等待（更短）
  maker-fill-probability: 0.8      # 仅供 mock 成交模型使用，实盘忽略
funding-yield:
  spot-maker-fee-rate: 0.0002      # 按 Bitget 实际档位，先查再填
  perp-maker-fee-rate: 0.0002
```

## 8. 验收标准（做完才算完成）

- [ ] `./mvnw clean test` 通过（含新增单测）；
- [ ] mock 里跑一次完整建仓/平仓，日志能看到 `maker 尝试 → 成交或超时回退`，且**无单边残留**；
- [ ] post-only 会穿越盘口时被拒（不是偷偷变成 taker）；
- [ ] 超时后能撤单并回退 taker，两条腿最终数量对齐；
- [ ] `/api/admin/pnl` 的手续费项相对改造前**下降**，且 `spotRealized + perpRealized` 未恶化；
- [ ] `docs/order-handling.md` 已同步。
- [ ] **"一键切换"复核**：`simulation.enabled` 从 true 改 false（+ 实盘密钥/安全闸）后，
      下单代码零改动，且实盘路径能落 `trade_order`/`trade_fill`、能反查订单更新本地状态机
      （这一项属于实盘落库任务，见第 0.1 节，但必须和 maker 一起纳入"能上实盘"的总验收）。

## 9. 明确"不要做"的红线

- 不要为了 maker 而破坏 `clientOid` 幂等或两腿纪律；
- 不要在 mock 里"假装成交率 100%"来验证收益——那等于自欺；
- 不要在一个提交里混入 maker 之外的改动（这次独立立项，单独分支/PR）；
- 不要改 `funding-yield.*-taker-fee-rate` 或 mock 的计费口径去美化成本。
