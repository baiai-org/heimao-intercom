/* Execute the production browser/AudioWorklet code with local stand-ins.
 * No microphone, network, or board is used. Run: node tools/test_sdr_panel.js */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const html = fs.readFileSync(path.join(__dirname, '../firmware/main/panel_index.html'), 'utf8');
const start = html.indexOf('/* ------------------------------------------------------------------ SDR --- */');
const end = html.indexOf('/* Mobile Section Filter Navigation */', start);
assert(start >= 0 && end > start);
const code = html.slice(start, end);
const deferred = () => {
  let resolve, reject;
  const promise = new Promise((a, b) => { resolve = a; reject = b; });
  return {promise, resolve, reject};
};
const flush = async () => { for (let i = 0; i < 16; i++) await Promise.resolve(); };
function runtime() {
  const state = {now: 0, timers: new Map(), id: 0, requests: [], logs: [], nodes: [], sockets: [], micOptions: []};
  const elements = new Map([...html.matchAll(/\bid="([^"]+)"/g)].map(m =>
    [m[1], {value: '', style: {}, textContent: '', className: '', disabled: false,
      listeners: {}, addEventListener(type, action) { this.listeners[type] = action; }, appendChild() {}}]));
  const node = () => ({connect() {}, disconnect() {}, gain: {value: 1}});
  class AudioContext {
    constructor() {
      this.sampleRate = 48000; this.currentTime = 0; this.state = 'running'; this.destination = {};
      this.audioWorklet = {addModule: async () => {}};
    }
    createGain() { return node(); }
    createMediaStreamSource() { return node(); }
    async resume() { this.state = 'running'; }
    async close() { this.state = 'closed'; }
  }
  class AudioWorkletNode {
    constructor(ctx, kind) {
      Object.assign(this, node()); this.kind = kind; this.sent = [];
      this.port = {postMessage: msg => {
        this.sent.push(msg);
        if (msg.flush) state.flushCapture(this, msg);
      }, onmessage: null};
      state.nodes.push(this);
    }
  }
  class WebSocket {
    constructor() { this.readyState = 0; this.bufferedAmount = 0; this.sent = []; state.sockets.push(this); }
    send(data) { if (this.readyState !== 1) throw Error('closed'); this.sent.push(data); }
    close() { this.readyState = 3; }
    ack(id, ptt) {
      const msg = this.sent.find(v => typeof v === 'string' && v.endsWith(':' + id));
      assert(msg, 'ACK must correspond to a real wire command');
      const [, sid, tx] = msg.split(':');
      this.onmessage({data: JSON.stringify({id, sid: +sid, tx: +tx, ptt, ok: true})});
    }
  }
  const TestURL = class extends URL {};
  TestURL.createObjectURL = () => 'blob:test'; TestURL.revokeObjectURL = () => {};
  state.stream = () => {
    const track = {label: 'local mock', stopped: 0, stop() { this.stopped++; }};
    return {track, getTracks: () => [track], getAudioTracks: () => [track]};
  };
  state.getMic = async () => state.stream();
  state.flushCapture = (node, msg) => node.port.onmessage?.({data:{epoch:msg.epoch,flushed:true}});
  state.response = (url,options) => {
    const u = new URL(url, 'https://board'), q = u.searchParams;
    const data = {ok: true, sid: +(q.get('sid') || 4000000001),
      tx: +(q.get('tx') || state.SDR?.activeTx || 0), id: +(q.get('id') || 0),
      on: q.get('on') !== '0', ptt: q.get('on') === '1', reason: 'test'};
    const response = {ok: true, json: async () => data, arrayBuffer: async () => new ArrayBuffer(0)};
    if (u.pathname==='/api/sdr_tx' && options?.body) {
      response.headers={get:name=>name==='X-ORL-TX-Samples' ?
        String(+q.get('offset') + options.body.byteLength / 2) : null};
    }
    return response;
  };
  state.fetch = async (url,options) => state.response(url,options);
  const context = vm.createContext({
    window: {isSecureContext: true, AudioContext, _radio: {ready: true},
      listeners: {}, addEventListener(type, fn) { this.listeners[type] = fn; }},
    document: {hidden: false, listeners: {},
      addEventListener(type, fn) { this.listeners[type] = fn; }, createElement: () => ({})},
    navigator: {mediaDevices: {getUserMedia: args => {state.micOptions.push(args); return state.getMic(args);},
      enumerateDevices: async () => []}},
    location: {protocol: 'https:', host: 'board', hostname: 'board', port: ''},
    localStorage: {getItem() {}, setItem() {}, removeItem() {}}, URL: TestURL, URLSearchParams, Blob,
    AudioWorkletNode, WebSocket, AbortController, Int16Array, Float32Array, Uint8Array, ArrayBuffer,
    performance: {now: () => state.now},
    setTimeout: (fn, ms) => {const id = ++state.id; state.timers.set(id, {fn, ms}); return id;},
    clearTimeout: id => state.timers.delete(id),
    setInterval: (fn, ms) => {const id = ++state.id; state.timers.set(id, {fn, ms, interval: true}); return id;},
    clearInterval: id => state.timers.delete(id),
    fetch: (url, options) => {state.requests.push({url, options}); return state.fetch(url, options);},
    log: (...args) => state.logs.push(args),
    $: id => {assert(elements.has(id), id); return elements.get(id);},
  });
  vm.runInContext(code + '\nglobalThis.api = {SDR, SdrPlayback, sdrWorkletSource, sdrRxStart, sdrPttDown, sdrPttUp, sdrPttFinish, sdrConnect, sdrSendAudio, sdrStop, sdrToggle, sdrHttpStart, sdrRequest, sdrApplyState, sdrStateStart, syncSdrPttUi, sdrMicPreviewOn};', context);
  Object.assign(state, context.api); state.elements = elements; state.context = context;
  state.ready = async (http = true) => {
    await state.sdrRxStart(); state.SDR.on = true; state.SDR.sid = 4000000001; state.SDR.http = http;
    if (!http) {
      state.sdrConnect(); const ws = state.SDR.ws; ws.readyState = 1; ws.onopen();
    }
  };
  return state;
}
async function clickTests() {
  const r = runtime(); await r.ready();
  const button = r.elements.get('sdrPtt');
  const click = () => button.listeners.click({preventDefault() {}});
  const starts = () => r.requests.filter(q => q.url.startsWith('/api/sdr_ptt?on=1'));
  const stops = () => r.requests.filter(q => q.url.startsWith('/api/sdr_ptt?on=0'));
  await click();
  assert.equal(starts().length, 1);
  assert.equal(r.SDR.keyed, true);
  r.sdrApplyState({sid:r.SDR.sid, on:true, tx:r.SDR.activeTx, ptt:true, remaining_ms:119500});
  assert.match(button.textContent, /剩余 120 秒/);
  assert(![...r.timers.values()].some(t => t.ms >= 5000 && !t.interval));
  await click(); await r.SDR.releasePending;
  assert.equal(stops().length, 1);
  await click();
  const track = r.SDR.micStream.track;
  r.sdrApplyState({sid:r.SDR.sid, on:true, tx:r.SDR.activeTx, ptt:false, reason:'hold_limit'});
  assert.equal(track.stopped, 1);
  assert.equal(r.SDR.ptt, false);
  assert.equal(starts().length, 2); assert.equal(stops().length, 1);
}
async function audioTests() {
  const r = runtime();
  // The module string that is actually loaded by the browser must be executable.
  for (const rate of [48000, 44100, 16000]) {
    const processors = new Map(), messages = [];
    class Processor { constructor() {this.port = {postMessage: msg => messages.push(msg)};} }
    const worker = vm.createContext({AudioWorkletProcessor: Processor, sampleRate: rate,
      currentTime: 0, registerProcessor: (name, cls) => processors.set(name, cls)});
    vm.runInContext(r.sdrWorkletSource(), worker);
    const rec = new (processors.get('radio-recorder'))({processorOptions: {wire: 16000}});
    rec.port.onmessage({data: {on: true, epoch: 7}});
    for (let pos = 0; pos < rate; pos += 128) {
      const input = new Float32Array(Math.min(128, rate - pos)).fill(0.1);
      const out = new Float32Array(input.length).fill(1); worker.currentTime = pos / rate;
      rec.process([[input]], [[out]]);
      assert(out.every(v => v === 0), 'microphone never feeds speaker');
    }
    assert.equal(messages.length, 25, rate + ' must produce exactly 25 packets/s');
    assert.equal(messages.reduce((n, m) => n + m.samples.length, 0), 16000);
    assert(messages.every(m => m.epoch === 7 && m.samples.byteLength === 1280));
    assert(messages.every((m, i) => m.first === i * 640));
    assert(messages[24].samples.every(v => v >= 3275 && v <= 3278));
    rec.port.onmessage({data: {on: false}});
    rec.process([[new Float32Array(128)]], [[new Float32Array(128)]]);
    assert.equal(messages.length, 25);
    const player = new (processors.get('radio-player'))({processorOptions: {wire: 16000}});
    player.port.onmessage({data: {type: 'push', samples: new Int16Array(16000).fill(10000)}});
    const output = new Float32Array(128); player.process([], [[output]]);
    assert(output.some(v => v > 0.1));
    player.port.onmessage({data: {type:'preview', id:9}});
    let frame = 0;
    for (; frame < 2 * rate; frame += 128) {
      worker.currentTime = frame / rate;
      player.process([], [[output]]);
    }
    const previews = () => messages.filter(msg => msg.type === 'playback');
    assert.equal(previews().length, 1, 'the worklet must not queue previews while the UI is blocked');
    assert.equal(previews()[0].first, 0);
    assert.equal(previews()[0].samples.length, 640);
    assert(previews()[0].samples.slice(300).every(v => Math.abs(v - 10000) <= 1));
    player.port.onmessage({data: {type:'previewAck', id:9}});
    for (const end = frame + rate * 0.08; frame < end; frame += 128) {
      worker.currentTime = frame / rate;
      player.process([], [[output]]);
    }
    assert.equal(previews().length, 2);
    assert(previews()[1].first >= 32000, 'the preview clock continues while audio is starved');
    assert.equal(previews()[1].samples, null);
    assert.equal(previews()[1].underruns, 1);
    player.port.onmessage({data: {type:'preview', id:0}});
    player.process([], [[output]]);
    assert.equal(player.audio.previewPcm, null);
  }
  const p = new r.SdrPlayback(16000, 48000);
  const out = new Float32Array(128);
  p.push(new Int16Array(14000).fill(10000)); p.render(out);
  assert(out.every(v => v === 0)); // Initial buffering is preserved.
  p.push(new Int16Array(2000).fill(10000));
  for (let i = 0; i < 400; i++) p.render(out);
  assert.equal(p.underruns, 1); assert.equal(p.primed, false);
  p.push(new Int16Array(320).fill(10000)); p.render(out);
  assert.equal(p.primed, false); assert(out.every(v => v === 0));
  p.push(new Int16Array(4800).fill(10000)); p.render(out);
  assert.equal(p.primed, true); assert(out.some(v => v > 0.1));
  p.clear(); assert.equal(p.n, 0); assert.equal(p.pos, 0);
  p.push(new Int16Array(33000)); assert.equal(p.n, 32000); assert.equal(p.dropped, 1000);
}

