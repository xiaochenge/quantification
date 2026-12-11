/* 管理后台前端（免构建版）：Vue3 + Element Plus + ECharts，通过 axios 轮询后端只读接口。 */
const { createApp, ref, onMounted, onBeforeUnmount, nextTick, watch } = Vue;
const { ElMessageBox } = ElementPlus;

const api = axios.create({ baseURL: '' });

const pct = (v) => (v == null ? '-' : (Number(v) * 100).toFixed(2) + '%');
const money = (v) => (v == null ? '-' : Number(v).toFixed(2));
const num = (v, d) => (v == null ? '-' : Number(v).toFixed(d || 4));

const app = createApp({
  setup() {
    const active = ref('overview');
    const loading = ref(false);

    const overview = ref(null);
    const positions = ref([]);
    const candidates = ref([]);
    const orders = ref([]);
    const fills = ref([]);
    const fundingIncome = ref([]);
    const events = ref([]);
    const params = ref([]);
    const curve = ref([]);
    const pnl = ref(null);
    const host = ref(null);
    const hostHistory = ref([]);
    const tradeTab = ref('fills');

    // ============ A股投资池（模块 11，与交易系统零耦合）============
    // 事件是"只追加"的：列表里既可能有未确认（每天推）的，也可能有已确认（静默）的。
    // 「已接收」只对当前这一次状态有效，状态一变会生成新事件、重新每天推。
    const astockEvents = ref([]);
    const astockPool = ref([]);
    // 持仓：只有"真正持有"才停止推送；点"已接收"只是暂停（复推周期后还会再推）
    const astockHoldings = ref([]);
    const astockTab = ref('unconfirmed');
    const astockLoading = ref(false);
    const astockScan = ref(null);
    const astockScanMinYield = ref(4.7);
    const astockScanLoading = ref(false);
    // 分页：一次只取 50 行，页面渲染量从几百行降到几十行（2026-12-11 后台卡顿）
    const astockScanPage = ref(1);
    const astockScanSize = ref(50);
    // 「为什么没进池」弹窗：直接复用诊断接口，把 A~E 每条规则摊开
    const admissionDialog = ref(false);
    const admissionLoading = ref(false);
    const admissionData = ref(null);
    const astockPushLog = ref([]);
    const astockPushDate = ref('');

    async function loadAstock() {
      try {
        const [ev, pool, holds] = await Promise.all([
          api.get('/api/admin/astock/events?limit=200'),
          api.get('/api/admin/astock/pool'),
          api.get('/api/admin/astock/holdings'),
        ]);
        astockEvents.value = ev.data;
        astockPool.value = pool.data;
        astockHoldings.value = holds.data;
      } catch (e) {
        console.error('A股数据刷新失败', e);
      }
    }

    // 未确认事件 = 每天出现在邮件里的那些（后端已把分红/财务类置顶）
    function astockUnconfirmed() {
      return astockEvents.value.filter(r => !r.confirmed);
    }

    // 「已接收」= 我看过了，但不等于买了：让用户自己填"几天后再提醒"，到期会重新推。
    async function ackEvents(ids) {
      if (!ids || !ids.length) return;
      let days;
      try {
        const res = await ElMessageBox.prompt(
          '这几天先不提醒了？到期后这只股票会重新出现在推送里（0 = 明天就再推，最长 365 天）',
          '已接收（共 ' + ids.length + ' 条）',
          {
            inputValue: '7',
            inputPattern: /^\d{1,3}$/,
            inputErrorMessage: '请输入 0~999 之间的整数天数',
            confirmButtonText: '确定',
            cancelButtonText: '取消',
          },
        );
        days = Number(res.value);
      } catch (e) {
        return; // 用户取消
      }
      astockLoading.value = true;
      try {
        await api.post('/api/admin/astock/ack', { ids, days });
        await loadAstock();
      } catch (e) {
        console.error('确认失败', e);
      } finally {
        astockLoading.value = false;
      }
    }

    function ackAllUnconfirmed() {
      ackEvents(astockUnconfirmed().map(r => r.id));
    }

    // 事件的一句话说明：必须一眼看出"是涨了不划算"还是"公司变坏了"
    function astockReason(row) {
      if (row.eventType === 'ENTER') return '入池：' + (row.reasonDetail || '财务通过且股息率达标');
      if (row.reasonType === 'DIVIDEND') return '分红变化：' + (row.reasonDetail || '');
      if (row.reasonType === 'FINANCIAL') return '财务失效 ' + (row.reasonCode || '') + '：' + (row.reasonDetail || '');
      return '股息率跌破：' + (row.reasonDetail || '');
    }

    function astockTagType(row) {
      if (row.reasonType === 'DIVIDEND') return 'danger';
      if (row.reasonType === 'FINANCIAL') return 'warning';
      if (row.eventType === 'ENTER') return 'success';
      return 'info';
    }

    function astockEventText(row) {
      return row.eventType === 'ENTER' ? '入池' : '出池';
    }

    // 持仓列表
    async function loadHoldings() {
      try {
        const res = await api.get('/api/admin/astock/holdings');
        astockHoldings.value = res.data;
      } catch (e) {
        console.error('持仓加载失败', e);
      }
    }

    function isHolding(code) {
      return astockHoldings.value.some(h => h.stockCode === code);
    }

    async function addHolding(row) {
      try {
        await api.post('/api/admin/astock/holding', null, {
          params: { code: row.stockCode, name: row.stockName || row.stockCode },
        });
        await loadHoldings();
      } catch (e) {
        console.error('加入持仓失败', e);
      }
    }

    async function removeHolding(code) {
      try {
        await api.delete('/api/admin/astock/holding', { params: { code } });
        await loadHoldings();
        await loadAstock();
      } catch (e) {
        console.error('移出持仓失败', e);
      }
    }

    // 全市场扫描：行情层是全量的（5000+ 只都算过股息率），财务层只对候选算过
    async function loadScan(minYield, page) {
      if (minYield != null) astockScanMinYield.value = minYield;
      if (page != null) astockScanPage.value = page;
      astockScanLoading.value = true;
      try {
        const res = await api.get('/api/admin/astock/scan', {
          params: {
            'min-yield': astockScanMinYield.value,
            page: astockScanPage.value,
            size: astockScanSize.value,
          },
        });
        astockScan.value = res.data;
      } catch (e) {
        console.error('全市场扫描失败', e);
      } finally {
        astockScanLoading.value = false;
      }
    }

    // 「为什么没进池」：调诊断接口，按 A~E 分组展示
    async function showAdmission(code, name) {
      admissionData.value = null;
      admissionDialog.value = true;
      admissionLoading.value = true;
      try {
        const res = await api.get('/api/admin/astock/admission', { params: { code } });
        admissionData.value = res.data;
      } catch (e) {
        admissionDialog.value = false;
        console.error('诊断接口失败', e);
      } finally {
        admissionLoading.value = false;
      }
    }

    function admissionGroups(data) {
      const groups = { A: [], B: [], C: [], D: [], E: [] };
      (data?.outcomes || []).forEach(o => { (groups[o.group] || (groups[o.group] = [])).push(o); });
      return groups;
    }

    function statusTag(status) {
      return status === 'PASS' ? 'success' : status === 'FAIL' ? 'danger' : 'info';
    }

    // 推送记录：核对"那天推了什么、发成功没有"（批次标记行 eventId=0）
    async function loadPushLog(date) {
      if (date !== undefined) astockPushDate.value = date;
      try {
        const res = await api.get('/api/admin/astock/push-log', {
          params: astockPushDate.value ? { date: astockPushDate.value } : {},
        });
        astockPushLog.value = res.data;
      } catch (e) {
        console.error('推送记录加载失败', e);
      }
    }

    // 候选池单币费率曲线弹窗
    const frDialog = ref(false);
    const frSymbol = ref('');
    const frHistory = ref([]);

    let equityChart = null;
    let frChart = null;
    let hostCpuChart = null;
    let hostMemChart = null;

    async function loadLight() {
      try {
        const [ov, pos, ev, cv, pl, hs] = await Promise.all([
          api.get('/api/admin/overview'),
          api.get('/api/admin/positions'),
          api.get('/api/admin/events?limit=100'),
          api.get('/api/admin/equity-curve?limit=1000'),
          api.get('/api/admin/pnl'),
          api.get('/api/admin/host'),
        ]);
        overview.value = ov.data;
        positions.value = pos.data;
        events.value = ev.data;
        curve.value = cv.data;
        pnl.value = pl.data;
        host.value = hs.data;
        renderEquity();
      } catch (e) {
        console.error('刷新失败', e);
      }
    }

    async function loadHeavy() {
      try {
        const [cd, od, fl, fi, pr, hh] = await Promise.all([
          api.get('/api/admin/candidates'),
          api.get('/api/admin/orders?limit=100'),
          api.get('/api/admin/fills?limit=100'),
          api.get('/api/admin/funding-income?limit=100'),
          api.get('/api/admin/params'),
          api.get('/api/admin/host-history?limit=1000'),
        ]);
        candidates.value = cd.data;
        orders.value = od.data;
        fills.value = fl.data;
        fundingIncome.value = fi.data;
        params.value = pr.data;
        hostHistory.value = hh.data;
        renderHost();
      } catch (e) {
        console.error('刷新失败', e);
      }
    }

    function renderEquity() {
      nextTick(() => {
        const el = document.getElementById('equity-chart');
        if (!el) return;
        // 说明：图表容器写在 v-if 里，切到别的菜单时它会被销毁、切回来会新建一个节点。
        // 旧的 ECharts 实例仍指向已被移除的 DOM，直接 setOption 会画不出来（页面空白），
        // 所以容器一变就销毁重建。
        if (equityChart && equityChart.getDom() !== el) {
          equityChart.dispose();
          equityChart = null;
        }
        if (!equityChart) equityChart = echarts.init(el);
        if (!curve.value || !curve.value.length) return;
        const rows = curve.value.slice().reverse(); // 时间升序
        equityChart.setOption({
          tooltip: { trigger: 'axis' },
          grid: { left: 60, right: 20, top: 20, bottom: 40 },
          xAxis: { type: 'category', data: rows.map(r => (r.sourceTime || '').replace('T', ' ').slice(5, 16)) },
          yAxis: { type: 'value', scale: true },
          series: [{
            name: '总权益', type: 'line', smooth: true, showSymbol: false,
            data: rows.map(r => Number(r.accountEquityUsd)),
            areaStyle: { opacity: 0.08 },
          }],
        });
      });
    }

    // 字节 → 人类可读：小于 1GB 显示 MB，否则显示 GB
    function gb(bytes) {
      if (bytes == null) return '-';
      const b = Number(bytes);
      if (b < 1024 * 1024 * 1024) return (b / 1024 / 1024).toFixed(0) + ' MB';
      return (b / 1024 / 1024 / 1024).toFixed(1) + ' GB';
    }
    function ratioPct(used, total) {
      if (used == null || total == null || Number(total) <= 0) return '-';
      return (Number(used) / Number(total) * 100).toFixed(1) + '%';
    }
    function memPct() { return host.value ? ratioPct(host.value.memUsedBytes, host.value.memTotalBytes) : '-'; }
    function diskPct() { return host.value ? ratioPct(host.value.diskUsedBytes, host.value.diskTotalBytes) : '-'; }

    function renderHost() {
      nextTick(() => {
        const rows = (hostHistory.value || []).slice().reverse(); // 时间升序
        const x = rows.map(r => (r.sampledAt || '').replace('T', ' ').slice(5, 16));

        const cpuEl = document.getElementById('host-cpu-chart');
        if (cpuEl) {
          // 和收益曲线同理：容器在 v-if 里会被销毁重建，实例节点变了要重新初始化
          if (hostCpuChart && hostCpuChart.getDom() !== cpuEl) { hostCpuChart.dispose(); hostCpuChart = null; }
          if (!hostCpuChart) hostCpuChart = echarts.init(cpuEl);
          hostCpuChart.setOption({
            tooltip: { trigger: 'axis' },
            legend: { data: ['整机 CPU', '本进程 CPU'] },
            grid: { left: 50, right: 20, top: 40, bottom: 40 },
            xAxis: { type: 'category', data: x },
            yAxis: { type: 'value', max: 100, axisLabel: { formatter: '{value}%' } },
            series: [
              { name: '整机 CPU', type: 'line', smooth: true, showSymbol: false, data: rows.map(r => r.cpuLoadPct) },
              { name: '本进程 CPU', type: 'line', smooth: true, showSymbol: false, data: rows.map(r => r.processCpuLoadPct) },
            ],
          });
        }

        const memEl = document.getElementById('host-mem-chart');
        if (memEl) {
          if (hostMemChart && hostMemChart.getDom() !== memEl) { hostMemChart.dispose(); hostMemChart = null; }
          if (!hostMemChart) hostMemChart = echarts.init(memEl);
          hostMemChart.setOption({
            tooltip: { trigger: 'axis' },
            legend: { data: ['内存使用率', '磁盘使用率'] },
            grid: { left: 50, right: 20, top: 40, bottom: 40 },
            xAxis: { type: 'category', data: x },
            yAxis: { type: 'value', max: 100, axisLabel: { formatter: '{value}%' } },
            series: [
              { name: '内存使用率', type: 'line', smooth: true, showSymbol: false,
                data: rows.map(r => r.memTotalBytes ? Number((r.memUsedBytes / r.memTotalBytes * 100).toFixed(1)) : null) },
              { name: '磁盘使用率', type: 'line', smooth: true, showSymbol: false,
                data: rows.map(r => r.diskTotalBytes ? Number((r.diskUsedBytes / r.diskTotalBytes * 100).toFixed(1)) : null) },
            ],
          });
        }
      });
    }

    async function showFundingRate(symbol) {
      frSymbol.value = symbol;
      frDialog.value = true;
      try {
        const res = await api.get('/api/admin/funding-rate-history', { params: { symbol, limit: 300 } });
        frHistory.value = res.data;
        nextTick(() => {
          const el = document.getElementById('fr-chart');
          if (!el) return;
          // 弹窗关闭再打开时节点会重建，同样需要重新初始化，否则第二次打开是空白
          if (frChart && frChart.getDom() !== el) {
            frChart.dispose();
            frChart = null;
          }
          if (!frChart) frChart = echarts.init(el);
          const rows = frHistory.value.slice().reverse(); // 时间升序
          frChart.setOption({
            tooltip: { trigger: 'axis' },
            grid: { left: 60, right: 20, top: 20, bottom: 40 },
            xAxis: { type: 'category', data: rows.map(r => (r.fundingTime || '').replace('T', ' ').slice(5, 16)) },
            yAxis: { type: 'value', scale: true },
            series: [{
              name: '资金费率', type: 'line', smooth: false, showSymbol: false,
              data: rows.map(r => Number(r.fundingRate)),
            }],
          });
        });
      } catch (e) {
        console.error(e);
      }
    }

    function levelTag(level) {
      return level === 'ERROR' ? 'danger' : level === 'WARN' ? 'warning' : 'info';
    }

    function statusText() {
      if (!overview.value) return '';
      if (overview.value.halted) return '熔断';
      return overview.value.mockEnabled ? '运行中（自建 mock）' : '运行中';
    }
    function statusType() {
      return overview.value && overview.value.halted ? 'danger' : 'success';
    }

    let lightTimer = null;
    let heavyTimer = null;
    let astockTimer = null;
    onMounted(() => {
      loadLight();
      loadHeavy();
      loadAstock();
      lightTimer = setInterval(loadLight, 10000);
      heavyTimer = setInterval(loadHeavy, 30000);
      // A股数据一天才变一次，1 分钟刷一次足够
      astockTimer = setInterval(loadAstock, 60000);
      window.addEventListener('resize', () => {
        if (equityChart) equityChart.resize();
        if (frChart) frChart.resize();
        if (hostCpuChart) hostCpuChart.resize();
        if (hostMemChart) hostMemChart.resize();
      });
    });
    watch(active, (v) => {
      if (v === 'curve') nextTick(renderEquity);
      if (v === 'host') nextTick(renderHost);
      if (v === 'astock') loadAstock();
      if (v === 'astock-scan') loadScan();
      if (v === 'astock-push') loadPushLog('');
    });
    onBeforeUnmount(() => {
      clearInterval(lightTimer);
      clearInterval(heavyTimer);
      clearInterval(astockTimer);
    });

    return {
      active, loading, overview, positions, candidates, orders, fills, fundingIncome,
      events, params, curve, pnl, host, hostHistory, frDialog, frSymbol, frHistory, tradeTab,
      pct, money, num, gb, memPct, diskPct, showFundingRate, levelTag, statusText, statusType,
      astockEvents, astockPool, astockTab, astockLoading, astockUnconfirmed,
      astockHoldings, loadHoldings, isHolding, addHolding, removeHolding,
      ackEvents, ackAllUnconfirmed, astockReason, astockTagType, astockEventText,
      astockScan, astockScanMinYield, astockScanLoading, astockScanPage, astockScanSize,
      admissionDialog, admissionLoading, admissionData, showAdmission, admissionGroups, statusTag,
      astockPushLog, astockPushDate,
      loadScan, loadPushLog,
    };
  },

  template: `
  <div class="layout">
    <aside class="sidebar">
      <div class="logo">quantification</div>
      <el-menu :default-active="active" @select="(k) => active = k" background-color="#1f2d3d"
               text-color="#cfd8e3" active-text-color="#409eff"
               :default-openeds="['m-funding', 'm-astock', 'm-system']">

        <el-sub-menu index="m-funding">
          <template #title><span>资金费率套利</span></template>
          <el-menu-item index="overview">总览</el-menu-item>
          <el-menu-item index="positions">持仓</el-menu-item>
          <el-menu-item index="candidates">候选池</el-menu-item>
          <el-menu-item index="trades">成交与订单</el-menu-item>
          <el-menu-item index="curve">收益曲线</el-menu-item>
        </el-sub-menu>

        <el-sub-menu index="m-astock">
          <template #title><span>A股投资池</span></template>
          <el-menu-item index="astock">投资池与确认</el-menu-item>
          <el-menu-item index="astock-scan">全市场扫描</el-menu-item>
          <el-menu-item index="astock-push">推送记录</el-menu-item>
        </el-sub-menu>

        <el-sub-menu index="m-system">
          <template #title><span>系统（两个模块共用）</span></template>
          <el-menu-item index="host">机器监控</el-menu-item>
          <el-menu-item index="events">异常与告警</el-menu-item>
          <el-menu-item index="params">当前参数</el-menu-item>
        </el-sub-menu>
      </el-menu>
    </aside>

    <main class="main">
      <!-- 总览 -->
      <div v-if="active === 'overview'">
        <div class="card">
          <div style="display:flex;justify-content:space-between;align-items:center">
            <h3 style="margin:0">总览</h3>
            <el-tag v-if="overview" :type="statusType()">{{ statusText() }}</el-tag>
          </div>
          <el-alert v-if="overview && overview.halted" :title="'已熔断：' + overview.haltReason"
                    type="error" :closable="false" style="margin-top:12px" />
          <div class="metric" style="margin-top:16px">
            <div class="item"><div class="label">账户总权益(USDT)</div><div class="value">{{ money(overview?.accountEquity) }}</div><div class="hint">现金 + 现货市值 + 合约浮盈亏（真实净值）</div></div>
            <div class="item"><div class="label">有效权益(USDT)</div><div class="value">{{ money(overview?.effEquity) }}</div><div class="hint">把现货按折扣率折算后，真正能当保证金的净值</div></div>
            <div class="item"><div class="label">维持保证金率</div><div class="value">{{ pct(overview?.mgnRatio) }}</div><div class="hint">维持保证金 ÷ 有效权益，越接近 100% 越危险</div></div>
            <div class="item"><div class="label">仓位名义价值</div><div class="value">{{ money(overview?.positionValue) }}</div><div class="hint">所有永续空头的名义价值合计</div></div>
            <div class="item"><div class="label">持仓币种数</div><div class="value">{{ overview?.holdingsCount ?? '-' }}</div><div class="hint">当前持有的对冲组合个数</div></div>
            <div class="item"><div class="label">累计资金费</div><div class="value">{{ money(overview?.fundingIncome) }}</div><div class="hint">开跑以来收到的资金费合计（正=赚）</div></div>
            <div class="item"><div class="label">累计手续费</div><div class="value">{{ money(overview?.feeCost) }}</div><div class="hint">开跑以来付出的手续费合计</div></div>
            <div class="item"><div class="label">累计收益率</div><div class="value">{{ pct(overview?.cumulativeReturn) }}</div><div class="hint">当前权益 ÷ 初始资金 − 1</div></div>
            <div class="item"><div class="label">滚动年化</div><div class="value">{{ pct(overview?.rollingAnnualized) }}</div><div class="hint">按净值曲线滚动 30 天折算，跑满 1 天才出数</div></div>
          </div>
          <div style="margin-top:12px;color:#8492a6;font-size:12px">
            订单 {{ overview?.orderCount ?? 0 }} 笔 · 成交 {{ overview?.fillCount ?? 0 }} 笔 ·
            最近净值快照 {{ overview?.lastSnapshotTime ? overview.lastSnapshotTime.replace('T',' ') : '-' }}
          </div>
        </div>
        <div class="card" v-if="pnl">
          <h3 style="margin-top:0">盈亏核算（损耗分解）</h3>
          <div class="metric">
            <div class="item"><div class="label">初始资金</div><div class="value">{{ money(pnl.initialUsdt) }}</div><div class="hint">第一期投入的模拟本金</div></div>
            <div class="item"><div class="label">当前权益</div><div class="value">{{ money(pnl.equity) }}</div><div class="hint">现在的账户总权益</div></div>
            <div class="item"><div class="label">权益变动</div><div class="value">{{ money(pnl.equity - pnl.initialUsdt) }}</div><div class="hint">当前权益 − 初始资金，等于下面各项之和</div></div>
            <div class="item"><div class="label">手续费</div><div class="value" style="color:#e6a23c">−{{ money(pnl.feeCost) }}</div><div class="hint">累计付出的手续费（成本，拖累收益）</div></div>
            <div class="item"><div class="label">资金费</div><div class="value" style="color:#67c23a">+{{ money(pnl.fundingIncome) }}</div><div class="hint">累计收到的资金费（策略的收益来源）</div></div>
            <div class="item"><div class="label">现货已实现</div><div class="value">{{ money(pnl.spotRealized) }}</div><div class="hint">已经平掉的现货腿，赚/亏多少</div></div>
            <div class="item"><div class="label">永续已实现</div><div class="value">{{ money(pnl.perpRealized) }}</div><div class="hint">已经平掉的合约空头，赚/亏多少</div></div>
            <div class="item"><div class="label">未实现</div><div class="value">{{ money(pnl.unrealized) }}</div><div class="hint">当前还持有的仓位浮盈亏（现货浮盈 + 合约浮亏 的净额）</div></div>
            <div class="item"><div class="label">校验残差</div><div class="value">{{ num(pnl.residual, 6) }}</div><div class="hint">权益变动 − 各项之和，应为 0（只差舍入误差）</div></div>
          </div>
          <div style="margin-top:8px;color:#8492a6;font-size:12px">
            恒等式：权益变动 = 资金费 − 手续费 + 现货已实现 + 永续已实现 + 未实现；残差应接近 0。
          </div>
        </div>
      </div>

      <!-- 持仓 -->
      <div v-else-if="active === 'positions'" class="card">
        <h3 style="margin-top:0">持仓</h3>
        <el-table :data="positions" stripe>
          <el-table-column prop="baseCoin" label="币种" width="100" />
          <el-table-column prop="spotQty" label="现货数量"><template #default="s">{{ num(s.row.spotQty,6) }}</template></el-table-column>
          <el-table-column prop="perpQty" label="永续空头"><template #default="s">{{ num(s.row.perpQty,6) }}</template></el-table-column>
          <el-table-column prop="perpAvgPrice" label="空头均价"><template #default="s">{{ num(s.row.perpAvgPrice) }}</template></el-table-column>
          <el-table-column prop="lastPrice" label="最新价"><template #default="s">{{ num(s.row.lastPrice) }}</template></el-table-column>
          <el-table-column prop="unrealisedPnl" label="未实现盈亏"><template #default="s">{{ money(s.row.unrealisedPnl) }}</template></el-table-column>
          <el-table-column prop="fundingIncome" label="累计资金费"><template #default="s">{{ money(s.row.fundingIncome) }}</template></el-table-column>
          <el-table-column prop="feeCost" label="累计手续费"><template #default="s">{{ money(s.row.feeCost) }}</template></el-table-column>
          <el-table-column prop="openedAt" label="开仓时间" width="180"><template #default="s">{{ s.row.openedAt ? s.row.openedAt.replace('T',' ') : '-' }}</template></el-table-column>
        </el-table>
      </div>

      <!-- 候选池 -->
      <div v-else-if="active === 'candidates'" class="card">
        <h3 style="margin-top:0">候选池</h3>
        <el-table :data="candidates" stripe :default-sort="{prop:'netAnnualizedPct', order:'descending'}">
          <el-table-column prop="baseCoin" label="币种" width="100" />
          <el-table-column prop="symbol" label="交易对" width="140" />
          <el-table-column prop="intervalHours" label="周期(h)" width="80" />
          <el-table-column prop="grossAnnualizedPct" label="90天毛年化" sortable><template #default="s">{{ s.row.grossAnnualizedPct }}%</template></el-table-column>
          <el-table-column prop="feeDragPct" label="成本年化" sortable><template #default="s">{{ s.row.feeDragPct }}%</template></el-table-column>
          <el-table-column prop="netAnnualizedPct" label="90天净年化" sortable><template #default="s">{{ s.row.netAnnualizedPct }}%</template></el-table-column>
          <el-table-column prop="discountRate" label="折扣率"><template #default="s">{{ s.row.discountRate ?? '-' }}</template></el-table-column>
          <el-table-column prop="turnover24h" label="24h成交额"><template #default="s">{{ s.row.turnover24h ? money(s.row.turnover24h) : '-' }}</template></el-table-column>
          <el-table-column prop="allNetAnnualizedPct" label="全历史净年化" sortable>
            <template #default="s">
              <span v-if="s.row.allNetAnnualizedPct != null">{{ s.row.allNetAnnualizedPct }}%<span style="color:#8492a6;font-size:12px"> ({{ s.row.allDays }}天)</span></span>
              <span v-else>-</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="120">
            <template #default="s"><el-button size="small" @click="showFundingRate(s.row.symbol)">费率曲线</el-button></template>
          </el-table-column>
        </el-table>
        <el-dialog v-model="frDialog" :title="frSymbol + ' 历史资金费率'" width="70%">
          <div id="fr-chart" style="height:360px"></div>
        </el-dialog>
      </div>

      <!-- 成交与订单 -->
      <div v-else-if="active === 'trades'" class="card">
        <h3 style="margin-top:0">成交与订单</h3>
        <el-tabs v-model="tradeTab">
          <el-tab-pane label="成交明细" name="fills">
            <el-table :data="fills" stripe>
              <el-table-column prop="symbol" label="交易对" width="130" />
              <el-table-column prop="leg" label="腿" width="70" />
              <el-table-column prop="side" label="方向" width="70" />
              <el-table-column prop="tradeSide" label="开/平" width="70" />
              <el-table-column prop="execPrice" label="成交价"><template #default="s">{{ num(s.row.execPrice) }}</template></el-table-column>
              <el-table-column prop="execQty" label="数量"><template #default="s">{{ num(s.row.execQty,6) }}</template></el-table-column>
              <el-table-column prop="execValue" label="金额"><template #default="s">{{ money(s.row.execValue) }}</template></el-table-column>
              <el-table-column prop="fee" label="手续费"><template #default="s">{{ money(s.row.fee) }}</template></el-table-column>
              <el-table-column prop="slippage" label="滑点"><template #default="s">{{ pct(s.row.slippage) }}</template></el-table-column>
              <el-table-column prop="createdTime" label="时间" width="180"><template #default="s">{{ s.row.createdTime ? s.row.createdTime.replace('T',' ') : '-' }}</template></el-table-column>
            </el-table>
          </el-tab-pane>
          <el-tab-pane label="订单" name="orders">
            <el-table :data="orders" stripe>
              <el-table-column prop="symbol" label="交易对" width="130" />
              <el-table-column prop="side" label="方向" width="70" />
              <el-table-column prop="orderType" label="类型" width="80" />
              <el-table-column prop="orderStatus" label="状态" width="100">
                <template #default="s">
                  <el-tag :type="s.row.orderStatus==='filled' ? 'success' : s.row.orderStatus==='rejected' ? 'danger' : 'info'">{{ s.row.orderStatus }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="qty" label="委托量"><template #default="s">{{ num(s.row.qty,6) }}</template></el-table-column>
              <el-table-column prop="cumExecQty" label="成交量"><template #default="s">{{ num(s.row.cumExecQty,6) }}</template></el-table-column>
              <el-table-column prop="avgPrice" label="均价"><template #default="s">{{ num(s.row.avgPrice) }}</template></el-table-column>
              <el-table-column prop="rejectReason" label="拒绝原因" min-width="160"><template #default="s">{{ s.row.rejectReason || '' }}</template></el-table-column>
              <el-table-column prop="exchangeCreatedTime" label="时间" width="180"><template #default="s">{{ s.row.exchangeCreatedTime ? s.row.exchangeCreatedTime.replace('T',' ') : '-' }}</template></el-table-column>
            </el-table>
          </el-tab-pane>
          <el-tab-pane label="资金费" name="funding">
            <el-table :data="fundingIncome" stripe>
              <el-table-column prop="symbol" label="交易对" width="130" />
              <el-table-column prop="settlementTime" label="结算时间" width="180"><template #default="s">{{ s.row.settlementTime ? s.row.settlementTime.replace('T',' ') : '-' }}</template></el-table-column>
              <el-table-column prop="fundingRate" label="费率"><template #default="s">{{ num(s.row.fundingRate,8) }}</template></el-table-column>
              <el-table-column prop="positionQty" label="仓位"><template #default="s">{{ num(s.row.positionQty,4) }}</template></el-table-column>
              <el-table-column prop="fundingAmount" label="入账(USDT)"><template #default="s">{{ money(s.row.fundingAmount) }}</template></el-table-column>
            </el-table>
          </el-tab-pane>
        </el-tabs>
      </div>

      <!-- 收益曲线 -->
      <div v-else-if="active === 'curve'" class="card">
        <h3 style="margin-top:0">收益曲线（模拟净值）</h3>
        <div id="equity-chart" class="chart"></div>
      </div>

      <!-- A股投资池（模块 11）：本模块唯一的写操作「已接收」在这里 -->
      <div v-else-if="active === 'astock'">
        <div class="card">
          <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px">
            <h3 style="margin:0">A股投资池
              <span style="color:#8492a6;font-size:12px;font-weight:400">每交易日 12:00 用 11:30 收盘价计算并推送</span>
            </h3>
            <div>
              <el-tag style="margin-right:8px">在池 {{ astockPool.length }} 只</el-tag>
              <el-tag type="warning" style="margin-right:8px">未确认 {{ astockUnconfirmed().length }} 条</el-tag>
              <el-button size="small" type="primary" :loading="astockLoading"
                         :disabled="!astockUnconfirmed().length" @click="ackAllUnconfirmed">全部已接收…</el-button>
            </div>
          </div>
          <div style="margin-top:8px;color:#8492a6;font-size:12px;line-height:1.6">
            入池 = 财务准入通过 <b>且</b> 股息率 ≥ 5.0%；出池门槛 4.7%（滞回，防边界抖动）。
            分红变化 / 财务失效两类事件排在前面 —— 它们必须当天看。<br/>
            「已接收」= 我知道了，<b>不等于我买了</b>：确认后该股不再推送（即使股息率涨到 8%）；
            但它状态一变（出池 / 再入池）会生成新事件、重新每天推，<b>不存在永久静默</b>。<br/>
            本页只做筛选、<b>不下单</b>：财务准入通过 ≠ 可以买，最终判断由人工 / 另一个 agent 负责。
          </div>
        </div>

        <div class="card">
          <el-tabs v-model="astockTab">
            <el-tab-pane label="待处理（未确认）" name="unconfirmed">
              <el-table :data="astockUnconfirmed()" stripe empty-text="没有待处理事件（都确认过了）">
                <el-table-column label="时间" width="140">
                  <template #default="s">{{ s.row.eventTime ? s.row.eventTime.replace('T',' ').slice(0,16) : '-' }}</template>
                </el-table-column>
                <el-table-column prop="stockCode" label="代码" width="90" />
                <el-table-column prop="stockName" label="名称" width="120" />
                <el-table-column label="事件" width="90">
                  <template #default="s"><el-tag :type="astockTagType(s.row)">{{ astockEventText(s.row) }}</el-tag></template>
                </el-table-column>
                <el-table-column label="原因" min-width="320">
                  <template #default="s">{{ astockReason(s.row) }}</template>
                </el-table-column>
                <el-table-column label="股息率" width="100">
                  <template #default="s">{{ s.row.dividendYield != null ? s.row.dividendYield + '%' : '-' }}</template>
                </el-table-column>
                <el-table-column label="11:30" width="90">
                  <template #default="s">{{ s.row.price != null ? s.row.price : '-' }}</template>
                </el-table-column>
                <el-table-column label="操作" width="100" fixed="right">
                  <template #default="s">
                    <el-button size="small" type="primary" @click="ackEvents([s.row.id])">已接收</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </el-tab-pane>

            <el-tab-pane :label="'当前在池 ' + astockPool.length" name="pool">
              <el-table :data="astockPool" stripe empty-text="池子为空（还没到 12:00 跑过，或今天没有符合条件的股票）">
                <el-table-column prop="stockCode" label="代码" width="90" />
                <el-table-column prop="stockName" label="名称" width="120" />
                <el-table-column label="入池时间" width="150">
                  <template #default="s">{{ s.row.eventTime ? s.row.eventTime.replace('T',' ').slice(0,16) : '-' }}</template>
                </el-table-column>
                <el-table-column label="入池时股息率" width="130">
                  <template #default="s">{{ s.row.dividendYield != null ? s.row.dividendYield + '%' : '-' }}</template>
                </el-table-column>
                <el-table-column label="入池价" width="100">
                  <template #default="s">{{ s.row.price != null ? s.row.price : '-' }}</template>
                </el-table-column>
                <el-table-column label="说明" min-width="240">
                  <template #default="s">{{ astockReason(s.row) }}</template>
                </el-table-column>
                <el-table-column label="持仓" width="120" fixed="right">
                  <template #default="s">
                    <el-tag v-if="isHolding(s.row.stockCode)" type="success" size="small">已持仓·不推</el-tag>
                    <el-button v-else link type="primary" size="small" @click="addHolding(s.row)">加入持仓</el-button>
                  </template>
                </el-table-column>
              </el-table>
              <el-alert type="info" :closable="false" style="margin-top:12px"
                title="「已接收」只是暂停，不是永久静默"
                description="点已接收后，这只股票会在 7 天后重新出现在推送里（提醒你再看看）；真的买入了就点「加入持仓」，持仓期间不再推送。移出持仓后会自动回到推送队列。" />
            </el-tab-pane>

            <el-tab-pane :label="'持仓 ' + astockHoldings.length" name="holding">
              <el-table :data="astockHoldings" stripe empty-text="还没有持仓（在池子页点「加入持仓」）">
                <el-table-column prop="stockCode" label="代码" width="100" />
                <el-table-column prop="stockName" label="名称" width="140" />
                <el-table-column label="加入时间" width="180">
                  <template #default="s">{{ s.row.addedAt ? s.row.addedAt.replace('T',' ').slice(0,16) : '-' }}</template>
                </el-table-column>
                <el-table-column prop="note" label="备注" min-width="200">
                  <template #default="s">{{ s.row.note || '-' }}</template>
                </el-table-column>
                <el-table-column label="操作" width="140">
                  <template #default="s">
                    <el-button link type="danger" size="small" @click="removeHolding(s.row.stockCode)">移出持仓</el-button>
                  </template>
                </el-table-column>
              </el-table>
              <el-alert type="info" :closable="false" style="margin-top:12px"
                title="移出持仓 = 重新开始推送"
                description="移出后这只股票的最新事件会被重置为未确认，下一轮运行会重新推给你（不用等 7 天）。" />
            </el-tab-pane>

            <el-tab-pane label="全部事件" name="all">
              <el-table :data="astockEvents" stripe empty-text="还没有任何事件（12:00 跑过一轮之后才会有）">
                <el-table-column label="时间" width="140">
                  <template #default="s">{{ s.row.eventTime ? s.row.eventTime.replace('T',' ').slice(0,16) : '-' }}</template>
                </el-table-column>
                <el-table-column prop="stockCode" label="代码" width="90" />
                <el-table-column prop="stockName" label="名称" width="120" />
                <el-table-column label="事件" width="90">
                  <template #default="s"><el-tag :type="astockTagType(s.row)">{{ astockEventText(s.row) }}</el-tag></template>
                </el-table-column>
                <el-table-column label="原因" min-width="320">
                  <template #default="s">{{ astockReason(s.row) }}</template>
                </el-table-column>
                <el-table-column label="股息率" width="100">
                  <template #default="s">{{ s.row.dividendYield != null ? s.row.dividendYield + '%' : '-' }}</template>
                </el-table-column>
                <el-table-column label="状态" width="100">
                  <template #default="s">
                    <el-tag :type="s.row.confirmed ? 'info' : 'warning'">{{ s.row.confirmed ? '已接收' : '待处理' }}</el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </el-tab-pane>
          </el-tabs>
        </div>
      </div>

      <!-- A股：全市场扫描（行情层全量、财务层按需） -->
      <div v-else-if="active === 'astock-scan'">
        <div class="card">
          <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px">
            <h3 style="margin:0">全市场扫描
              <span style="color:#8492a6;font-size:12px;font-weight:400">每交易日 11:30 快照，按股息率降序</span>
            </h3>
            <div>
              <el-select v-model="astockScanMinYield" size="small" style="width:170px;margin-right:8px"
                         @change="loadScan(null, 1)">
                <el-option :value="0" label="全部分红股" />
                <el-option :value="3" label="股息率 ≥ 3%" />
                <el-option :value="4.7" label="≥ 4.7%（出池线）" />
                <el-option :value="5" label="≥ 5%（入池线）" />
                <el-option :value="6" label="≥ 6%" />
              </el-select>
              <el-button size="small" :loading="astockScanLoading" @click="loadScan()">刷新</el-button>
            </div>
          </div>

          <div class="metric" style="margin-top:12px">
            <div class="item"><div class="label">当日行情覆盖</div><div class="value">{{ astockScan?.total ?? '-' }}</div>
              <div class="hint">全市场个股数（停牌无价的不算）</div></div>
            <div class="item"><div class="label">有可用分红</div><div class="value">{{ astockScan?.withDividend ?? '-' }}</div>
              <div class="hint">能算出股息率的只数，其余是没分红或分红记录缺失</div></div>
            <div class="item"><div class="label">股息率 ≥ 4.7%</div><div class="value">{{ astockScan?.atLeastExit ?? '-' }}</div>
              <div class="hint">已跌破就不再留在池里（出池线）</div></div>
            <div class="item"><div class="label">股息率 ≥ 5%</div><div class="value">{{ astockScan?.atLeastEntry ?? '-' }}</div>
              <div class="hint">"可能入池"的池子大小；能否真进池看财务准入</div></div>
            <div class="item"><div class="label">交易日</div><div class="value" style="font-size:16px">{{ astockScan?.tradeDate || '-' }}</div>
              <div class="hint">库里最近一天有 11:30 行情的数据</div></div>
          </div>

          <el-alert type="info" :closable="false" style="margin-top:12px"
            title="这张表是「行情层全市场」，不是「全市场财务筛选结果」"
            description="5000+ 只都拉了行情、都算了股息率；但财务准入只对候选（股息率 ≥ 4.7% 或在池）按需拉取过。所以高股息却没进池，可能是财务没过，也可能只是还没评估——这正是设计 3.1 的口径：财务准入是闸门，股息率只是触发器。" />
        </div>

        <div class="card">
          <el-table :data="astockScan?.rows || []" stripe size="small" style="width:100%"
                      empty-text="还没有行情数据（要等 12:00 任务跑过一轮，或库里没有任何 astock_quote 记录）">
            <el-table-column prop="stockCode" label="代码" width="82" fixed />
            <el-table-column prop="stockName" label="名称" width="96" fixed />
            <el-table-column label="11:30 价" width="90">
              <template #default="s">{{ s.row.close != null ? Number(s.row.close).toFixed(2) : '-' }}</template>
            </el-table-column>
            <el-table-column label="股息率" width="92" sortable>
              <template #default="s"><b style="color:#e6a23c">{{ s.row.dividendYield != null ? Number(s.row.dividendYield).toFixed(2) + '%' : '-' }}</b></template>
            </el-table-column>
            <el-table-column label="DPS" width="76">
              <template #default="s">{{ s.row.dpsUsed != null ? Number(s.row.dpsUsed).toFixed(3) : '-' }}
                <span style="color:#c0c4cc;font-size:11px">元</span></template>
            </el-table-column>
            <el-table-column label="分红率" width="86">
              <template #default="s">{{ s.row.payoutPct != null ? Number(s.row.payoutPct).toFixed(1) + '%' : '-' }}</template>
            </el-table-column>
            <el-table-column label="ROE" width="76">
              <template #default="s">{{ s.row.roe != null ? Number(s.row.roe).toFixed(2) + '%' : '-' }}</template>
            </el-table-column>
            <el-table-column label="毛利率" width="84">
              <template #default="s">{{ s.row.grossMargin != null ? Number(s.row.grossMargin).toFixed(2) + '%' : '-' }}</template>
            </el-table-column>
            <el-table-column label="资产负债率" width="100">
              <template #default="s">{{ s.row.debtRatio != null ? Number(s.row.debtRatio).toFixed(2) + '%' : '-' }}</template>
            </el-table-column>
            <el-table-column label="净利同比" width="92">
              <template #default="s">
                <span :style="{color: s.row.netProfitYoy >= 0 ? '#67c23a' : '#f56c6c'}">
                  {{ s.row.netProfitYoy != null ? (Number(s.row.netProfitYoy) > 0 ? '+' : '') + Number(s.row.netProfitYoy).toFixed(2) + '%' : '-' }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="营收同比" width="92">
              <template #default="s">{{ s.row.revenueYoy != null ? Number(s.row.revenueYoy).toFixed(2) + '%' : '-' }}</template>
            </el-table-column>
            <el-table-column label="最新报告期" width="104">
              <template #default="s">{{ s.row.reportPeriod || '-' }}</template>
            </el-table-column>
            <el-table-column label="最近分红" width="150">
              <template #default="s">
                <span v-if="s.row.lastExDate">
                  {{ s.row.lastExDate }}
                  <span style="color:#8492a6">· {{ Number(s.row.lastDpsPer10).toFixed(2) }} 元/10股</span>
                </span>
                <span v-else style="color:#c0c4cc">-</span>
              </template>
            </el-table-column>
            <el-table-column label="总市值" width="92">
              <template #default="s">
                {{ s.row.totalMarketCap != null ? (Number(s.row.totalMarketCap) / 100000000).toFixed(0) + ' 亿' : '-' }}
              </template>
            </el-table-column>
            <el-table-column label="状态" width="96" fixed="right">
              <template #default="s">
                <el-tag v-if="s.row.inPool === 1" type="success" size="small">在池</el-tag>
                <el-tag v-else-if="s.row.isSt === 1" type="danger" size="small">ST</el-tag>
                <span v-else style="color:#c0c4cc">-</span>
              </template>
            </el-table-column>
            <el-table-column label="明细" width="72" fixed="right">
              <template #default="s">
                <el-button link type="primary" size="small" @click="showAdmission(s.row.stockCode, s.row.stockName)">查看</el-button>
              </template>
            </el-table-column>
          </el-table>
          <div style="display:flex;justify-content:space-between;align-items:center;margin-top:12px;flex-wrap:wrap;gap:8px">
            <span style="color:#8492a6;font-size:12px">
              共 {{ astockScan?.matched ?? 0 }} 只符合股息率条件，当前第 {{ astockScan?.page ?? 1 }} 页
            </span>
            <el-pagination background
                           layout="sizes, prev, pager, next, jumper"
                           :total="astockScan?.matched || 0"
                           :page-size="astockScanSize"
                           :current-page="astockScanPage"
                           :page-sizes="[20, 50, 100, 200]"
                           @current-change="p => loadScan(null, p)"
                           @size-change="s => { astockScanSize = s; loadScan(null, 1); }" />
          </div>
        </div>

        <el-dialog v-model="admissionDialog" width="780px"
                   :title="(admissionData?.stockName || '') + ' 财务准入明细（为什么没进池）'">
          <div v-loading="admissionLoading" style="min-height:120px">
            <div v-if="admissionData" style="margin-bottom:10px;color:#606266">
              股息率
              <b>{{ admissionData.dividendYield != null ? Number(admissionData.dividendYield).toFixed(2) + '%' : '-' }}</b>
              · 价格 {{ admissionData.price != null ? Number(admissionData.price).toFixed(2) : '-' }}
              · 结论
              <el-tag :type="admissionData.pass ? 'success' : 'danger'" size="small">
                {{ admissionData.pass ? '财务准入通过' : '未通过' }}
              </el-tag>
              <span v-if="!admissionData.evaluated" style="color:#e6a23c">（库里没有财务快照，未评估）</span>
            </div>
            <div v-if="admissionData && admissionData.failedDetail"
                 style="color:#f56c6c;margin-bottom:10px">卡在：{{ admissionData.failedDetail }}</div>
            <div v-for="(items, group) in admissionGroups(admissionData)" :key="group">
              <div v-if="items.length" style="margin:12px 0 6px;font-weight:600">{{ group }} 组</div>
              <div v-for="o in items" :key="o.code"
                   style="display:flex;gap:8px;padding:3px 0;font-size:13px;align-items:flex-start">
                <el-tag :type="statusTag(o.status)" size="small" style="width:80px;flex:none">{{ o.status }}</el-tag>
                <span style="width:200px;flex:none;color:#606266">{{ o.code }}</span>
                <span style="color:#303133">{{ o.detail }}</span>
              </div>
            </div>
          </div>
        </el-dialog>
      </div>

      <!-- A股：推送记录 -->
      <div v-else-if="active === 'astock-push'" class="card">
        <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px">
          <h3 style="margin:0">推送记录
            <span style="color:#8492a6;font-size:12px;font-weight:400">核对"那天推了什么、发成功没有"</span>
          </h3>
          <div>
            <el-date-picker v-model="astockPushDate" type="date" size="small" value-format="YYYY-MM-DD"
                            placeholder="默认今天" style="width:150px;margin-right:8px" @change="loadPushLog()" />
            <el-button size="small" @click="loadPushLog()">刷新</el-button>
          </div>
        </div>
        <div style="margin-top:8px;color:#8492a6;font-size:12px">
          批次标记行（事件ID=0）代表这一批已经发过；同一天重跑不会重复发信。
          发送失败（FAILED）不算"发过"，当天重跑会补发。
        </div>
        <el-table :data="astockPushLog" stripe style="margin-top:8px"
                  empty-text="这一天没有推送记录（非交易日、或 12:00 还没跑）">
          <el-table-column prop="pushDate" label="日期" width="120" />
          <el-table-column prop="pushTime" label="时点" width="90" />
          <el-table-column prop="stockCode" label="股票" width="100" />
          <el-table-column prop="eventId" label="事件ID" width="90" />
          <el-table-column label="状态" width="110">
            <template #default="s">
              <el-tag :type="s.row.sendStatus === 'SUCCESS' ? 'success'
                             : s.row.sendStatus === 'FAILED' ? 'danger' : 'info'">{{ s.row.sendStatus }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="发送时间" width="170">
            <template #default="s">{{ s.row.sentAt ? s.row.sentAt.replace('T',' ').slice(0,19) : '-' }}</template>
          </el-table-column>
          <el-table-column prop="failReason" label="失败原因" min-width="200" />
        </el-table>
      </div>

      <!-- 异常与告警 -->
      <div v-else-if="active === 'events'" class="card">
        <h3 style="margin-top:0">异常与告警</h3>
        <el-table :data="events" stripe>
          <el-table-column prop="createdAt" label="时间" width="180"><template #default="s">{{ s.row.createdAt ? s.row.createdAt.replace('T',' ') : '-' }}</template></el-table-column>
          <el-table-column prop="level" label="级别" width="90">
            <template #default="s"><el-tag :type="levelTag(s.row.level)">{{ s.row.level }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="type" label="类型" width="110" />
          <el-table-column prop="title" label="标题" min-width="200" />
          <el-table-column prop="detail" label="详情" min-width="260" />
        </el-table>
      </div>

      <!-- 机器监控 -->
      <div v-else-if="active === 'host'">
        <div class="card">
          <h3 style="margin-top:0">机器监控（当前）</h3>
          <div class="metric">
            <div class="item"><div class="label">整机 CPU</div><div class="value">{{ host?.cpuLoadPct != null ? host.cpuLoadPct + '%' : '-' }}</div></div>
            <div class="item"><div class="label">本进程 CPU</div><div class="value">{{ host?.processCpuLoadPct != null ? host.processCpuLoadPct + '%' : '-' }}</div></div>
            <div class="item"><div class="label">CPU 核数</div><div class="value">{{ host?.cpuCores ?? '-' }}</div></div>
            <div class="item"><div class="label">负载(1分钟)</div><div class="value">{{ host?.loadAverage ?? '-' }}</div></div>
            <div class="item"><div class="label">内存</div><div class="value">{{ gb(host?.memUsedBytes) }} / {{ gb(host?.memTotalBytes) }}</div></div>
            <div class="item"><div class="label">内存使用率</div><div class="value">{{ memPct() }}</div></div>
            <div class="item"><div class="label">磁盘</div><div class="value">{{ gb(host?.diskUsedBytes) }} / {{ gb(host?.diskTotalBytes) }}</div></div>
            <div class="item"><div class="label">磁盘使用率</div><div class="value">{{ diskPct() }}</div></div>
            <div class="item"><div class="label">JVM 堆</div><div class="value">{{ gb(host?.heapUsedBytes) }} / {{ gb(host?.heapMaxBytes) }}</div></div>
            <div class="item"><div class="label">交换区已用</div><div class="value">{{ gb(host?.swapUsedBytes) }}</div></div>
          </div>
          <div style="margin-top:8px;color:#8492a6;font-size:12px">
            说明：macOS 会把空闲内存拿去做文件缓存，所以"内存使用率"接近 100% 属正常；判断内存是否吃紧看"交换区已用"是否持续增长。
            功耗无法在 macOS 上以普通权限读取（需要 root 的 powermetrics），这里用 CPU 使用率与负载作为代理指标。
          </div>
        </div>
        <div class="card">
          <h4 style="margin-top:0">CPU 使用率历史（%）</h4>
          <div id="host-cpu-chart" class="chart"></div>
        </div>
        <div class="card">
          <h4 style="margin-top:0">内存 / 磁盘 使用率历史（%）</h4>
          <div id="host-mem-chart" class="chart"></div>
        </div>
      </div>

      <!-- 当前参数 -->
      <div v-else-if="active === 'params'" class="card">
        <h3 style="margin-top:0">当前参数（只读）</h3>
        <el-table :data="params" stripe>
          <el-table-column prop="label" label="名称" width="180" />
          <el-table-column prop="key" label="配置项" min-width="220" />
          <el-table-column prop="value" label="当前值" width="170" />
          <el-table-column prop="note" label="说明" min-width="280" />
        </el-table>
      </div>
    </main>
  </div>
  `,
});

app.use(ElementPlus);
app.mount('#app');
