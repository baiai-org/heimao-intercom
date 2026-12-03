'use strict';
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const src = fs.readFileSync(
  path.join(__dirname, '..', 'firmware', 'main', 'bridge_echo.js'),
  'utf8'
);

function createFakeDom() {
  const listeners = {};
  const elements = {};
  const makeEl = (tag) => {
    const el = {
      tagName: tag.toUpperCase(),
      value: '',
      checked: false,
      disabled: false,
      hidden: false,
      textContent: '',
      className: '',
      dataset: {},
      style: {},
      addEventListener(ev, fn) { (listeners[ev] = listeners[ev] || []).push(fn); },
      querySelector(sel) {
        const m = sel.match(/^\[data-be="([^"]+)"\]$/);
        return m ? elements[m[1]] : null;
      },
      querySelectorAll() { return Object.values(elements); },
      set innerHTML(_html) {
        for (const key of ['state','form','enabled','delay','unit','delayPreset','dur','durUnit','durPreset','conflict','last','save','reset','message']) {
          elements[key] = makeEl('input');
          elements[key].dataset.be = key;
        }
        elements.unit.value = 'ms';
      }
    };
    return el;
  };
  const root = makeEl('div');
  return { root, elements, listeners };
}

let now = 100;
const sandbox = { window: {}, performance: {now: () => now} };
vm.runInNewContext(src, sandbox);
const api = sandbox.window.ORLBridgeEcho;
assert.ok(api, 'ORLBridgeEcho exported');

// 1. Parse and range validation (1..5000 ms)
assert.strictEqual(api.parseMs('1', 'ms'), 1);
assert.strictEqual(api.parseMs('5000', 'ms'), 5000);
assert.strictEqual(api.parseMs('0.001', 's'), 1);
assert.strictEqual(api.parseMs('5', 's'), 5000);
assert.strictEqual(api.parseMs('1.25', 's'), 1250);
assert.throws(() => api.parseMs('0', 'ms'), /1–5000/);
assert.throws(() => api.parseMs('5001', 'ms'), /1–5000/);
assert.throws(() => api.parseMs('5.001', 's'), /1–5000/);
assert.throws(() => api.parseMs('-10', 'ms'), /整数毫秒/);
assert.throws(() => api.parseMs('1.2345', 's'), /三位小数/);

// 2. Encode format
assert.strictEqual(api.encode(true, 200, 300), '1,200,300');
assert.strictEqual(api.encode(false, 1, 5000), '0,1,5000');
assert.throws(() => api.encode(true, 0, 300));
assert.throws(() => api.encode(true, 200, 5001));

// 3. Mount, sync, conflict warning, and save for P2P (mode 1) and Relay (mode 2)
(async () => {
  for (const mode of [1, 2]) {
    const sent = [];
    const { root, elements, listeners } = createFakeDom();
    const modeKey = mode === 1 ? 'p2p' : 'relay';
    let legacy = false, readback = null;
    const view = api.mount(root, mode, async (k, v) => {
      sent.push({ k, v });
      const [en, delay_ms, dur_ms] = v.split(',').map(Number);
      return legacy ? {ok: true} : {ok: true, bridge_echo_config: {mode, en, delay_ms, dur_ms}};
    }, async () => readback);

    // Old firmware without bridge_echo
    view.sync({ intercom: { mode }, bridge: { active: 1 } });
    assert.ok(elements.state.textContent.includes('暂不支持'));
    assert.strictEqual(elements.save.disabled, true);

    // New firmware with rx_guard enabled + bridge_echo enabled -> conflict warning visible
    view.sync({
      intercom: { mode },
      bridge: { active: 1 },
      rx_guard: { version: 1, p2p: { en: 1 }, relay: { en: 1 } },
      bridge_echo: {
        version: 1,
        state: 'idle',
        remaining_ms: 0,
        p2p: { en: 1, delay_ms: 250, dur_ms: 400 },
        relay: { en: 1, delay_ms: 350, dur_ms: 500 }
      }
    });
    assert.strictEqual(elements.save.disabled, false);
    assert.strictEqual(elements.enabled.checked, true);
    assert.strictEqual(elements.delay.value, mode === 1 ? '250' : '350');
    assert.strictEqual(elements.dur.value, mode === 1 ? '400' : '500');
    assert.strictEqual(elements.conflict.hidden, false, 'conflict warning shown when both rx_guard and bridge_echo enabled');

    // Unit conversion ms -> s -> ms
    elements.unit.value = 's';
    elements.unit.onchange();
    assert.strictEqual(elements.delay.value, mode === 1 ? '0.250' : '0.350');
    elements.delayPreset.value = '500';
    elements.delayPreset.onchange();
    elements.delay.value = '0.333';
    for (const listen of listeners.input) listen({target: elements.delay});
    assert.strictEqual(elements.delayPreset.value, '');
    elements.delayPreset.value = '500';
    elements.delayPreset.onchange();
    assert.strictEqual(elements.delay.value, '0.500');
    elements.delay.value = '1.5';
    elements.dur.value = '5';
    now += 20;
    await elements.save.onclick();
    assert.strictEqual(sent.length, 1);
    assert.strictEqual(sent[0].k, mode === 1 ? 'bridge_echo_p2p' : 'bridge_echo_relay');
    assert.strictEqual(sent[0].v, '1,1500,5000');
    assert.ok(elements.message.textContent.includes('已保存'));

    const late = {intercom: {mode}, bridge: {active: 1}, bridge_echo: {
      version: 1, state: 'idle', [modeKey]: {en: 1, delay_ms: 200, dur_ms: 300}
    }};
    view.sync(late, now - 5);
    assert.strictEqual(elements.delay.value, '1.500', 'in-flight old status cannot overwrite saved values');
    const guard = {intercom: {mode}, bridge: {active: 1}, rx_guard: {blocked: 4, [modeKey]: {en: 1}},
      bridge_echo: {version: 1, state: 'idle', [modeKey]: {en: 1, delay_ms: 1500, dur_ms: 5000},
        last: {mode, reason: 'rx_guard'}}};
    view.sync(guard, ++now);
    assert.match(elements.state.textContent, /接收保护中/);
    assert.match(elements.last.textContent, /接收抑制跳过/);

    legacy = true;
    readback = late;
    await elements.save.onclick();
    assert.match(elements.message.textContent, /待确认/);
    readback = guard;
    await elements.save.onclick();
    assert.match(elements.message.textContent, /已保存/);

    // Conflict warning hides when rx_guard is disabled
    view.sync({
      intercom: { mode },
      bridge: { active: 1 },
      rx_guard: { version: 1, p2p: { en: 0 }, relay: { en: 0 } },
      bridge_echo: {
        version: 1,
        state: 'keyed',
        remaining_ms: 1200,
        p2p: { en: 1, delay_ms: 1500, dur_ms: 5000 },
        relay: { en: 1, delay_ms: 1500, dur_ms: 5000 }
      }
    });
    assert.strictEqual(elements.conflict.hidden, true);
    assert.ok(elements.state.textContent.includes('回波发射中'));
  }
  console.log('test_bridge_echo_panel: OK');
})().catch((e) => {
  console.error(e);
  process.exit(1);
});