async function lifecycleTests() {
  let r = runtime(); await r.ready();
  const permission = deferred(), stream = r.stream(); r.getMic = () => permission.promise;
  const pending = r.sdrPttDown(); await flush();
  assert.equal(r.micOptions.length, 1); assert.equal(r.requests.length, 0);
  r.sdrPttUp(); permission.resolve(stream); await pending;
  assert.equal(stream.track.stopped, 1); assert.equal(r.requests.length, 0);
  assert.equal(r.SDR.micStream, null);

  r = runtime(); await r.ready(); r.getMic = async () => {throw Error('denied');};
  await r.sdrPttDown(); assert.equal(r.requests.length, 0); assert.equal(r.SDR.ptt, false);
  assert.deepEqual(JSON.parse(JSON.stringify(r.micOptions[0].audio)),
    {channelCount: 1, echoCancellation: false, noiseSuppression: false, autoGainControl: false});

  r = runtime(); await r.ready(false);
  let down = r.sdrPttDown(); await flush();
  let ws = r.SDR.ws, recorder = r.nodes.find(n => n.kind === 'radio-recorder');
  assert.equal(ws.sent[0], 'ptt1:4000000001:1:1'); assert.equal(r.SDR.keyed, false);
  assert.equal(recorder.sent.length, 0);
  // An ACK from an older page/TX cannot enable capture.
  ws.onmessage({data: JSON.stringify({ok:true,sid:4000000000,tx:1,id:1,ptt:true})});
  assert.equal(r.SDR.keyed, false);
  ws.ack(1, true); await down;
  assert.equal(r.SDR.keyed, true); assert.equal(recorder.sent[0].on, true);
  const samples = new Int16Array(3200).map((_, i) => i*17-25000);
  r.sdrSendAudio(samples, 0);
  const binary = ws.sent.filter(v => v instanceof ArrayBuffer);
  assert.equal(binary.reduce((n, b) => n+b.byteLength-8, 0), samples.byteLength);
  let pos=0;
  for (const frame of binary) {
    assert(frame.byteLength<=2048);
    const view=new DataView(frame);
    assert.equal(view.getUint32(0,true),4000000001); assert.equal(view.getUint32(4,true),1);
    const data=new Int16Array(frame,8);
    assert.deepEqual(data,samples.subarray(pos,pos+data.length));pos+=data.length;
  }
  r.sdrPttUp(); assert.equal(r.SDR.micStream, null);
  assert.equal(ws.sent.at(-1),'ptt0:4000000001:1:2');
  ws.ack(2, false); assert.equal(await r.SDR.releasePending, true);
  assert.equal(r.SDR.ctx.state, 'running');
  down=r.sdrPttDown();await flush();assert.equal(ws.sent.at(-1),'ptt1:4000000001:2:3');
  ws.ack(3,true);await down;
  r.sdrApplyState({sid:4000000001,on:true,tx:1,ptt:false,reason:'pcm_timeout'});
  assert.equal(r.SDR.keyed,true); // delayed state from previous TX
  const count=ws.sent.length;
  r.sdrApplyState({sid:4000000001,on:true,tx:2,ptt:false,reason:'pcm_timeout'});
  assert.equal(r.SDR.keyed,false);assert.equal(r.SDR.micStream,null);
  assert.equal(ws.sent.length,count); // board already ended: no new unscoped release
  assert(r.logs.some(log=>String(log[0]).includes('pcm_timeout')));

  r = runtime(); await r.ready(false);
  down = r.sdrPttDown(); await flush();
  r.sdrPttUp(); r.SDR.ws.ack(1, true); await down;
  assert.equal(r.SDR.keyed, false);
  r.SDR.ws.ack(2, false); assert.equal(await r.SDR.releasePending, true);

  r = runtime(); await r.ready();
  const key=deferred(),release=deferred();
  r.fetch=url => new URL(url,'https://board').searchParams.get('on')==='1' ? key.promise:release.promise;
  down=r.sdrPttDown();await flush();r.sdrPttUp();await flush();
  assert.equal(r.requests.length,1);
  key.resolve(r.response(r.requests[0].url));await down;await flush();
  assert.equal(r.requests.length,2);
  const q0=new URL(r.requests[0].url,'https://board').searchParams;
  const q1=new URL(r.requests[1].url,'https://board').searchParams;
  assert.equal(q0.get('tx'),q1.get('tx'));assert.equal(q0.get('sid'),q1.get('sid'));
  assert.equal(q1.get('on'),'0');
  release.resolve(r.response(r.requests[1].url));
  assert.equal(await r.SDR.releasePending,true);assert.equal(r.SDR.keyed,false);

  r=runtime();await r.ready(false);
  down=r.sdrPttDown();await flush();r.SDR.ws.readyState=3;r.SDR.ws.onclose({code:1006});
  await down;await r.SDR.releasePending;
  assert.equal(r.SDR.ptt,false);assert.equal(r.SDR.micStream,null);assert.equal(r.SDR.http,true);
  assert(r.requests.some(q=>q.url.includes('/api/sdr_ptt?on=0&sid=4000000001&tx=1')));

  r=runtime();await r.ready(false);
  down=r.sdrPttDown();await flush();r.SDR.ws.ack(1,true);await down;
  const blocked=r.SDR.ws;blocked.bufferedAmount=9000;
  r.sdrSendAudio(new Int16Array(640),0);await r.SDR.releasePending;
  assert.equal(blocked.readyState,3);assert.equal(r.SDR.http,true);assert.equal(r.SDR.ptt,false);

  // A new page taking over stale SDR stops old local audio only. It never
  // issues a close/off against the new page's session.
  r=runtime();await r.ready(false);
  down=r.sdrPttDown();await flush();r.SDR.ws.ack(1,true);await down;
  const writes=r.requests.length;
  r.sdrApplyState({sid:4000000002,on:true,tx:1,ptt:true});await flush();
  assert.equal(r.SDR.on,false);assert.equal(r.SDR.micStream,null);assert.equal(r.SDR.sid,0);
  assert.equal(r.requests.length,writes);

  r=runtime();await r.ready();
  const off=deferred();
  r.fetch=url=>url.startsWith('/api/sdr?on=0')?off.promise:Promise.resolve(r.response(url));
  const stop=r.sdrStop(),reopen=r.sdrToggle();await flush();
  assert.equal(r.requests.length,1);assert(r.requests[0].url.startsWith('/api/sdr?on=0&sid=4000000001'));
  off.resolve(r.response(r.requests[0].url));await stop;await reopen;
  assert(r.requests[1].url.startsWith('/api/sdr?on=1&client='));assert.equal(r.SDR.on,true);
}

