'use strict';
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const htmlPath = path.join(__dirname, '..', 'firmware', 'main', 'panel_index.html');
const html = fs.readFileSync(htmlPath, 'utf8');

// 1. Verify CSS: light mode optical glass bevel rim + soft surface sheen (no rainbow conic) & crisp peak bead
assert.ok(
  /html\[data-theme="light"\]\s+\.card::before[\s\S]*?mask-composite:\s*exclude;/m.test(html),
  'Light mode optical glass 1.5px bevel rim spotlight (::before with mask-composite: exclude) must exist'
);
assert.ok(
  /html\[data-theme="light"\]\s+\.card::after[\s\S]*?radial-gradient\(/m.test(html) &&
    !/html\[data-theme="light"\]\s+\.card::after[\s\S]*?conic-gradient\(/m.test(html),
  'Light mode surface sheen (::after) must use soft radial-gradient without rainbow conic-gradient'
);
assert.ok(
  /\.seg-meter b\.peak\s*\{[\s\S]*?transition:\s*none;/m.test(html),
  'Peak bead must disable slow CSS transition'
);

// 2. Extract real setSegMeter + rAF decay code from panel_index.html
const m = html.match(/const _segPeaks = \{\};[\s\S]*?function wifiIcon\(/);
assert.ok(m, 'Could not locate setSegMeter block in panel_index.html');
const meterCode = m[0].replace(/function wifiIcon\($/, '');

function createHarness(motion) {
  let now = 1000;
  let rafQueue = [];
  let rafSeq = 1;
  const children = Array.from({ length: 24 }, (_, i) => {
    const c = i < 15 ? 'g' : (i < 20 ? 'y' : 'r');
    return {
      className: '',
      getAttribute: (k) => (k === 'data-c' ? c : null),
    };
  });
  const box = { children };
  const sandbox = {
    $: (id) => (id === 'afMeterSegs' ? box : null),
    document: { documentElement: { dataset: { motion } } },
    performance: { now: () => now },
    Date: { now: () => now },
    requestAnimationFrame: (cb) => {
      const id = rafSeq++;
      rafQueue.push({ id, cb });
      return id;
    },
  };
  vm.runInNewContext(meterCode, sandbox);
  return {
    sandbox,
    box,
    setNow: (t) => { now = t; },
    getNow: () => now,
    pendingRaf: () => rafQueue.length,
    stepFrame: (dtMs) => {
      now += dtMs;
      const batch = rafQueue;
      rafQueue = [];
      for (const item of batch) item.cb(now);
    },
    peakIndex: () => children.findIndex((el) => el.className.includes('peak')),
  };
}

// 3. Standard liquid mode: 24-seg peak hold 140ms + gravity drop <= 720ms
{
  const h = createHarness('standard');
  h.sandbox.setSegMeter('afMeterSegs', 100); // 24 segs
  h.sandbox.setSegMeter('afMeterSegs', 0);   // drops immediately to 0
  assert.strictEqual(h.peakIndex(), 23, 'Peak bead should start at top segment 23');
  assert.strictEqual(h.pendingRaf(), 1, 'rAF loop should be scheduled');

  // At 120ms (within 140ms hold), peak must still hold at 23
  for (let i = 0; i < 7; i++) h.stepFrame(16.67);
  assert.strictEqual(h.peakIndex(), 23, 'Peak should hold during 140ms hold window');

  // Continue stepping 60fps until settled
  let elapsed = 7 * 16.67;
  while (h.pendingRaf() > 0 && elapsed < 1500) {
    h.stepFrame(16.67);
    elapsed += 16.67;
  }
  assert.strictEqual(h.peakIndex(), -1, 'Peak bead should settle to none');
  assert.strictEqual(h.pendingRaf(), 0, 'rAF must auto-stop when settled');
  assert.ok(elapsed >= 550 && elapsed <= 750, `24-seg settle time ${elapsed.toFixed(1)}ms should be crisp (550..750ms)`);

  // Test 12-seg peak drop
  h.sandbox.setSegMeter('afMeterSegs', 50); // 12 segs
  h.sandbox.setSegMeter('afMeterSegs', 0);
  let elapsed12 = 0;
  while (h.pendingRaf() > 0 && elapsed12 < 1000) {
    h.stepFrame(16.67);
    elapsed12 += 16.67;
  }
  assert.ok(elapsed12 >= 380 && elapsed12 <= 560, `12-seg settle time ${elapsed12.toFixed(1)}ms should be ~460ms`);

  // Test mid-fall spike reset
  h.sandbox.setSegMeter('afMeterSegs', 75); // 18 segs
  h.sandbox.setSegMeter('afMeterSegs', 0);
  for (let i = 0; i < 15; i++) h.stepFrame(16.67);
  assert.ok(h.peakIndex() < 17, 'Peak should be falling mid-flight');
  h.sandbox.setSegMeter('afMeterSegs', 100);
  h.sandbox.setSegMeter('afMeterSegs', 0);
  assert.strictEqual(h.peakIndex(), 23, 'New spike must immediately lift peak back to 23');
}

// 4. Reduced motion mode: no rAF loop scheduled, resolves directly on next poll
{
  const h = createHarness('reduced');
  h.sandbox.setSegMeter('afMeterSegs', 100);
  h.sandbox.setSegMeter('afMeterSegs', 0);
  assert.strictEqual(h.pendingRaf(), 0, 'Reduced motion must not schedule rAF');
  h.setNow(h.getNow() + 1000);
  h.sandbox.setSegMeter('afMeterSegs', 0);
  assert.strictEqual(h.peakIndex(), -1, 'Reduced motion must settle directly on next 1Hz poll');
}

console.log('test_vu_peak_and_spotlight.js: ALL PASSED');
