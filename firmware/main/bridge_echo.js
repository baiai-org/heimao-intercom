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
  function mount(root, mode, send) {
    if (!root) return { sync() {} };
    let dirty = false, busy = false, known = false, unit = 'ms';
    let lastStatus = null, lastRgEn = false;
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
          提示：当前模式同时启用了“防回波（发射后接收抑制）”与“伪回波”。固件已隔离伪回波释放不会误触发防回波；但若桥接对接的是自带回波的物理中继台，开启伪回波可能与中继台互相触发乒乓，建议仅在直频手台桥接时启用伪回波。
        </p>
        <p style="font-size:12px;color:var(--dim);line-height:1.5;margin:4px 0">
          仅模拟桥接启用并就绪时生效。收到有效手台信号并松键后等待“延时”，发射纯空白载波“时长”；发完自带 150 ms 消抖防自激，且任何网络来话、手台再发话或本地 PTT 都会立即打断回波优先通联。两种网络模式分别保存。
        </p>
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
    root.addEventListener('input', e => { if (e.target.dataset.be !== 'unit') changed(); });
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
        const value = encode(en, delayMs, durMs);
        busy = true;
        for (const c of root.querySelectorAll('input,select,button')) if (!c.dataset?.collapseKey) c.disabled = true;
        const result = await send(mode === 1 ? 'bridge_echo_p2p' : 'bridge_echo_relay', value);
        if (!result || !result.ok) throw Error((result && result.err) || '保存失败，请重试');
        lastStatus = { en, delay_ms: delayMs, dur_ms: durMs };
        dirty = false;
        message('已保存；' + (en ? '下一次手台收信结束后生效' : '已关闭伪回波'));
      } catch (e) { message(e.message); }
      finally { busy = false; for (const c of root.querySelectorAll('input,select,button')) if (!c.dataset?.collapseKey) c.disabled = !known; }
    };
    const stateMap = { waiting: '等待发回波', keyed: '回波发射中', settle: '消抖保护中' };
    return {
      sync(st) {
        const be = st && st.bridge_echo;
        const c = be && be[mode === 1 ? 'p2p' : 'relay'];
        const rg = st && st.rx_guard && st.rx_guard[mode === 1 ? 'p2p' : 'relay'];
        lastRgEn = !!(rg && rg.en);
        known = !!(be && be.version === 1 && c);
        get('form').hidden = false;
        if (!busy) for (const ctrl of root.querySelectorAll('input,select,button')) if (!ctrl.dataset?.collapseKey) ctrl.disabled = !known;
        const live = st && st.intercom && st.intercom.mode === mode && be && be.state && be.state !== 'idle';
        const text = !known ? (lastStatus ? '状态暂缺 · 保留上次设置' : '当前固件暂不支持伪回波') :
          live ? (stateMap[be.state] || be.state) + (be.remaining_ms ? ' · ' + be.remaining_ms + 'ms' : '') :
          c.en ? ((st.bridge && st.bridge.active && st.intercom && st.intercom.mode === mode ? '已启用 · 待命' : '已启用 · 桥接未就绪') +
            ' (' + c.delay_ms + 'ms / ' + c.dur_ms + 'ms)') : '已关闭';
        get('state').textContent = text;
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