async function transportTests() {
  let r=runtime();await r.ready();
  r.SDR.ptt=r.SDR.keyed=true;r.SDR.activeTx=1;
  const post=deferred();let active=0,max=0;
  r.fetch=async url=>{
    if(!url.startsWith('/api/sdr_tx?'))return r.response(url);
    active++;max=Math.max(max,active);const v=await post.promise;active--;return v;
  };
  r.sdrSendAudio(new Int16Array(640),0);
  for(let i=0;i<46;i++) {r.SDR.ctx.currentTime=i*0.04;r.sdrSendAudio(new Int16Array(640),r.SDR.ctx.currentTime);}
  assert.equal(r.SDR.txQueued,0);assert.equal(r.SDR.txDrop,29440);assert.equal(r.SDR.ptt,false);assert.equal(max,1);
  assert.match(r.SDR.txReason,/HTTP/);
  r.SDR.ctx.currentTime+=1;post.resolve(r.response(r.requests[0].url));await r.SDR.txIdle;
  assert.equal(r.requests.filter(q=>q.url.startsWith('/api/sdr_tx?')).length,1);
  assert(r.requests[0].url.includes('sid=4000000001&tx=1'));
  await r.SDR.releasePending;
  assert(r.requests.some(q=>q.url.startsWith('/api/sdr_ptt?on=0')));
  r=runtime();await r.ready();r.SDR.ptt=r.SDR.keyed=true;r.SDR.activeTx=2;
  r.SDR.ctx.currentTime=2;
  const batch=deferred();r.fetch=async(url,options)=>{await batch.promise;return r.response(url,options);};
  r.sdrSendAudio(new Int16Array(640),2);
  for(let i=0;i<10;i++)r.sdrSendAudio(new Int16Array(640),2);
  batch.resolve(r.response(r.requests[0].url));await r.SDR.txIdle;
  assert(r.requests.every(q=>q.options.body.byteLength<=8192));
  assert(r.requests.some(q=>q.options.body.byteLength>1280));
  for(const [samples,elapsed,delay] of [[5120,180,0],[640,100,0],[640,10,40]]) {
    r=runtime();r.SDR.on=true;r.SDR.sid=4000000001;
    r.fetch=async()=>({ok:true,arrayBuffer:async()=>{r.now+=elapsed;return new Int16Array(samples).buffer;}});
    r.sdrHttpStart();await flush();
    const timers=[...r.timers.values()].filter(t=>!t.interval);
    assert.equal(timers.length,1);assert.equal(timers[0].ms,delay);
  }
  r=runtime();r.fetch=async(url,options)=>({ok:true,arrayBuffer:()=>new Promise((a,reject)=>{
    options.signal.addEventListener('abort',()=>reject(Error('aborted')));
  })});
  const read=r.sdrRequest('/body-stalls',{},'pcm');await flush();
  [...r.timers.values()].find(t=>t.ms===3000).fn();await assert.rejects(read,/aborted/);
}

