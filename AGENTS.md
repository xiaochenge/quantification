# quantification 交接与铁律

> **新会话先读这一份，再按 [docs/README.md](docs/README.md) 的索引深入。**
> 本文只放"必须记住的东西"和"去哪找细节"，不再重复架构与策略细节。
>
> 最后核对：2026-12-17（A股一期已部署到 Mac mini；开发分支 `feature/astock-monitor`）

## 0. 三十秒速览

| 问题 | 答案 |
| --- | --- |
| 做什么 | Bitget 资金费率套现：**现货多 + 永续空（delta 中性）**吃资金费，按费率变化动态轮换 |
| 目标 | 理想年化 **8%**（弹性，非保底）；铁律 **宁可空仓，也不亏钱** |
| 做到哪了 | 一期（数据/策略/执行/风控/对账/mock/后台）全部落地；模块 8 完整盈亏核算只做了最小版 |
| 现在在跑什么 | **自建 mock**（`simulation.enabled=true`），初始 3 万 USDT，launchd 托管，计划跑 ≥3 个月 |
| 用什么模式 | 只用 `MOCK`。**官方模拟盘（DEMO）已弃用**，实盘未启用 |
| A股模块（模块 11） | **一期已上线**（2026-12-01，Mac mini + launchd），跑在 `local` profile（**`quantification_test` 库**）；首日入池 1 只（600007 中国国贸 5.01%）。设计/落地见 `astock-design.md` 第 13 章，**部署流程见 `operations.md` 第 8 节** |
| 下一步做什么 | ① 只调权重不换腿的再平衡 ② 模块 8 完整核算 ③ maker 改造 ④ 实盘落库前置 ⑤ A股一期已上线（见 roadmap 第 6 节待办：预筛提速、E4/E5 数据源；龙头档/事件「下次提醒」列已讨论、暂不做） |

## 1. 文档索引（按需深入）

| 文档 | 内容 |
| --- | --- |
| [docs/project.md](docs/project.md) | 业务目标、边界、架构分层、技术栈、模块进度、**A股投资池**、术语 |
| [docs/strategy.md](docs/strategy.md) | 选币口径、三段决策纪律、执行路径、**订单纪律**、风控、对账、盈亏口径、已知限制 |
| [docs/database-tables.md](docs/database-tables.md) | 25 张表的作用 / 读写方 / 关键字段 / 数据流 |
| [docs/operations.md](docs/operations.md) | 打包启动、launchd、后台、日常巡检、排错清单、**第 8 节：开发机→Mac mini 部署（测试 rsync 到临时目录 + git push + 运行机拉取重启）** |
| [docs/roadmap.md](docs/roadmap.md) | 待办优先级、maker 改造 4 阶段、验收标准、明确不做的事 |
| [docs/astock-design.md](docs/astock-design.md) | **A股投资池模块设计（v0.4，一期已实现）**：定位、入池规则、推送状态机、表结构、数据源、**第 13 章落地差异** |
| [docs/api-endpoints.md](docs/api-endpoints.md) | Bitget UTA 接口速查 |
| [docs/README.md](docs/README.md) | 文档地图与维护规则 |

## 2. 安全红线（铁律）

⚠️ **仓库是公开的**，且 API Key 权限大、关联资金。

- 密钥（DB 密码、Bitget api-key/secret-key/passphrase、demo 密钥、SMTP 密码）
  **只能**放仓库外的 `~/.quantification/application-local.yml`（权限 600）。
- **永远不要**在 `src/main/resources/` 下建 `application-local.yml`，
  也不要把密码写进 `application.yml`（写了空值会**覆盖**外置文件里的真密码）。
- 两道自动防护，**别绕过**（提交不要加 `--no-verify`）：
  构建校验（`scripts/check-secrets.sh`，validate/package 阶段跑）+ 提交钩子（`.githooks/pre-commit`）。
- **读密钥文件时只读键名、不要打印值**。历史事故：2026-10-04 一次掩码写错的命令，
  把**数据库密码、Bitget 实盘/模拟盘密钥、QQ 授权码**打印进了对话上下文。已建议轮换实盘密钥。

## 3. 资金与交易铁律（详版见 docs/strategy.md 第 10 节）

1. **幂等**：每笔单带可复现 `clientOid`；重试前先查同 ID 是否存在。
2. **精度**：数量**一律向下取整**到交易所精度，**绝不四舍五入**；规则从 `instrument` 表读。
3. **两腿纪律**：同时发起；一腿失败立刻补，补不齐就**回退已成交腿**——
   **兜底方向永远是减仓，绝不加仓追平**。
4. **成交以反查为准**：`place-order` 返回 success **不等于成交**，必须 `order-info` 查 `cumExecQty`。
5. **交易所永远是真相**：本地表只是副本，启动必须对账接管。
6. **出问题先停手 + 告警**，不是"再试一次"。

## 4. 模式与"一键切换"红线

- 三种模式：`REAL`（实盘）/ `DEMO`（官方模拟盘，弃用）/ `MOCK`（自建 mock，当前）。
- 下单与决策代码**只依赖 `ExchangeGateway` 接口**，由 `simulation.enabled` 装配实现。
- **任何下单逻辑改动必须落在接口层，mock 与实盘语义一致**；
  绝不允许 `OrderExecutionService` / `TradingLoopService` 出现 mock 专属分支。
- **一键切换的定义**：只改 `simulation.enabled` + 密钥 + 安全闸，下单代码零改动即可切实盘。
  ⚠️ 当前前置缺口：实盘路径不落 `trade_order`/`trade_fill`、无反查状态机（见 roadmap 第 5 节）。
