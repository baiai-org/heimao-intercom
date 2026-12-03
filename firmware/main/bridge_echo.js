/* Analog-bridge pseudo-echo (blank carrier return, 1..5000 ms). */
(() => {
  'use strict';
  function parseMs(text, unit, label = '时间') {
    const s = String(text).trim();
    if (!(unit === 'ms' ? /^\d+$/ : /^\d+(?:\.\d{1,3})?$/).test(s)) {
      throw Error(label + (unit === 'ms' ? '请输入整数毫秒' : '请输入秒数，最多三位小数'));
    }
    const parts = s.split('.');
    const ms = unit === 'ms' ? Number(s) : Number(parts[0]) * 1000 + Number((parts[1] || '').padEnd(3, '0'));
    if (!Number.isSafeInteger(ms) || ms < 1 || ms > 5000) {
      throw Error(label + '须为 1–5000 毫秒（0.001–5 秒）');
    }
    return ms;
  }
  const formatMs = (ms, unit) => unit === 'ms' ? String(ms) : (ms / 1000).toFixed(3);
  function encode(enabled, delayMs, durMs) {
    parseMs(delayMs, 'ms', '回波延时');
    parseMs(durMs, 'ms', '回波时长');
    return [enabled ? 1 : 0, delayMs, durMs].join(',');
  }
  const modeKey = mode => mode === 1 ? 'p2p' : 'relay';
  const sameConfig = (a, b) => a && a.en === b.en && a.delay_ms === b.delay_ms && a.dur_ms === b.dur_ms;
  const clock = () => performance.now();
  const echoResult = {
    waiting: '等待发回波', keyed: '回波发射中', completed: '已发回波',
    rx_guard: '本次因接收抑制跳过', voice_busy: '本次被真实通联取消',
    rf_carrier: '本次因收到新信号取消', context_changed: '本次因桥接状态变化取消',
    disabled: '本次因关闭伪回波取消', cancelled: '本次已取消',
    short_rx: '本次接收太短，跳过回波', rx_aborted: '本次桥接收尾中断，跳过回波'
  };
  function mount(root, mode, send, readStatus) {
    if (!root) return { sync() {} };
    let dirty = false, busy = false, known = false, unit = 'ms';
    let lastStatus = null, lastRgEn = false, savedAfter = 0;
    root.className = 'subcard';
    root.innerHTML = `<div class="subcard-head"><span>模拟桥接伪回波 · 纯空白载波</span><span data-be="state">等待手台状态</span></div>
      <div data-be="form" hidden>
        <label style="display:flex;align-items:center;gap:8px;white-space:normal"><input type="checkbox" data-be="enabled" style="flex:none">启用模拟桥接伪回波（收到手台信号结束后发空白载波回波）</label>
        <div class="row" style="flex-wrap:wrap;margin:8px 0">
          <label>回波延时</label>
          <input data-be="delay" type="number" min="1" max="5000" step="1" inputmode="decimal" style="flex:1 1 88px;min-width:74px;max-width:130px">
          <select data-be="unit" aria-label="伪回波时间单位" style="flex:0 1 78px;min-width:68px"><option value="ms">毫秒</option><option value="s">秒</option></select>
          <select data-be="delayPreset" aria-label="回波延时预设" style="flex:1 1 120px;min-width:108px">
            <option value="">延时预设</option><option value="50">50 ms</option><option value="100">100 ms</option>
            <option value="200">200 ms</option><option value="500">500 ms</option><option value="1000">1 秒</option>
            <option value="2000">2 秒</option><option value="5000">5 秒</option>
          </select>
        </div>
        <div class="row" style="flex-wrap:wrap;margin:6px 0">
          <label>回波时长</label>
          <input data-be="dur" type="number" min="1" max="5000" step="1" inputmode="decimal" style="flex:1 1 88px;min-width:74px;max-width:130px">
          <span data-be="durUnit" style="font-size:12px;color:var(--dim);flex:0 0 auto;min-width:30px">毫秒</span>
          <select data-be="durPreset" aria-label="回波时长预设" style="flex:1 1 120px;min-width:108px">
            <option value="">时长预设</option><option value="50">50 ms</option><option value="150">150 ms</option>
            <option value="300">300 ms</option><option value="500">500 ms</option><option value="1000">1 秒</option>
            <option value="2000">2 秒</option><option value="5000">5 秒</option>
          </select>
        </div>
        <p data-be="conflict" hidden style="font-size:12px;color:var(--amber);line-height:1.5;margin:6px 0">
          同时开启时，回波抑制优先。伪回波释放后进入 150 ms 防自激消抖。
        </p>
        <p style="font-size:12px;color:var(--dim);line-height:1.5;margin:4px 0">
          静噪关闭后开始算延时，等网络尾音收尾后发空白载波。真实通联优先，取消的回波不补发。两种网络模式分别保存。
        </p>
        <p data-be="last" hidden style="font-size:12px;color:var(--dim);line-height:1.5;margin:4px 0"></p>
        <div class="row" style="flex-wrap:wrap;margin-top:8px">
          <button type="button" class="pri" data-be="save">保存伪回波设置</button>
          <button type="button" data-be="reset">撤销未保存修改</button>
          <span data-be="message" role="status" style="font-size:12px"></span>
        </div>
      </div>`;
    const get = name => root.querySelector('[data-be="' + name + '"]');
    const message = text => { get('message').textContent = text; };
    function updateConflict() {
      get('conflict').hidden = !(lastRgEn && get('enabled').checked);
    }
    const changed = () => { dirty = true; message('有未保存修改'); updateConflict(); };
    root.addEventListener('input', e => {
      const name = e.target.dataset.be;
      if (name === 'delay' || name === 'dur') get(name + 'Preset').value = '';
      if (name !== 'unit') changed();
    });
    root.addEventListener('change', e => {
      if (e.target.dataset.be === 'unit' || e.target.dataset.be === 'delayPreset' || e.target.dataset.be === 'durPreset') return;
      changed();
    });
    function fill(c) {
      get('enabled').checked = !!c.en;
      get('delay').value = formatMs(c.delay_ms, unit);
      get('dur').value = formatMs(c.dur_ms, unit);
      get('delayPreset').value = '';
      get('durPreset').value = '';
      updateConflict();
    }
    get('unit').onchange = () => {
      try {
        const d = parseMs(get('delay').value, unit, '回波延时');
        const t = parseMs(get('dur').value, unit, '回波时长');
        unit = get('unit').value;
        const attrs = { min: unit === 'ms' ? '1' : '0.001', max: unit === 'ms' ? '5000' : '5', step: unit === 'ms' ? '1' : '0.001' };
        Object.assign(get('delay'), attrs);
        Object.assign(get('dur'), attrs);
        get('durUnit').textContent = unit === 'ms' ? '毫秒' : '秒';
        get('delay').value = formatMs(d, unit);
        get('dur').value = formatMs(t, unit);
      } catch (e) { get('unit').value = unit; message(e.message); }
    };
    get('delayPreset').onchange = () => {
      if (!get('delayPreset').value) return;
      get('delay').value = formatMs(Number(get('delayPreset').value), unit);
      changed();
    };
    get('durPreset').onchange = () => {
      if (!get('durPreset').value) return;
      get('dur').value = formatMs(Number(get('durPreset').value), unit);
      changed();
    };
    get('reset').onclick = () => {
      if (lastStatus) { fill(lastStatus); dirty = false; message('已恢复为手台保存值'); }
    };
    get('save').onclick = async () => {
      if (!known || busy) return;
      try {
        const delayMs = parseMs(get('delay').value, unit, '回波延时');
        const durMs = parseMs(get('dur').value, unit, '回波时长');
        const en = get('enabled').checked ? 1 : 0;
        const values = { en, delay_ms: delayMs, dur_ms: durMs };
        const value = encode(en, delayMs, durMs);
        busy = true;
        for (const c of root.querySelectorAll('input,select,button')) if (!c.dataset?.collapseKey) c.disabled = true;
        const result = await send('bridge_echo_' + modeKey(mode), value);
        if (!result || !result.ok) throw Error((result && result.err) || '保存失败，请重试');
        const ack = result.bridge_echo_config;
        let confirmed = ack && ack.mode === mode && sameConfig(ack, values);
        if (!ack && readStatus) {
          try {
            const readback = (await readStatus())?.bridge_echo;
            confirmed = readback?.version === 1 && sameConfig(readback[modeKey(mode)], values);
          } catch (_) { /* A lost readback leaves the draft editable. */ }
        }
        if (!confirmed) {
          dirty = true;
          message('手台保存值待确认，请刷新核对');
          return;
        }
        savedAfter = clock();
        lastStatus = values;
        dirty = false;
        fill(values);
        message('已保存；' + (en ? '下一次有效收信结束后生效' : '已关闭伪回波'));
      } catch (e) { message(e.message); }
      finally { busy = false; for (const c of root.querySelectorAll('input,select,button')) if (!c.dataset?.collapseKey) c.disabled = !known; }
    };
    const stateMap = { waiting: '等待发回波', keyed: '回波发射中', settle: '消抖保护中' };
    return {
      sync(st, readAt = clock()) {
        if (readAt < savedAfter) return;
        const be = st && st.bridge_echo;
        const c = be && be[modeKey(mode)];
        const rg = st && st.rx_guard && st.rx_guard[modeKey(mode)];
        lastRgEn = !!(rg && rg.en);
        known = !!(be && be.version === 1 && c);
        get('form').hidden = false;
        if (!busy) for (const ctrl of root.querySelectorAll('input,select,button')) if (!ctrl.dataset?.collapseKey) ctrl.disabled = !known;
        const active = st?.intercom?.mode === mode && st?.bridge?.active;
        const live = active && be?.state && be.state !== 'idle';
        const guarded = active && st?.rx_guard?.blocked > 0;
        const text = !known ? (lastStatus ? '状态暂缺 · 保留上次设置' : '当前固件暂不支持伪回波') :
          c.en && guarded ? '接收保护中 · 伪回波让行' :
          live ? (stateMap[be.state] || be.state) + (be.remaining_ms ? ' · ' + be.remaining_ms + 'ms' : '') :
          c.en ? ((active ? '已启用 · 待命' : '已启用 · 桥接未就绪') +
            ' (' + c.delay_ms + 'ms / ' + c.dur_ms + 'ms)') : '已关闭';
        get('state').textContent = text;
        const event = be?.last;
        const recent = event?.mode === mode ? echoResult[event.reason] : '';
        const details = ['actual_delay_ms', 'actual_duration_ms'].map((key, index) =>
          Number.isInteger(event?.[key]) ? (index ? '载波 ' : '等待 ') + event[key] + ' ms' : '').filter(Boolean);
        get('last').hidden = !recent;
        get('last').textContent = recent ? [recent, ...details].join(' · ') : '';
        window.ORLCollapse?.setMeta?.('bridge_echo_' + mode, text);
        if (known && !busy) {
          lastStatus = c;
          if (!dirty) fill(c); else updateConflict();
        }
      }
    };
  }
  window.ORLBridgeEcho = { parseMs, formatMs, encode, mount };
})();