async function finalCaptureTests() {
  const test=runtime(), processors=new Map(), emitted=[];
  class Processor { constructor(){this.port={postMessage: m=>emitted.push(m)};} }
  const ctx=vm.createContext({AudioWorkletProcessor:Processor,sampleRate:16000,currentTime:0,
    registerProcessor:(name,ctor)=>processors.set(name,ctor)});
  vm.runInContext(test.sdrWorkletSource(),ctx);
  for (const tail of [1,127,319,320,480,639]) {
    const capture=new (processors.get('radio-recorder'))({processorOptions:{wire:16000}});
    emitted.length=0;
    capture.port.onmessage({data:{on:true,epoch:8}});
    for(let remaining=640+tail;remaining>0;remaining-=128) {
      const input=new Float32Array(Math.min(128,remaining)).fill(0.2);
      capture.process([[input]], [[new Float32Array(input.length)]]);
    }
    capture.port.onmessage({data:{on:false,flush:true,epoch:8}});
    assert.equal(emitted.length,3);
    assert.equal(emitted[0].samples.length,640);
    assert.equal(emitted[1].samples.length,tail);
    assert.equal(emitted[1].first,640);
    assert.equal(emitted[2].flushed,true);
  }
  const capture=new (processors.get('radio-recorder'))({processorOptions:{wire:16000}});
  emitted.length=0;
  capture.port.onmessage({data:{on:true,epoch:9,batch:3}});
  capture.process([[new Float32Array(2720).fill(0.2)]], [[new Float32Array(2720)]]);
  capture.port.onmessage({data:{on:false,flush:true,epoch:9}});
  assert.deepEqual(emitted.slice(0,3).map(m=>[m.first,m.samples.length]), [[0,640],[640,1920],[2560,160]]);
  assert.equal(emitted[3].flushed,true);
  emitted.length=0;
  capture.port.onmessage({data:{on:true,epoch:10,batch:2}});
  capture.process([[new Float32Array(2080).fill(0.2)]], [[new Float32Array(2080)]]);
  capture.port.onmessage({data:{on:false,flush:true,epoch:10}});
  assert.deepEqual(emitted.slice(0,3).map(m=>[m.first,m.samples.length]), [[0,640],[640,1280],[1920,160]]);
  assert.equal(emitted[3].flushed,true);
  for (const http of [true,false]) {
    const r=runtime();await r.ready(http);
    const down=r.sdrPttDown();await flush();
    const ws=r.SDR.ws;
    if(!http)ws.ack(1,true);
    await down;
    const node=r.SDR.micSp,epoch=r.SDR.txEpoch;
    const post=deferred(), delivered=[];
    r.fetch=async (url,options)=>{
      if(url.startsWith('/api/sdr_tx?')){
        await post.promise;
        delivered.push(...new Int16Array(options.body));
      }
      return r.response(url,options);
    };
    const send=(first,length,value)=>node.port.onmessage({data:{epoch,first,samples:new Int16Array(length).fill(value),stamp:0,peak:value}});
    send(0,640,111);send(640,640,222);
    r.flushCapture=(node,msg)=>{
      send(1280,480,333);node.port.onmessage({data:{epoch,flushed:true}});
    };
    const finishing=r.sdrPttFinish();await flush();
    if(http){
      assert(!r.requests.some(q=>q.url.startsWith('/api/sdr_ptt?on=0')));
      r.SDR.ctx.currentTime=0.3;post.resolve();
    }else{
      assert.match(ws.sent.at(-1),/^ptt0:/);
      for(const b of ws.sent.filter(f=>f instanceof ArrayBuffer)) delivered.push(...new Int16Array(b,8));
      ws.ack(2,false);
    }
    assert.equal(await finishing,true);
    assert.deepEqual(delivered,[...new Array(640).fill(111),...new Array(640).fill(222),...new Array(480).fill(333)]);
    assert.equal(r.SDR.txCaptured,1760);assert.equal(r.SDR.txSent,1760);assert.equal(r.SDR.txDrop,0);
  }
  console.log('PASS: 1–639 sample worklet tail, HTTP backlog drain and ordered WebSocket PCM before OFF');
}

