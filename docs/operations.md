# 运行、部署与排错

> **这份文档回答"怎么跑起来、怎么盯、坏了怎么查"。**
> 项目背景见 [`project.md`](project.md)；策略口径见 [`strategy.md`](strategy.md)。
>
> 最后核对：2026-11-29

---

## 1. 打包与启动

```bash
./mvnw clean test                  # 提交前必须通过（当前 47 个单测）
./mvnw -DskipTests package         # 产出 target/quantification-1.0-SNAPSHOT.jar
```

**正式启动（launchd 托管，开机自启 + 崩溃自愈）**：

```bash
cp deploy/com.quantification.app.plist ~/Library/LaunchAgents/     # 路径按机器改
launchctl load   ~/Library/LaunchAgents/com.quantification.app.plist
launchctl unload ~/Library/LaunchAgents/com.quantification.app.plist    # 停止
launchctl list | grep quantification                                     # 看状态
tail -f logs/app.out.log logs/app.err.log                                # 看日志
```

**临时前台跑**：`./mvnw spring-boot:run`

**改代码后让改动生效**：重新 `package` → `launchctl unload` + `load`。
（重启后 mock 状态从数据库恢复，**不丢数据、不重置收益**。）

## 2. 管理后台

浏览器打开 **`http://localhost:8080`**，免登录。
**除「A股 / 投资池与确认」里的「已接收」外，全部只读。**

- 静态页由 Spring Boot 托管（`src/main/resources/static/`），已配 `Cache-Control: no-store`，
  改完前端**不会**吃到旧缓存。
- 前端 10s / 30s 轮询（A股 60s）。
- 菜单分三组：
  - **资金费率套利**：总览、持仓、候选池、成交与订单、收益曲线
  - **A股投资池**：投资池与确认（含「已接收」写操作）、全市场扫描、推送记录
  - **系统（两个模块共用）**：机器监控、异常与告警、当前参数

> A股与交易系统**零耦合**：它跑在自己的 `astock-worker-*` 线程里，出问题只记日志，
> 不会熔断策略、不影响下单。详见 [`project.md`](project.md) 第 9 节。
>
> 手工跑一轮 A股任务（运维/验证用，**建议 11:30 之后**，否则用的是盘中价）：
> `curl -X POST http://127.0.0.1:8080/api/admin/astock/run`
> —— 异步执行，跑完刷新「A股 / 全市场扫描」看结果；当天跑过之后 12:00 不会再重复推（幂等）。
> 当天已经推过、但仍要补数据时：`curl -X POST "http://127.0.0.1:8080/api/admin/astock/run?force=true"`
> —— 只补行情/财务/事件，**不会重复发信**。
>
> 池子为空想知道原因：`curl "http://127.0.0.1:8080/api/admin/astock/admission?code=002884"`
> —— 把 A~E 每条规则的通过/不通过/未核验摊开（只读、用缓存数据，不联网）。

## 3. 启动后的时间线

```
3s  篮子同步        →  5s  实时费率     →  8s  历史费率
10s 交易对规则      →  15s 手续费率(mock 跳过)
20s 策略首次评估 + 主机首次采样
30s 首次资金费结算扫描 + 首条净值快照
之后：每小时评估 / 每小时净值快照 / 每 1 分钟资金费结算扫描
      每 1 分钟主机采样 / 每 5 分钟看门狗检查
```

顺序不能乱：**篮子同步必须早于费率采集**，否则第一次采集用的是旧篮子。

## 4. 日常运维

### 4.1 每天看什么

