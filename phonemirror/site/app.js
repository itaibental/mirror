'use strict';
// PeerJS public broker: used only to exchange the connection offer/answer.
// The video and the control commands go directly between phone and computer.
const BROKER = window.PM_BROKER || 'wss://0.peerjs.com/peerjs?key=peerjs&version=1.5.4';
const ICE = [{ urls: 'stun:stun.l.google.com:19302' }];
const $ = id => document.getElementById(id);
const video = $('video');

let ws, pc, channel, heartbeat, hostId, secret, key, generation = 0;

const b64url = bytes => btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const unb64url = s => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
const random = n => crypto.getRandomValues(new Uint8Array(n));
const text = s => new TextEncoder().encode(s);
const sign = async msg => b64url(new Uint8Array(await crypto.subtle.sign('HMAC', key, text(msg))));
const verify = (msg, mac) => crypto.subtle.verify('HMAC', key, unb64url(mac), text(msg));
const setStatus = s => { $('status').textContent = s; };

async function start() {
  reset();
  const mine = ++generation;
  hostId = 'pm-' + b64url(random(12)).replace(/[-_]/g, 'x');
  secret = random(32);
  key = await crypto.subtle.importKey('raw', secret, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign', 'verify']);
  drawQr(`pmirror:1:${hostId}:${b64url(secret)}`);
  setStatus('מתחבר לשרת התיווך…');

  ws = new WebSocket(`${BROKER}&id=${hostId}&token=${b64url(random(9))}`);
  ws.onmessage = async e => {
    const m = JSON.parse(e.data);
    if (mine !== generation) return;
    if (m.type === 'OPEN') setStatus('ממתין לסריקה מהטלפון…');
    if (m.type === 'OFFER') await onOffer(m, mine).catch(err => { console.error(err); setStatus('החיבור נכשל. רעננו ונסו שוב.'); });
  };
  ws.onclose = () => {
    clearInterval(heartbeat);
    if (mine === generation && !pc) { setStatus('אין חיבור לשרת התיווך, מנסה שוב…'); setTimeout(() => mine === generation && start(), 3000); }
  };
  heartbeat = setInterval(() => ws.readyState === 1 && ws.send('{"type":"HEARTBEAT"}'), 5000);
}

function drawQr(data) {
  const qr = qrcode(0, 'M');
  qr.addData(data);
  qr.make();
  const n = qr.getModuleCount(), cell = 8, quiet = 4, c = $('qr');
  c.width = c.height = (n + quiet * 2) * cell;
  c.dataset.payload = data;
  const g = c.getContext('2d');
  g.fillStyle = '#fff'; g.fillRect(0, 0, c.width, c.height);
  g.fillStyle = '#000';
  for (let r = 0; r < n; r++) for (let k = 0; k < n; k++)
    if (qr.isDark(r, k)) g.fillRect((k + quiet) * cell, (r + quiet) * cell, cell, cell);
}

async function onOffer(m, mine) {
  const { sdp, mac } = m.payload || {};
  if (pc || !sdp || !mac || !await verify('offer|' + sdp, mac)) return; // not from whoever scanned our QR
  setStatus('הטלפון נסרק, מתחבר…');
  pc = new RTCPeerConnection({ iceServers: ICE });
  pc.ontrack = e => { video.srcObject = e.streams[0] || new MediaStream([e.track]); };
  pc.ondatachannel = e => {
    channel = e.channel;
    channel.onmessage = ev => onPhoneMessage(JSON.parse(ev.data));
    channel.onclose = () => { if (mine === generation) end('החיבור נותק.'); };
  };
  pc.onconnectionstatechange = () => {
    if (mine !== generation) return;
    if (pc.connectionState === 'connected') show(true);
    if (pc.connectionState === 'failed') end('לא הצלחתי לחבר. ודאו שהטלפון והמחשב מחוברים לאותו נתב (המחשב יכול להיות בכבל).');
  };
  await pc.setRemoteDescription({ type: 'offer', sdp });
  await pc.setLocalDescription(await pc.createAnswer());
  await gathered(pc);
  const answer = pc.localDescription.sdp;
  ws.send(JSON.stringify({ type: 'ANSWER', dst: m.src, payload: { sdp: answer, mac: await sign('answer|' + answer) } }));
}

const gathered = p => new Promise(done => {
  if (p.iceGatheringState === 'complete') return done();
  p.addEventListener('icegatheringstatechange', () => p.iceGatheringState === 'complete' && done());
  setTimeout(done, 3000);
});

function show(connected) {
  $('pair').hidden = connected;
  $('view').hidden = !connected;
  if (connected) video.focus();
}

function onPhoneMessage(m) {
  if (m.t === 'bye') return end('השיקוף הופסק מהטלפון.');
  if (m.t === 'status') {
    document.querySelectorAll('[data-k]').forEach(b => { b.hidden = !m.control; });
    $('hint').textContent = m.control ? 'קליק = הקשה, גרירה = החלקה, גלגלת = גלילה, מקלדת = הקלדה' : 'צפייה בלבד';
  }
  if (m.t === 'note') $('hint').textContent = m.s;
}

function reset() {
  generation++;
  clearInterval(heartbeat);
  channel?.close(); pc?.close(); ws?.close();
  channel = pc = ws = null;
  video.srcObject = null;
}

function end(message) {
  show(false);
  start().then(() => setStatus(message + ' סרקו את הקוד החדש כדי להתחבר שוב.'));
}

const send = m => { if (channel?.readyState === 'open') channel.send(JSON.stringify(m)); };

// ---- mouse ----
// Position inside the picture (0..1), ignoring any letterbox bars.
function point(e) {
  const r = video.getBoundingClientRect(), w = video.videoWidth, h = video.videoHeight;
  if (!w || !h) return null;
  const s = Math.min(r.width / w, r.height / h);
  const x = (e.clientX - r.left - (r.width - w * s) / 2) / (w * s);
  const y = (e.clientY - r.top - (r.height - h * s) / 2) / (h * s);
  const clamp = v => Math.round(Math.min(1, Math.max(0, v)) * 10000) / 10000;
  return [clamp(x), clamp(y)];
}
let drag = null;
video.addEventListener('pointerdown', e => {
  const p = e.button === 0 && point(e);
  if (!p) return;
  video.focus(); video.setPointerCapture(e.pointerId);
  drag = { t0: performance.now(), pts: [[...p, 0]] };
});
video.addEventListener('pointermove', e => {
  if (!drag || drag.pts.length >= 200) return;
  const p = point(e), t = Math.round(performance.now() - drag.t0);
  if (p && t - drag.pts.at(-1)[2] >= 15) drag.pts.push([...p, t]);
});
video.addEventListener('pointerup', e => {
  if (!drag) return;
  const p = point(e);
  if (p) drag.pts.push([...p, Math.round(performance.now() - drag.t0)]);
  send({ t: 'g', pts: drag.pts });
  drag = null;
});
video.addEventListener('pointercancel', () => { drag = null; });
video.addEventListener('contextmenu', e => { e.preventDefault(); send({ t: 'k', k: 'back' }); });

let wheel = 0, wheelTimer = null, wheelAt;
video.addEventListener('wheel', e => {
  e.preventDefault();
  wheel += e.deltaY; wheelAt = point(e);
  wheelTimer ??= setTimeout(() => {
    if (wheelAt && wheel) {
      const [x, y] = wheelAt, d = Math.max(-0.35, Math.min(0.35, wheel / 1000));
      const to = Math.max(0.02, Math.min(0.98, y - d));
      send({ t: 'g', pts: [[x, y, 0], [x, to, 180]] });
    }
    wheel = 0; wheelTimer = null;
  }, 80);
}, { passive: false });

// ---- keyboard (only while the phone picture is focused) ----
video.addEventListener('keydown', e => {
  if (e.ctrlKey || e.metaKey) return; // keep browser shortcuts; paste is handled below
  if (e.key === 'Escape') send({ t: 'k', k: 'back' });
  else if (e.key === 'Backspace') send({ t: 'bksp' });
  else if (e.key === 'Enter') send({ t: 'enter' });
  else if (e.key.length === 1) send({ t: 'text', s: e.key });
  else return;
  e.preventDefault();
});
document.addEventListener('paste', e => {
  if (document.activeElement === video) send({ t: 'text', s: e.clipboardData.getData('text').slice(0, 2000) });
});

document.querySelectorAll('[data-k]').forEach(b => b.onclick = () => send({ t: 'k', k: b.dataset.k }));
$('full').onclick = () => $('view').requestFullscreen();
$('stop').onclick = () => { send({ t: 'bye' }); setTimeout(() => end('התנתקתם.'), 100); };

start();