- 两道安全闸：`strategy.enabled`（总开关）、`strategy.allow-real-trading`（实盘二次确认，默认 false）。

## 5. 编码规范（写代码前必看）

### 5.1 注释（第一优先级）

代码"能读懂"是第一优先级，**没有注释的代码视为未完成**。

- **每个类**：Javadoc 说明"干什么、在系统里处于什么位置"。
- **每个 public 方法**：Javadoc 说做什么、参数含义、返回值；抛异常写 `@throws`。
- **每个字段**（尤其实体）：注释说明含义、**单位**、取值范围；金额写币种，比率写清是小数还是百分比。
- **数据库**：每张表、每个字段都要 `COMMENT`；迁移脚本头部写清用途。
- **配置项**：`application.yml` 里不直观的都要行内注释，说明作用与默认值。
- **写"为什么这么设计"，不复述代码字面**（`i++ // i 加一` 不允许）。
- **语言：中文**。

例外：getter / setter 可省略，前提是对应字段已有注释。

### 5.2 时间

- 数据库统一 `DATETIME` 存可读时间，**禁止 `BIGINT` 存毫秒时间戳**。
- 时区统一 `Asia/Shanghai`；Java 侧统一 `LocalDateTime`。
- 交易所毫秒时间戳**只在调接口/解析响应的边界处转换一次**。
- 命名以 `_time` / `_at` 结尾（`funding_time`、`created_at`），**不要** `*_ts` / `*_timestamp`。

### 5.3 金额与数量

- 数据库 `DECIMAL(38,18)`。
- Java 用 `BigDecimal`，**禁止** `double` / `float`（浮点误差在资金场景不可接受）。
- 交易所返回的是字符串，直接 `new BigDecimal(str)`，不要先转 double。

### 5.4 包结构

```
com.quantification
├── Application      启动类
├── admin            只读 REST（一期只读）
├── service          业务层
├── mapper           MyBatis Mapper（只负责 SQL）
├── entity           实体（与表一一对应）
├── bitget           交易所底层客户端
├── exchange         交易所网关层（模式隔离）
└── astock           A股投资池（一期已实现，与交易系统零耦合）
```

类职责单一：客户端只调接口，service 只放业务逻辑，mapper 只写 SQL。新代码归位，不要随手塞进已有包。

### 5.5 数据库迁移

- 脚本放 `src/main/resources/db/migration/`，命名 `Vn__描述.sql`。
- **schema 已冻结：只允许追加新脚本，已执行过的脚本一律不改**（Flyway 会校验 checksum）。
- 迁移必须可重复执行（`INSERT IGNORE` / `ON DUPLICATE KEY UPDATE`）。
- **改任何表结构（新表/加字段/改唯一键/改注释）必须同步更新 [docs/database-tables.md](docs/database-tables.md)。**

### 5.6 幂等与唯一键

| 数据 | 唯一键 |
| --- | --- |
| 历史资金费率 | `(symbol, funding_time)` |
| 成交明细 | `dedup_key`（`mock:<clientOid>` / `real:<execId>`） |
| 资金费入账 | `(source, symbol, settlement_time)` |
| 账户财务流水 | `record_id` |
| 订单 | `client_oid` |

### 5.7 命名

- 数据库：表名单数（`watch_coin`）、字段下划线（`base_coin`）。
- Java：类名大驼峰、字段方法小驼峰；布尔用 `enabled` / `is` 前缀这类明确词，不用 `flag`。
- 交易对/币种统一大写，与交易所一致（`BTCUSDT`、`USDT-FUTURES`）。

## 6. 协作约定

- **用中文沟通**。
- **动手改代码前先给方案**；一次只做一件事；不确定就问。
- 用户偏好：**核心交易/策略模块**要仔细确认；非核心模块可直接定，但要讲清决定与理由。
- 主干是 `master`；流程 `feature/xxx` → 推送 → PR → 合并。
- **动代码前先 `git status`** 确认工作区状态。
- 改动完成的标准：`./mvnw clean test` 通过 + 相关文档已同步。

### 6.1 环境注意（重要）

- 项目要求 **JDK 24**；开发机（macOS arm64）只有 **JDK 21**。
  → **开发机上可以写代码，但编译与测试必须在 mac-mini（JDK 24）上跑**；流程见 `docs/operations.md` 第 8 节。
- 后台静态页已配 `no-store`，改前端不会吃旧缓存。

## 7. 遇到问题去哪查

| 现象 | 去哪看 |
| --- | --- |
| 策略为什么没建仓 / 为什么换仓 | `docs/strategy.md` 第 1~3 节，再看日志里的决策行 |
| 下单被拒（精度/余额/深度） | `docs/strategy.md` 第 10.4 节 |
| 两腿不平 / 裸敞口 | `docs/strategy.md` 第 4、7 节 |
| 某个配置项到底生效没有 | `docs/strategy.md` 第 11 节"已知限制" |
| 启动失败 / Flyway / 连不上库 | `docs/operations.md` 第 5 节 |
| 后台页面不对 / 接口返回怪 | `docs/operations.md` 第 2 节 + 浏览器 Network |
| 某张表谁在写 | `docs/database-tables.md` 第 8 节 |
| 日志文件一直变大 / 归档没生效 | `docs/operations.md` 第 6 节 |
| **怎么把代码发到 Mac 上跑**（SSH/bundle/重启/验证/回滚） | `docs/operations.md` **第 8 节** |
| A股池子空 / 某只票为什么没进池 | `docs/operations.md` 第 8.4 节；`curl .../astock/admission?code=<代码>`；`astock-design.md` 13.6 |
| 接下来做什么 | `docs/roadmap.md` |