| 检查项 | 在哪看 | 异常信号 |
| --- | --- | --- |
| 策略是否还在跑 | 看门狗邮件；后台总览的"最近评估时间" | 超过 2.5 小时没评估 → 已发告警 |
| 权益与回撤 | `/api/admin/overview` | 回撤接近 5% |
| 保证金率 | 同上 | 接近 0.5 预警线 |
| 是否有熔断 | 同上 `halted` 字段 + `/api/admin/events` | 熔断需人工排查后重启 |
| 资金费是否在入账 | `/api/admin/funding-income` | 连续几个结算点没有新记录 |
| 单边敞口 | 日志关键词 `单边敞口` / `体检` | 出现即需人工确认 |
| 机器资源 | `/api/admin/host` | 看 `swap_used_bytes` 是否增长（内存"满"是 macOS 文件缓存，正常） |
| A股任务是否跑过 | 后台「A股 / 推送记录」、日志关键词 `A股任务完成` | 交易日 12:00 后没有当天批次 → 查 `astock.enabled` 与日志 |
| A股数据源是否正常 | 后台「A股 / 全市场扫描」的"当日行情覆盖" | 远小于 5000 → 东财接口限流/改字段；日志里看 `行情入口切换为 ...` |
| A股任务跑很久 | 日志 `分红同步` / `行情落库` / `A股任务完成` 的耗时 | 首轮冷启动要逐只补候选财务（约 20~40 分钟）属正常；稳态只补过期缓存 |
| 日志占用 | `du -sh logs` | 归档异常时日志会一路涨（见第 6 节） |

### 4.2 重开模拟盘（想从零开始）

删掉这几处的 mock 数据（`source='mock'`）：`mock_account`、`mock_position`、
`trade_order`、`trade_fill`、`funding_income`、`account_balance_snapshot`。

⚠️ `mock_account.initial_usdt` **首次初始化后不再覆盖**，是收益率的分母。

### 4.3 远程运维（Windows → Mac）

已配好：**Tailscale**（Mac 地址形如 `100.69.19.17`）+ macOS 屏幕共享（VNC 5900）+ SSH（22）。

- Windows 侧装 Tailscale（同账号）+ 任意 VNC 客户端，连 `100.x.x.x:5900`；
- 或 `ssh chenwu@100.x.x.x` 做命令行运维；
- **建议配 HDMI 虚拟显示器诱骗器**，否则无头 Mac 的远程桌面分辨率很低。

> 完整发布流程（改码 → bundle 传输 → Mac 打包重启 → 验证 → 回滚原则）见 **第 8 节**，
> 那一节可以直接照抄执行。口令不入库，由 owner 提供。

### 4.4 开发环境注意

- **本机（Windows）只有 JDK 21，项目要求 JDK 24**，且构建校验要 `bash`。
  → **在 Windows 上改代码可以，但编译与测试必须在 Mac 上跑**。
- **Mac 休眠会让程序"冻结"**（线程停、定时任务暂停、网络断），唤醒后继续但不补跑错过的任务。
  最危险的情况是卡在两条腿下单之间。解决：跑程序时套 `caffeinate -i`（launchd 里已配 nosleep 服务）。

## 5. 排错清单

> 只留"还会再遇到"的。一次性环境问题（bash 3.2 变量、首次下载 surefire、zsh `path`）已删。

### 5.1 Flyway checksum mismatch

- **现象**：启动报 migration checksum 不匹配。
- **原因**：改了**已执行过**的迁移脚本。
- **解决**：schema 冻结后**一律只加新脚本，不改旧的**。（设计期例外：可改 `V1` 并重置测试库。）

### 5.2 改了 `application-local.yml` 但配置不生效

- **现象**：外置配置被 `application.yml` 里的空值覆盖。
- **原因**：`application.yml` 优先级**高于**外置文件，里面的 `password: ${DB_PASSWORD:}` 会盖掉真密码。
- **解决**：`application.yml` 里**绝不写** `password` 这一项；环境变量优先级本就高于配置文件。

### 5.3 用 mysql 命令行连库报 `Access denied`（密码是对的）

- **原因**：YAML 里的密码**带引号**（`password: "xxxx"`），Spring 读时会去引号，手工 `sed` 出来的不会。
- **解决**：取密码时顺手去引号；命令行连库只用 `MYSQL_PWD` 传，别写进命令历史。
- **安全提醒**：取密钥时**只取值、绝不 echo 全文件**。历史上曾因掩码写错，把 DB 密码、
  Bitget 密钥、QQ 授权码打印进了对话上下文（见 `AGENTS.md` 安全红线）。

### 5.4 Bitget `40008 请求时间戳过期`

- **原因**：**重试时复用了旧的时间戳和签名**。签名里含时间戳，重试必须重新签名。
- **解决**：时间戳与签名在**每次尝试内部**生成。

### 5.5 `SSLHandshakeException` / `Connection reset`

