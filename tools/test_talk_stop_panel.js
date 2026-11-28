/* Actual handset-microphone controls with in-memory HTTP replies only. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const html = fs.readFileSync(path.join(__dirname, '../firmware/main/panel_index.html'), 'utf8');
const controls = html.slice(html.indexOf('let txOn = false'), html.indexOf("document.querySelectorAll('#ixSeg button').forEach"));
const release = html.slice(html.indexOf('async function release(){'), html.indexOf('async function change(id)'));
const elements = new Map();
const requests = [], replies = [], logs = [];
const context = vm.createContext({
  $: id => {
    if (!elements.has(id)) elements.set(id, {});
    return elements.get(id);
  },
  document: {querySelectorAll: () => []},
  window: {_st: {intercom: {mode: 0}}},
  SDR: {}, notice: {}, retry: {}, AbortController, setTimeout, clearTimeout,
  showSub() {}, setPttLabel(el, text) { el.textContent = text; },
  refresh() {}, refreshMeter() {}, log: msg => logs.push(msg),
  fetch: async (input, options = {}) => {
    const url = new URL(input, 'https://example.invalid');
    requests.push({on: url.searchParams.get('on'), tx: url.searchParams.get('tx'), boot: url.searchParams.get('boot_id'), options});
    const next = await replies.shift();
    if (next instanceof Error) throw next;
    assert(next, 'unexpected call');
    return {ok: next.status === 200, status: next.status, json: async () => next.body};
  }
});
vm.runInContext(controls + '\n' + release, context);
const state = expr => vm.runInContext(expr, context);
const reply = (status, body) => replies.push({status, body});
async function run() {
  const initialEpoch = state('talkEpoch');
  let resolveStart;
  replies.push(new Promise(resolve => { resolveStart = resolve; }));
  const starting = context.toggleTalk();
  assert.equal(context.observeHandsetTalk({ptt:'IDLE'}, initialEpoch), false, 'ignore polls during startup');
  assert.equal(await context.release(), false, 'late startup response holds navigation');
  await context.toggleTalk();
  assert.equal(requests.length, 1, 'another click during startup never replays ON');
  resolveStart({status:200, body:{ok:true, tx:25, seconds:30, boot_id:'12345678'}});
  await starting;
  assert.equal(context.observeHandsetTalk({ptt:'IDLE'}, initialEpoch), false);
  assert.equal(state('txOn'), true);
  reply(409, {ok:false, err:'device mutation in progress'});
  await context.toggleTalk();
  assert.equal(state('txOn'), true, 'a rejected OFF must retain ownership and the next OFF action');
  assert.equal(state('talkToken'), 25);
  assert.match(elements.get('txBtn').textContent, /重试/);
  replies.push(Error('connection lost'));
  assert.equal(await context.release(), false, 'navigation cannot pass an unconfirmed OFF');
  reply(200, {ok:true});
  assert.equal(await context.release(), true);
  assert.deepEqual(requests.map(r => [r.on, r.tx]), [['1',null],['0','25'],['0','25'],['0','25']]);
  assert(requests.slice(1).every(r => r.boot === '12345678'));
  assert.equal(state('txOn'), false);
  console.log('PASS: rejected and lost OFF retain token, both controls retry OFF, successful OFF permits navigation');

  const sample = (ptt, fields = {}) => context.observeHandsetTalk({ptt, ...fields}, state('talkEpoch'));
  sample('TX');
  await context.toggleTalk();
  assert.equal(requests.length, 4, 'a non-owned or still-releasing talk cannot be started/stopped');
  sample('IDLE');
  reply(200, {ok:true, tx:26, seconds:30, boot_id:'12345678'});
  await context.toggleTalk();
  const startedEpoch = state('talkEpoch');
  reply(503, {ok:false, err:'busy'});
  await context.toggleTalk();
  assert.equal(context.observeHandsetTalk({ptt:'IDLE'}, startedEpoch), false);
  assert.equal(state('talkToken'), 26);
  sample('IDLE', {talk_limit_tx:26});
  assert.equal(state('txOn'), false);
  assert(logs.includes('已达发射超时'));
  assert.equal(await context.release(), true);
  assert.equal(requests.length, 6, 'after a confirmed natural end navigation sends no more PTT requests');
  console.log('PASS: stale IDLE cannot erase a new or pending turn; a fresh natural timeout ends it');

  reply(200, {ok:true, tx:27, seconds:30, boot_id:'12345678'});
  await context.toggleTalk();
  reply(200, {ok:false, ended:true, tx:28});
  assert.equal(await context.release(), false, 'ended for a different token must not clear ownership');
  assert.equal(state('talkToken'), 27);
  reply(200, {ok:false, ended:true, tx:27});
  assert.equal(await context.release(), true);
  sample('IDLE');
  reply(200, {ok:true, tx:28, seconds:30, boot_id:'12345678'});
  await context.toggleTalk();
  sample('TX', {boot_id:'deadbeef'});
  assert.equal(state('txOn'), false, 'a new board boot invalidates the old owner even while TX');
  const before = requests.length;
  await context.toggleTalk();
  assert.equal(requests.length, before);
  console.log('PASS: non-owner requests suppressed, ended must match token, another boot invalidates ownership');

  sample('IDLE');
  reply(200, {ok:true, tx:1, seconds:30});
  await context.toggleTalk();
  reply(200, {ok:false, err:'transmission token no longer owns TALK'});
  assert.equal(await context.release(), true);
  assert.equal(requests.at(-1).boot, null);
  console.log('PASS: legacy board can start and explicitly confirm previous token ended');
}
run().catch(e => { console.error(e); process.exitCode = 1; });