async function stateRetryTests() {
  for (const http of [true,false]) {
    const r=runtime(); await r.ready(http);
    const down=r.sdrPttDown(); await flush();
    const ws=r.SDR.ws;
    if (!http) ws.ack(1,true);
    await down;
    const {sid,activeTx:tx,txEpoch:epoch}=r.SDR;
    let stateFails=true;
    r.fetch=async (url)=>{
      if (url.startsWith('/api/sdr_state?')) {
        if (stateFails) throw new Error('one lost read');
        return {ok:true, json:async()=>({sid,tx,on:true,ptt:true,pcm:1280})};
      }
      const response=r.response(url);
      if (url.startsWith('/api/sdr_tx?')) response.headers={get:name=>
        name==='X-ORL-TX-Samples' ? String(r.SDR.txCaptured) : null};
      return response;
    };
    const capture=(first)=>r.SDR.micSp.port.onmessage({data:{epoch,first,
      samples:new Int16Array(640),stamp:0,peak:0}});
    capture(0); await flush();
    if (!http) {
      ws.onmessage({data:JSON.stringify({sid,tx:tx+1,pcm:640})});
      assert.equal(r.SDR.txConfirmed,0);
      ws.onmessage({data:JSON.stringify({sid,tx,on:true,ptt:true,remaining_ms:119000,pcm:640})});
    }
    assert.equal(r.SDR.txConfirmed,640);
    r.sdrStateStart(); await flush();
    if (http) {
      assert(r.SDR.keyed && r.SDR.stateDeadline===null);
      assert(!r.requests.some(row=>row.url.startsWith('/api/sdr_state?')));
      capture(640); await flush();
      assert.equal(r.SDR.txConfirmed,1280);
      await r.sdrPttUp(); await r.SDR.releasePending;
      continue;
    }
    // While WSS in-band ACK is fresh (< 1200 ms), sdrStateStart skips /api/sdr_state.
    assert(r.SDR.keyed && r.SDR.stateDeadline === null);
    assert(!r.requests.some(row=>row.url.startsWith('/api/sdr_state?')));
    // Advance clock past 1200 ms with no new WSS ACK so fallback /api/sdr_state fires.
    r.now += 1300;
    const invoke=async ms=>{
      const [id,timer]=[...r.timers].find(([,t])=>!t.interval && t.ms===ms);
      r.timers.delete(id); r.now+=ms; timer.fn(); await flush();
    };
    await invoke(500);
    assert(r.requests.some(row=>row.url.startsWith('/api/sdr_state?')));
    assert(!r.SDR.keyed && r.SDR.txReason==='无法确认手台端发射状态');
    if (!http) ws.ack(2,false);
    await r.SDR.releasePending;
  }
  // Verify window.SDR is exposed so external modules (rf_denoise.js, maintenance.js) pause during TX.
  const r2 = runtime(); await r2.ready(false);
  const down2 = r2.sdrPttDown(); await flush(); r2.SDR.ws.ack(1, true); await down2;
  assert.equal(r2.SDR.ptt, true);
  // In-band WSS stop (e.g. hold_limit) cleanly stops local capture without polling /api/sdr_state.
  r2.SDR.ws.onmessage({data:JSON.stringify({sid:r2.SDR.sid,tx:r2.SDR.activeTx,on:true,ptt:false,reason:'hold_limit',pcm:0})});
  assert.equal(r2.SDR.keyed, false); assert.equal(r2.SDR.txReason, 'hold_limit');
  console.log('PASS: WSS in-band ACK suppresses /api/sdr_state, honors board stop, and falls back when quiet');
}