- **原因**：网络抖动导致 TLS 握手被重置，属**瞬时故障**。
- **解决**：`HttpRetry` 指数退避重试（1s → 2s → 4s，最多 3 次）；**业务错误不重试**。
- **注意**：HTTP 超时（`bitget.connect-timeout-ms` / `read-timeout-ms`）必须设。
  默认的 JDK HttpClient 不超时，一旦对端连接半开，本地读会**永久挂起**并把线程和锁一起卡死
  ——2026-10-06 后台打不开、mock 十几小时不结算就是这个原因。

### 5.6 下单被拒：精度 / 余额

参见 [`strategy.md`](strategy.md) 第 10.4 节。核心三条：**向下取整、按乘数对齐、规则从库里读**。

### 5.7 日志说两腿都"已提交"，账户里只有一条腿

- **根因**：只判断了"下单请求是否被受理"，**没有反查实际成交量**。
- **解决**：下单后必须 `order-info` by `clientOid` 取 `cumExecQty`；一腿没成就用更宽缓冲补；
  补不上就回退已成交腿。**只有两腿实际成交量都 > 0 才算成功。**
- **注意**：这是最危险的一类 bug——**日志说没问题，账户里却是裸敞口**。

### 5.8 程序活着但什么都不干（后台打不开、不调仓、不结算）

- **特征**：没有异常、没有熔断、日志停在某个外部请求上。
- **原因**：连接半开导致读永久挂起，持锁线程卡死，定时任务线程池被占满。
- **怎么发现**：看门狗（心跳停摆 > 2.5 小时 → 邮件）。
- **怎么处理**：查线程栈，必要时重启（mock 状态从数据库恢复）。

## 6. 日志归档与清理

### 6.1 为什么需要

`logs/app.out.log` / `app.err.log` **不是 logback 写的**，而是 launchd 把进程的 stdout / stderr
直接重定向过去的（见 `deploy/com.quantification.app.plist`）。launchd 只"打开并追加"，没有任何滚动策略，
所以文件会一直变大——长期跑几个月能到几个 GB，既占磁盘也拖慢 `tail -f` 与排查。

### 6.2 机制（`LogArchiveService`）

| 项 | 取值 | 说明 |
| --- | --- | --- |
| 检查频率 | 每小时 | 只是"醒来看一眼"，不等于每小时归档 |
| 归档节奏 | 每 7 天 | 靠归档目录里最新文件的修改时间判断，**跨重启有效** |
| 尺寸兜底 | 单文件 ≥ 200MB 立即归档 | 不等 7 天，防单文件失控 |
| 最小体积 | 5MB | 太小不归档，避免攒一堆空档 |
| 归档物 | `logs/archive/app.out.log.20261129-193000.gz` | gzip 压缩 |
| 保留期 | 90 天（约 3 个月） | 过期的自动删除 |

**实现方式刻意选的是"复制 + 原地截断"，不是"改名"**：
文件被 launchd 以追加方式持有 fd，改名只是换目录项，fd 仍指向同一个 inode，
后续日志会继续写进那个"已经改名为归档"的文件，新的 `app.out.log` 反而永远不会出现。
所以流程是：内容压进 `.gz` → 再把原文件截断为 0（追加句柄会从新文件末尾继续写）。

**代价**：复制与截断之间有毫秒级窗口，这期间写入的日志会随截断一起丢失。
这是 copytruncate 的固有取舍，换来的是**不用重启程序就能回收日志**。

### 6.3 手工触发（验证用）

```bash
curl -X POST http://localhost:8080/api/admin/maintenance/log-archive
# 返回 {"archived":1,"skipped":1,"pruned":0,"reclaimedBytes":12345678,"note":""}
```

自动归档要等"启动 5 分钟后 + 满 7 天"，所以改完参数或换机器后用这个口子立刻验证
权限、磁盘、压缩是否都正常。判断规则与定时任务**完全一致**（该不该归档由同一个函数决定）。

### 6.4 怎么检查

```bash
du -sh logs logs/archive      # 总占用 / 归档占用
ls -lh logs/archive | tail    # 最近的归档
tail -f logs/app.out.log      # 仍然照旧看实时日志
```

### 6.5 常见疑问

| 现象 | 原因 / 处理 |
| --- | --- |
| 归档了但 `app.out.log` 还是很大 | 截断失败（多为权限）。看日志里的 `日志归档失败`，或手工跑 6.3 |
| 归档目录里出现 `.gz.tmp` | 上次压缩中途崩溃的残留，程序会自动清理（超过 1 天） |
| 一直没归档 | 文件没到 5MB、或距上次归档不满 7 天（看返回的 `skipped` 与 `note`） |
| 归档文件解压是空的 | 原文件本来就空，或复制瞬间文件被截断；检查是否有人手工 `> app.out.log` |

## 7. 告警配置速查

| 通道 | 配置段 | 说明 |
| --- | --- | --- |
| 邮件 | `alert.mail.*` | SMTP 密码在仓库外；同一主题节流 `cooldown-seconds: 300` |
| 瞬时网络失败提醒 | `alert.transient-failures-before-warning: 6` | 不熔断，只提醒 |
| 看门狗 | `alert.watchdog.*` | 独立守护线程，只读内存不碰网络 |
| 负资金费 | `alert.negative-funding.*` | 只发邮件，**不自动平仓** |

邮件服务商换掉只需改 `host` / `port` / `username`；`port=465` 走 SSL，`587` 自动 STARTTLS。

## 8. 部署与发布（Windows 改码 → Mac 运行）

> 跨会话交接用：**代码在 Windows 上改，运行的是 Mac mini**。
> 口令**不入库**（仓库公开），由 owner 提供；其余步骤可原样复制。
> 2026-12-01 A股一期就是按这套流程上线的。
>
> ⚠️ 本节含**内网地址**（Tailscale IP / 主机名），只在本仓库内使用，不要转发到公开渠道；
> **SSH 口令永不写进仓库**，只放在临时 askpass 文件里，用完即删。

### 8.1 拓扑与前提

| 角色 | 是什么 | 关键路径 |
| --- | --- | --- |
| 开发机 | Windows + DSH 工作区 | 仓库 `D:\projects\quantification` |
| 运行机 | Mac mini（arm64，JDK 24.0.2，Maven 3.9.16） | 仓库 `~/IdeaProjects/quantification` |
| 组网 | Tailscale（同一 tailnet） | `100.69.19.17` / `mac-mini.tailf1eb88.ts.net` |

- 运行机由 **launchd** 托管：`com.quantification.app`（应用）、`com.quantification.mysql`、`com.quantification.nosleep`。
- ⚠️ **当前 `com.quantification.app` 跑的是 `local` profile → `quantification_test` 库**
  （启动日志里的 Flyway schema 名可以确认）。要跑生产库得改 plist 的
  `--spring.profiles.active=prod`，**不要改代码**。

### 8.2 连接（Windows → Mac）

Windows 的 ssh 不能从管道读密码，必须用 `SSH_ASKPASS`；多行脚本必须 base64，否则引号/中文会被打散。

```powershell
$m='100.69.19.17'                     # 或 mac-mini.tailf1eb88.ts.net
$ap="$env:TEMP\_askpass.ps1"; $bat="$env:TEMP\_askpass.bat"
Set-Content $ap 'Write-Output "<口令>"' -Encoding ASCII
Set-Content $bat "@echo off`r`npowershell -NoProfile -ExecutionPolicy Bypass -File `"$ap`"" -Encoding ASCII
$env:SSH_ASKPASS=$bat; $env:SSH_ASKPASS_REQUIRE='force'; $env:DISPLAY='localhost:0'

# 单行
& ssh.exe -o PreferredAuthentications=password -o PubkeyAuthentication=no `
  -o KbdInteractiveAuthentication=no -o StrictHostKeyChecking=no -o NumberOfPasswordPrompts=1 `
  "chenwu@$m" "cd ~/IdeaProjects/quantification && git log --oneline -3"

# 多行：base64 之后交给远端 bash
$s=@'
cd /Users/chenwu/IdeaProjects/quantification || exit 1
git status --short
'@
$b=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($s))
& ssh.exe ... "chenwu@$m" "echo $b | base64 -d | bash"

Remove-Item $ap,$bat -Force   # 用完立刻删
```

三个必须记住的坑：

1. `-ExecutionPolicy Bypass` 不能省（默认策略禁止跑 `.ps1`）。
2. 多行脚本里调用 `./mvnw` **一定加 `< /dev/null`**：bash 从管道读脚本，maven 会把后面的行吃掉（踩过）。
3. 口令只写进临时 askpass 文件，**绝不写进仓库/文档**；文件用完即删。

### 8.3 代码怎么到 Mac（bundle + scp）

Windows 上 git 走 ssh 被 DSH 沙箱挡住（`couldn't create signal pipe, Win32 error 5`），**推不了 GitHub**。
所以走 `git bundle` → `scp` → Mac `fetch` → Mac `push`（Mac 有 GitHub 的 key）。