async function partialHttpRetryTest() {
  const r=runtime(); await r.ready(); await r.sdrPttDown();
  const {txEpoch:epoch}=r.SDR, delivered=[];
  let tries=0;
  r.fetch=async (url,options)=>{
    if (!url.startsWith('/api/sdr_tx?')) return r.response(url,options);
    const offset=+new URL(url,'https://board').searchParams.get('offset');
    const samples=new Int16Array(options.body);
    assert(offset <= delivered.length);
    if (++tries === 1) {
      delivered.push(...samples.slice(0,256));
      throw Error('connection closed after a partial body');
    }
    delivered.push(...samples.slice(delivered.length-offset));
    return r.response(url,options);
  };
  const samples=Int16Array.from({length:640},(_,i)=>i+1);
  r.SDR.micSp.port.onmessage({data:{epoch,first:0,samples,stamp:0,peak:640}});
  await r.SDR.txIdle;
  assert.equal(tries,2); assert.deepEqual(delivered,Array.from(samples));
  assert(r.SDR.keyed && r.SDR.txConfirmed===640 && r.SDR.txSent===640 && r.SDR.txDrop===0);
  assert(await r.sdrPttFinish());
  console.log('PASS: HTTP partial request is retried at the same offset and released after exact confirmation');
}

async function httpStatusAckTest() {
  const r=runtime(); await r.ready(); await r.sdrPttDown();
  const {sid,activeTx:tx,txEpoch:epoch}=r.SDR;
  const accepted=[];
  let stop=false, calls=0;
  r.fetch=async (url,options)=>{
    const response=r.response(url,options);
    if (!url.startsWith('/api/sdr_tx?')) return response;
    const params=new URL(url,'https://board').searchParams;
    assert.equal(params.get('ack'),'2');
    const offset=Number(params.get('offset'));
    assert.equal(offset,accepted.length);
    const pcm=new Int16Array(options.body);
    if (!stop) accepted.push(...(calls===0 ? pcm.slice(0,211) : pcm));
    calls++;
    response.headers={get:name=>name==='X-ORL-TX-Samples' ? String(accepted.length) :
      name==='X-ORL-TX-State' ? sid+':'+tx+(stop ? ':0:hold_limit' : ':1:transmitting') : null};
    return response;
  };
  const emit=(first, samples)=>r.SDR.micSp.port.onmessage({data:{epoch,first,samples,stamp:0,peak:640}});
  const pcm=Int16Array.from({length:640},(_,i)=>i+1);
  emit(0,pcm); await r.SDR.txIdle;
  assert.equal(calls,2); assert.deepEqual(accepted,Array.from(pcm));
  assert.equal(r.SDR.txConfirmed,640);
  stop=true;
  emit(640,pcm); await r.SDR.txIdle;
  assert.equal(calls,3); assert.equal(r.SDR.txConfirmed,640);
  assert(!r.SDR.keyed && !r.SDR.ptt && r.SDR.txReason==='hold_limit');
  assert(await r.SDR.releasePending);
  assert(!r.requests.some(row=>row.url.startsWith('/api/sdr_ptt?on=0')));
  console.log('PASS: Matching HTTP state ACK retries the known suffix and honors board stop');
}

async function httpDrainDeadlineTest() {
  for (const recover of [true,false]) {
    const r=runtime(); await r.ready(); await r.sdrPttDown();
    const {txEpoch:epoch}=r.SDR;
    const pending=deferred();
    const delivered=[];
    let tries=0, aborted=0;
    const off=()=>r.requests.filter(row=>row.url.startsWith('/api/sdr_ptt?on=0'));
    const emit=(first,pcm,node=r.SDR.micSp)=>node.port.onmessage({data:{epoch,first,
      samples:new Int16Array(pcm),stamp:r.now/1000,peak:2}});
    r.flushCapture=(node,msg)=>{
      emit(640,new Array(160).fill(2),node);
      node.port.onmessage({data:{epoch:msg.epoch,flushed:true}});
    };
    r.fetch=async (url,options)=>{
      if (!url.startsWith('/api/sdr_tx?')) return r.response(url,options);
      const offset=+new URL(url,'https://board').searchParams.get('offset');
      const pcm=new Int16Array(options.body);
      const lost=()=>new Promise((resolve,reject)=>options.signal.addEventListener('abort',()=>{
        aborted++;reject(new Error('aborted'));
      },{once:true}));
      if (++tries===1) {
        delivered.push(...pcm.slice(0,256));
        return lost();
      }
      if (tries===2) {
        if (!recover) return lost();
        await pending.promise;
      }
      delivered.push(...pcm.slice(delivered.length-offset));
      return r.response(url,options);
    };
    emit(0,new Array(640).fill(1));await flush();
    const finishing=r.sdrPttFinish();await flush();
    const invoke=async (ms,now)=>{
      const [id,timer]=[...r.timers].find(([,t])=>!t.interval && t.ms===ms);
      r.timers.delete(id);r.now=now;timer.fn();await flush();
    };
    await invoke(700,700);
    assert.equal(tries,2);
    r.now=1200;
    assert.equal(off().length,0);
    if (recover) {
      pending.resolve();
      assert(await finishing);
      assert.equal(r.SDR.txReason,'released');
      assert.equal(r.SDR.txConfirmed,800);
      assert.deepEqual(delivered,[...new Array(640).fill(1),...new Array(160).fill(2)]);
    } else {
      await invoke(1950,1950);
      assert(await finishing);
      assert.equal(r.SDR.txReason,'排空语音超时');
      assert.equal(aborted,2);
      assert.equal(tries,2);
    }
    assert.equal(off().length,1);
  }
  console.log('PASS: Normal HTTP release recovers past 600 ms and cancels pending PCM at the drain deadline');
}