```powershell
# 1) Windows：只打包"Mac 当前 HEAD 之后"的提交（基线用第 2 步查到的 HEAD）
cd D:\projects\quantification
git bundle create D:\projects\.tmp\deploy.bundle <MAC当前HEAD>..feature/astock-monitor
& scp.exe -o PreferredAuthentications=password -o PubkeyAuthentication=no `
  -o StrictHostKeyChecking=no "D:\projects\.tmp\deploy.bundle" "chenwu@100.69.19.17:/tmp/"
```

```bash
# 2) Mac：fetch → 快进 → 打包 → 重启 → 验证 → 推送
cd ~/IdeaProjects/quantification || exit 1
git fetch /tmp/deploy.bundle feature/astock-monitor
git merge --ff-only FETCH_HEAD
./mvnw -B package < /dev/null > /tmp/build.log 2>&1; echo "build_exit=$?"
grep -E "BUILD SUCCESS|BUILD FAILURE|Tests run:" /tmp/build.log | tail -3
launchctl kickstart -k gui/$(id -u)/com.quantification.app
sleep 20
curl -s -o /dev/null -w "HTTP=%{http_code}\n" http://127.0.0.1:8080/
git push origin feature/astock-monitor
```

> - `git bundle` 必须带基线（`A..B`），否则包大得离谱；基线必须是 Mac 已有的提交。
> - Mac 工作区有未提交改动时**先停下问 owner**，不要 `git checkout .` 覆盖。
> - 分支：当前开发分支是 `feature/astock-monitor`。

### 8.4 发布后验证（5 分钟）

| 检查 | 命令 / 位置 | 期望 |
| --- | --- | --- |
| 进程在 | `pgrep -f quantification-1.0-SNAPSHOT.jar` | 有 pid |
| 首页 | `curl -s -o /dev/null -w "%{http_code}" localhost:8080/` | 200 |
| 迁移 | `grep "Migrating schema" logs/app.out.log \| tail -3` | 新版本号已 apply |
| 交易侧接口 | `/api/admin/overview`、`/positions`、`/pnl`、`/params`、`/host`、`/simulation/status`、`/funding-yield` | 全 200 |
| A股接口 | `/api/admin/astock/scan`、`/events`、`/pool`、`/unconfirmed`、`/push-log` | 全 200 |
| A股数据 | `/api/admin/astock/scan` 的 `total` | ≈5200（东财全市场） |
| 手工跑一轮 | `curl -X POST "localhost:8080/api/admin/astock/run?force=true"` | `accepted:true`，日志出现 `A股任务完成` |
| 单只诊断 | `curl "localhost:8080/api/admin/astock/admission?code=600036"` | 返回每条规则 PASS/FAIL/UNCHECKED |

### 8.5 回滚：只能前滚

`V10` 一旦 apply，**回退到旧 jar 会启动失败**（Flyway 会校验"数据库里有、代码里没有"的迁移）。
所以问题只能靠"再发一版"解决。应急手段：`astock.enabled=false` 关掉 A股任务，或
`astock.dry-run=true` 只算不发信 —— 都不需要回滚。

### 8.6 常见问题

| 现象 | 处理 |
| --- | --- |
| 应用起不来 | `tail -100 logs/app.out.log` 看第一条 `ERROR`；配置类漏注解、Bean 找不到都会停在这里 |
| 进程在但端口不通 | 等 20~30 秒（启动含 Flyway + 篮子同步），再确认 `Tomcat started` |
| `git push` 报 access rights | 重试一次（偶发）；仍失败在 Mac 上跑 `ssh -T git@github.com` 验证 key |
| bundle 报 `refusing to create empty bundle` | 基线选错（已经是同一提交），没有要发布的东西 |
| 部署后 A股池子空 | 先看 `/api/admin/astock/admission?code=<候选>`，再用 `run?force=true` 补数据；首轮冷启动约 1 小时 |