async function r11142BrowserPttAndSpectrumTests() {
  // 1. Delayed beginMicrophone + live preview callback + no flicker on failed PTT
  {
    const r = runtime(); await r.ready(false);
    const specCalls = [];
    let micCb = null, readyFlag = false;
    r.context.window.ORLAudioSpectrum = {
      setBrowserContext(ctx) { specCalls.push(['ctx', ctx]); },
      beginMicrophone(cb) { micCb = cb; specCalls.push(['beginMic']); },
      releaseMicrophone(p) { specCalls.push(['releaseMic', !!p]); },
      microphoneReady() { return readyFlag; },
      listen() {}, sync() {},
    };
    r.getMic = async () => { throw Object.assign(new Error('denied'), {name: 'NotAllowedError'}); };
    await r.sdrPttDown();
    assert(!specCalls.some(c => c[0] === 'beginMic' || c[0] === 'releaseMic'),
      'rejected mic must not flicker spectrum');
    assert.match(r.elements.get('sdrWarn').textContent, /麦克风权限/);

    r.getMic = async () => r.stream();
    const down = r.sdrPttDown(); await flush();
    assert(!specCalls.some(c => c[0] === 'beginMic'),
      'beginMicrophone must wait until board confirms PTT ON');
    r.SDR.ws.ack(1, true); await down;
    assert.equal(specCalls.filter(c => c[0] === 'beginMic').length, 1);
    assert.equal(typeof micCb, 'function');
    // Simulate expanding spectrum mid-TX: callback pushes {preview: true} immediately
    const rec = r.SDR.micSp;
    assert.equal(rec.sent.at(-1).preview, false);
    micCb(true);
    assert.equal(rec.sent.at(-1).preview, true);
    r.sdrPttUp();
    r.SDR.ws.ack(2, false); await r.SDR.releasePending;
    assert.equal(specCalls.filter(c => c[0] === 'releaseMic').length, 1);
  }

  // 2. releasePending failure auto-heals via sdrApplyState OR next sdrPttDown probe
  {
    const r = runtime(); await r.ready();
    r.SDR.releaseFailed = true;
    r.SDR.releasePending = Promise.resolve(false);
    r.sdrApplyState({sid: r.SDR.sid, on: true, tx: 1, ptt: false, rel: false});
    assert.equal(r.SDR.releaseFailed, false);
    assert.equal(await r.SDR.releasePending, true);

    r.SDR.releaseFailed = true;
    r.SDR.releasePending = Promise.resolve(false);
    r.fetch = async (url, options) => {
      if (url.startsWith('/api/sdr_state?')) {
        return {ok: true, json: async () => ({ok: true, sid: r.SDR.sid, on: true, ptt: false, rel: false})};
      }
      return r.response(url, options);
    };
    await r.sdrPttDown();
    assert.equal(r.SDR.keyed, true, 'failed releasePending should self-heal when board confirms idle');
    await r.sdrPttUp(); await r.SDR.releasePending;
  }

  // 3. Option 1A: tail_pending / boardRel queues start and auto-keys when rel becomes false
  {
    const r = runtime(); await r.ready();
    let tailActive = true;
    r.fetch = async (url, options) => {
      if (url.startsWith('/api/sdr_ptt?on=1') && tailActive) {
        return {ok: true, json: async () => ({ok: false, sid: r.SDR.sid, tx: 1, id: 1, on: true, ptt: false, rel: true, reason: 'tail_pending'})};
      }
      if (url.startsWith('/api/sdr_state?')) {
        return {ok: true, json: async () => ({ok: true, sid: r.SDR.sid, on: true, ptt: false, rel: tailActive, tail: tailActive})};
      }
      return r.response(url, options);
    };
    await r.sdrPttDown();
    assert.equal(r.SDR.keyed, false);
    assert.equal(r.SDR.txQueuedStart, true);
    assert.match(r.elements.get('sdrPtt').textContent, /自动起发/);
    // Board finishes tail, next 250 ms check auto-starts TX
    tailActive = false;
    const [tid, timer] = [...r.timers].find(([, t]) => !t.interval && t.ms === 250);
    r.timers.delete(tid); r.now += 250;
    timer.fn(); await flush(); await flush();
    assert.equal(r.SDR.txQueuedStart, false);
    assert.equal(r.SDR.keyed, true, 'queued TX should start automatically when board tail ends');
    await r.sdrPttUp(); await r.SDR.releasePending;
  }

  // 4. Network-only mode allows TX without RF ready; local mode blocks with visible #sdrWarn
  {
    const r = runtime(); await r.ready();
    r.context.window._radio = {ready: false};
    r.context.window._live = {ic_mode: 0, rf_tx: true, net_ready: false};
    await r.sdrPttDown();
    assert.equal(r.SDR.keyed, false);
    assert.match(r.elements.get('sdrWarn').textContent, /射频待设置/);
    // Switch to MQTT network-only (rf_tx=false, net_ready=true)
    r.context.window._live = {ic_mode: 2, rf_tx: false, net_ready: true};
    await r.sdrPttDown();
    assert.equal(r.SDR.keyed, true, 'network-only browser TX must work without RF ready');
    await r.sdrPttUp(); await r.SDR.releasePending;
  }

  // 5. Option 2A: no window.blur auto-stop, but visibilitychange(hidden) stops TX
  {
    const r = runtime(); await r.ready();
    assert.equal(r.context.window.listeners.blur, undefined, 'window.blur must not stop browser TX');
    await r.sdrPttDown();
    assert.equal(r.SDR.keyed, true);
    r.context.document.hidden = true;
    r.context.document.listeners.visibilitychange();
    assert.equal(r.SDR.keyed, false, 'switching browser tab must still stop TX');
    await r.SDR.releasePending;
  }

  // 6. Unplugged saved microphone (OverconstrainedError) falls back to default mic
  {
    const r = runtime(); await r.ready();
    r.elements.get('sdrMic').value = 'old-unplugged-mic-id';
    let calls = 0;
    r.getMic = async (args) => {
      calls++;
      if (args.audio.deviceId) throw Object.assign(new Error('not found'), {name: 'OverconstrainedError'});
      return r.stream();
    };
    await r.sdrPttDown();
    assert.equal(calls, 2);
    assert.equal(r.SDR.keyed, true, 'must fall back to default mic when saved deviceId is gone');
    assert.equal(r.elements.get('sdrMic').value, '');
    await r.sdrPttUp(); await r.SDR.releasePending;
  }

  // 7. sdrToggle keeps #sdrPtt disabled during WS handshake and unlocks on open
  {
    const r = runtime();
    const toggle = r.sdrToggle(); await flush();
    await toggle;
    assert.equal(r.elements.get('sdrPtt').disabled, true);
    assert.match(r.elements.get('sdrPtt').textContent, /连接中/);
    r.SDR.ws.readyState = 1; r.SDR.ws.onopen();
    assert.equal(r.elements.get('sdrPtt').disabled, false);
    assert.match(r.elements.get('sdrPtt').textContent, /点击发射/);
    await r.sdrStop();
  }

  console.log('PASS: r11-142 delayed spectrum switch, releasePending self-heal, tail queue, net-only TX, no blur drop, mic fallback and handshake button lock');
}

(async()=>{
  await audioTests();await lifecycleTests();await clickTests();await transportTests();await finalCaptureTests();await stateRetryTests();
  await partialHttpRetryTest();await httpStatusAckTest();await httpDrainDeadlineTest();await r11142BrowserPttAndSpectrumTests();
  console.log('PASS: production worklets, sid/TX ACK, PCM framing, PTT button click/manual stop/board timeout, cancellation and HTTP queues');
})().catch(e=>{console.error(e);process.exitCode=1;});
