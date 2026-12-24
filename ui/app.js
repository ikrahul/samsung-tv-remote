const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const native = window.TVNative || null;        // present inside the Android app; absent in a browser

/* ---------- transport: the page talks to the TV through one function ---------- */
// Every call gets an answer: if the app or server doesn't deliver one in time, the page makes one up.
const pending = new Map(); let seq = 0;
const PATIENCE = { '/api/pair': 140000, '/api/discover': 45000, '/api/key': 12000, '/api/text': 12000, '/api/status': 12000 };   // ms, others 20 s
const patience = path => PATIENCE[path.split('?')[0]] || 20000;
window.__tvDone = (id, json) => {                // called by the Android app with the result of native.call()
  const done = pending.get(id); if (!done) return;
  try { done(JSON.parse(json)); } catch { done({ ok: false, error: 'Something went wrong. Try again.' }); }
};
async function api(path, body) {
  const method = body === undefined ? 'GET' : 'POST', json = body === undefined ? '' : JSON.stringify(body);
  if (native) {
    return new Promise(res => {
      const id = ++seq;
      const timer = setTimeout(() => done({ ok: false, error: 'The app took too long. Try again.', late: true }), patience(path));
      const done = r => { clearTimeout(timer); pending.delete(id); res(r); };
      pending.set(id, done);
      try { native.call(id, method, path, json); } catch { done({ ok: false, error: 'Something went wrong. Try again.' }); }
    });
  }
  const stop = new AbortController(), timer = setTimeout(() => stop.abort(), patience(path));
  try {
    const r = await fetch(path, { method, signal: stop.signal, ...(json ? { headers: { 'Content-Type': 'application/json', 'X-Remote': '1' }, body: json } : {}) });
    return await r.json();
  } catch { return { ok: false, error: "Can't reach the remote server. Is it still running?", offline: true }; }
  finally { clearTimeout(timer); }
}
const buzz = ms => { try { if (native && native.haptic) native.haptic(ms); else navigator.vibrate?.(ms); } catch { /* no buzz, no harm */ } };

/* ---------- small UI helpers ---------- */
const toastEl = $('#toast'); let toastTimer;
function toast(msg, kind) {
  toastEl.textContent = msg; toastEl.className = 'show' + (kind ? ' ' + kind : '');
  clearTimeout(toastTimer); toastTimer = setTimeout(() => toastEl.className = '', kind ? 4200 : 3600);
}
function showBanner(on, html) { $('#banner').hidden = !on; document.body.classList.toggle('hasbanner', on); if (html) $('#bannertext').innerHTML = html; drawUpdate(); }
function handleFailure(j) { toast(j.error || 'Something went wrong. Try again.'); refresh(); }   // refresh() draws the right banner

/* ---------- sending keys ---------- */
async function press(key) {
  if (['KEY_HOME', 'KEY_SOURCE', 'KEY_EXIT'].includes(key)) chosen = null;   // leaving the app
  // The app holds a press until the link is up, so a slow one only means "still connecting".
  const slow = setTimeout(() => toast('Connecting to the TV…', 'info'), 1200);
  const j = await api('/api/key', { key }); clearTimeout(slow);
  if (!j.ok) handleFailure(j); else if (/^KEY_(VOL|MUTE)/.test(key)) readVolumeSoon();
  return j.ok;
}
let powerBusy = false;
async function power() {
  if (powerBusy) return; powerBusy = true;
  setTimeout(() => powerBusy = false, 1500);       // a double tap must not undo itself
  const j = await api('/api/power', {});
  if (!j.ok) return handleFailure(j);
  if (j.waking) toast('Waking the TV… this can take up to 30 seconds.', 'info'); else if (j.note) toast(j.note, 'info');
  refresh();
}

/* ---------- looks: three layouts of the same remote ---------- */
const LOOKS = { a: 'One UI', b: 'Smart Remote', c: 'Swipe' };
const TONES = { a: [['auto', 'Like the phone'], ['light', 'Light'], ['dark', 'Dark']], b: [['light', 'White'], ['dark', 'Black']], c: [] };
const store = {                                       // the app keeps it with its own settings, a browser in localStorage
  read() { try { return JSON.parse((native && native.getLook && native.getLook()) || localStorage.getItem('tvlook') || '{}') || {}; } catch { return {}; } },
  write(v) { const s = JSON.stringify(v); try { if (native && native.setLook) native.setLook(s); localStorage.setItem('tvlook', s); } catch { /* not remembered, still works */ } },
};
const prefs = Object.assign({ look: 'a', toneA: 'auto', toneB: 'light', told: false }, store.read());
if (!LOOKS[prefs.look]) prefs.look = 'a';
const darkPhone = matchMedia('(prefers-color-scheme: dark)');
const phoneIsDark = () => { try { if (native && native.isDark) return native.isDark(); } catch { /* ask the browser */ } return darkPhone.matches; };
function tone() {
  if (prefs.look === 'c') return 'dark';
  if (prefs.look === 'b') return prefs.toneB === 'dark' ? 'dark' : 'light';
  return prefs.toneA === 'light' || prefs.toneA === 'dark' ? prefs.toneA : phoneIsDark() ? 'dark' : 'light';
}
function applyLook() {
  const h = document.documentElement; h.dataset.look = prefs.look; h.dataset.tone = tone();
  const bg = getComputedStyle(h).getPropertyValue('--bg').trim();
  $('meta[name=theme-color]').content = bg;
  try { if (native && native.setBars) native.setBars(tone() === 'light', bg); } catch { /* only the colour of the system bars */ }
  $$('.look').forEach(b => b.setAttribute('aria-checked', String(b.dataset.look === prefs.look)));
  const seg = $('#tone'); seg.hidden = !TONES[prefs.look].length; seg.textContent = '';
  const now = prefs.look === 'a' ? prefs.toneA : prefs.toneB;
  for (const [k, label] of TONES[prefs.look]) {
    const b = document.createElement('button'); b.type = 'button'; b.textContent = label; b.setAttribute('role', 'radio'); b.setAttribute('aria-checked', String(k === now));
    b.addEventListener('click', () => { prefs[prefs.look === 'a' ? 'toneA' : 'toneB'] = k; store.write(prefs); buzz(8); applyLook(); });
    seg.appendChild(b);
  }
  $('#lookName').textContent = LOOKS[prefs.look];
  drawRemote(true); drawTop();
}
function setLook(k) { prefs.look = k; prefs.told = true; store.write(prefs); buzz(12); applyLook(); }
$$('.look').forEach(b => b.addEventListener('click', () => setLook(b.dataset.look)));
darkPhone.addEventListener('change', () => applyLook());
window.__tvTheme = () => applyLook();                 // the Android app calls this when the phone switches between light and dark

const I = (n, c = '') => `<svg class="i ${c}" aria-hidden="true"><use href="#i-${n}"/></svg>`;
const K = (key, label, inner, cls = '', repeat) => `<button type="button" class="${cls}" data-key="${key}"${repeat ? ' data-repeat' : ''} aria-label="${label}">${inner}</button>`;
const ringHtml = () => `<div class="ring" role="group" aria-label="Arrows">${K('KEY_UP', 'Up', I('up'), 'wedge u', 1)}${K('KEY_RIGHT', 'Right', I('right'), 'wedge r', 1)}${K('KEY_DOWN', 'Down', I('down'), 'wedge d', 1)}${K('KEY_LEFT', 'Left', I('left'), 'wedge l', 1)}${K('KEY_ENTER', 'OK', 'OK', 'sel')}</div>`;
const corner = (key, name, icon, at) => K(key, name, I(icon) + name, 'cn ' + at);
const wakeHtml = waking => `<button type="button" class="bigpow" data-power aria-label="Power">${I('power')}</button><div>${waking ? 'Waking the TV…' : 'Turn on the TV'}</div>`;
const REMOTE = {
  a: off => `<div class="block fav" data-apps="5"></div>
    ${off ? `<div class="block pad wakebox ${off}" style="height:calc(var(--ring) + 6.4cqh)">${wakeHtml(off === 'waking')}</div>`
      : `<div class="block pad">${ringHtml()}${corner('KEY_SOURCE', 'Input', 'source', 'tl')}${corner('KEY_MENU', 'Menu', 'menu', 'tr')}${corner('KEY_RETURN', 'Back', 'back', 'bl')}${corner('KEY_HOME', 'Home', 'home', 'br')}</div>`}
    <div class="two ${off ? 'faded' : ''}">
      <div class="block rock" role="group" aria-label="Volume">${K('KEY_VOLDOWN', 'Volume down', I('minus'), '', 1)}${K('KEY_MUTE', 'Mute', I('mute'), 'mid')}${K('KEY_VOLUP', 'Volume up', I('plus'), '', 1)}</div>
      <div class="block rock" role="group" aria-label="Channel">${K('KEY_CHDOWN', 'Channel down', I('down'), '', 1)}<span class="mid">CH</span>${K('KEY_CHUP', 'Channel up', I('up'), '', 1)}</div>
    </div>`,
  b: () => `<div class="well">${ringHtml()}</div>
    <div class="r3">${K('KEY_RETURN', 'Back', I('back'), 'cbtn')}${K('KEY_HOME', 'Home', I('home'), 'cbtn hm')}${K('KEY_MENU', 'Menu', I('menu'), 'cbtn')}</div>
    <div class="pdls">
      <div class="block pdl" role="group" aria-label="Volume">${K('KEY_VOLUP', 'Volume up', I('plus'), '', 1)}${K('KEY_MUTE', 'Mute', 'VOL' + I('mute'), 'mid')}${K('KEY_VOLDOWN', 'Volume down', I('minus'), '', 1)}</div>
      <div class="block pdl" role="group" aria-label="Channel">${K('KEY_CHUP', 'Channel up', I('up'), '', 1)}<span class="mid">CH</span>${K('KEY_CHDOWN', 'Channel down', I('down'), '', 1)}</div>
    </div>
    <div class="aks"><div style="display:contents" data-apps="3" data-named></div>
      <button type="button" class="ak" data-tab="apps">${I('apps', 'sm')}<span>All apps</span></button><button type="button" class="ak" data-tab="type">${I('keyboard', 'sm')}<span>Keyboard</span></button><button type="button" class="ak" data-tab="more"><span>1 2 3</span></button>
    </div>`,
  c: off => `<div class="block bar">${K('KEY_REWIND', 'Rewind', I('rw'))}${K('KEY_PLAY', 'Play', I('play'))}${K('KEY_PAUSE', 'Pause', I('pause'))}${K('KEY_FF', 'Fast forward', I('ff'))}<button type="button" data-tab="more" aria-label="More keys">${I('more')}</button></div>
    <div class="mainrow">
      ${off ? `<div class="block touch wakebox ${off}">${wakeHtml(off === 'waking')}</div>`
        : `<div class="block touch" id="touch" role="group" aria-label="Swipe to move, tap for OK"><canvas></canvas>${I('up', 'u')}${I('right', 'r')}${I('down', 'd')}${I('left', 'l')}<div class="say">Swipe to move, tap for OK</div></div>`}
      <div class="block rail" id="rail" role="group" aria-label="Volume"><i></i>${K('KEY_VOLUP', 'Volume up', I('plus'), '', 1)}<div class="lv"><output>VOL</output>${K('KEY_MUTE', 'Mute', I('mute'))}</div>${K('KEY_VOLDOWN', 'Volume down', I('minus'), '', 1)}</div>
    </div>
    <div class="ft">${K('KEY_RETURN', 'Back', I('back') + 'Back', 'block')}${K('KEY_HOME', 'Home', I('home') + 'Home', 'block')}<button type="button" class="block" data-tab="type">${I('keyboard')}Type</button><button type="button" class="block" data-tab="apps">${I('apps')}Apps</button></div>`,
};
let drawn = '';
function drawRemote(force) {                          // only when the layout really changes, never under a finger
  const st = lastStatus ? stateOf(lastStatus) : '', off = st === 'waking' ? 'waking' : st === 'offline' || st === 'standby' ? 'off' : '';
  document.body.classList.toggle('tvoff', !!off);
  const want = prefs.look + (prefs.look === 'b' ? '' : off);
  if (!force && (want === drawn || holdBtn || swipe)) return;
  drawn = want; stopHold(); swipe = null;
  $('#pane-remote').innerHTML = REMOTE[prefs.look](off);
  drawApps(); drawVolume();
}
function drawTop() {                                  // the lines at the top: the TV and how it's doing, or the page you're on
  const s = lastStatus || {}, ready = lastStatus && stateOf(s) === 'ready', tvName = s.name || 'TV Remote';
  let title = tvName, sub = statusLine;
  if (tab !== 'remote') title = { type: 'Type', apps: 'Apps', more: 'More' }[tab];
  else if (ready && liveApp) { if (prefs.look === 'c') { title = liveApp; sub = tvName; } else if (prefs.look === 'a') sub = 'Connected, ' + liveApp + ' is open'; }
  $('#tvname').textContent = title; $('#tvsub').textContent = sub;
  const n = $('#nowicon'), show = prefs.look === 'c' && ready && liveApp ? liveApp : '';
  if (n.dataset.app !== show) { n.dataset.app = show; n.textContent = ''; if (show) n.appendChild(appMark(show)); n.hidden = !show; }
  $$('[data-now]').forEach(t => { t.querySelector('small').hidden = !(ready && t.dataset.now === liveApp); });
}

/* ---------- volume level (where the TV tells it) ---------- */
let volume = null, muted = false, volTimer;
function drawVolume() {
  $$('[data-key=KEY_MUTE]').forEach(b => b.classList.toggle('muted', muted));
  const rail = $('#rail'); if (!rail) return;
  rail.style.setProperty('--v', (volume ?? 0) + '%'); $('output', rail).textContent = volume ?? 'VOL';
}
async function readVolume() {
  const j = await api('/api/volume'); if (!j.ok) return;
  volume = typeof j.volume === 'number' ? j.volume : null; muted = !!j.muted; drawVolume();
}
function readVolumeSoon() { clearTimeout(volTimer); volTimer = setTimeout(readVolume, 350); }

/* ---------- swipe surface ---------- */
const ARROW = { u: 'KEY_UP', r: 'KEY_RIGHT', d: 'KEY_DOWN', l: 'KEY_LEFT' };
const FIRST_STEP = 34, NEXT_STEP = 58, WAITING = 3;   // px to the first and to each further move; presses that may wait in line
let swipe = null, inLine = 0;
async function swipePress(key) {
  if (inLine >= WAITING) return false;                // never let a long swipe run on after the finger has stopped
  inLine++; buzz(10);
  try { return await press(key); } finally { inLine--; }
}
function light(dir) { $$('#touch>.i').forEach(x => x.classList.toggle('hit', x.classList.contains(dir))); }
function trail(cv, pts) {
  const w = cv.offsetWidth, h = cv.offsetHeight; cv.width = w * 2; cv.height = h * 2;
  const g = cv.getContext('2d'); g.scale(2, 2); if (!pts.length) return;
  if (pts.length > 2) {
    const n = pts.length, L = [], R = [];
    pts.forEach((p, i) => { const a = pts[Math.max(0, i - 1)], b = pts[Math.min(n - 1, i + 1)], dx = b[0] - a[0], dy = b[1] - a[1], l = Math.hypot(dx, dy) || 1, k = 1 + 12 * i / n; L.push([p[0] - dy / l * k, p[1] + dx / l * k]); R.unshift([p[0] + dy / l * k, p[1] - dx / l * k]); });
    const c = g.createLinearGradient(...pts[0], ...pts[n - 1]); c.addColorStop(0, 'rgba(143,188,255,0)'); c.addColorStop(1, 'rgba(143,188,255,.6)');
    g.fillStyle = c; g.beginPath(); L.concat(R).forEach((p, i) => i ? g.lineTo(...p) : g.moveTo(...p)); g.closePath(); g.fill();
  }
  const e = pts[pts.length - 1]; g.fillStyle = '#cfe2ff'; g.beginPath(); g.arc(e[0], e[1], 13, 0, 7); g.fill();
}
function swipeHold() {                                // finger resting after a swipe: keep going that way
  clearTimeout(swipe.timer);
  swipe.timer = setTimeout(async function again() { const me = swipe; if (!me || !me.dir) return; if (!await swipePress(ARROW[me.dir]) && inLine < WAITING) return; if (swipe === me) me.timer = setTimeout(again, 140); }, 480);
}
document.addEventListener('pointerdown', e => {
  if (swipe || e.button > 0) return;
  const t = e.target.closest('#touch'), rail = !e.target.closest('button') && e.target.closest('#rail'), box = t || rail;
  if (!box) return;
  const r = box.getBoundingClientRect(), p = [e.clientX - r.left, e.clientY - r.top];
  swipe = { id: e.pointerId, box, rail: !!rail, r, from: p, at: p, pts: [p], t0: e.timeStamp, dir: '', steps: 0 };
  if (t) { $('.say', t).style.opacity = 0; trail($('canvas', t), swipe.pts); }
});
document.addEventListener('pointermove', e => {
  if (!swipe || e.pointerId !== swipe.id) return;
  const p = [e.clientX - swipe.r.left, e.clientY - swipe.r.top], dx = p[0] - swipe.at[0], dy = p[1] - swipe.at[1];
  if (swipe.rail) { if (Math.abs(dy) >= 16) { swipe.at = p; swipe.steps++; swipePress(dy < 0 ? 'KEY_VOLUP' : 'KEY_VOLDOWN'); } return; }
  swipe.pts.push(p); if (swipe.pts.length > 26) swipe.pts.shift();
  trail($('canvas', swipe.box), swipe.pts);
  if (Math.max(Math.abs(dx), Math.abs(dy)) < (swipe.steps ? NEXT_STEP : FIRST_STEP)) return;
  swipe.dir = Math.abs(dx) > Math.abs(dy) ? (dx > 0 ? 'r' : 'l') : (dy > 0 ? 'd' : 'u');
  swipe.at = p; swipe.steps++; light(swipe.dir); swipePress(ARROW[swipe.dir]); swipeHold();
});
function swipeEnd(e) {
  const s = swipe; if (!s || e.pointerId !== s.id) return;
  swipe = null; clearTimeout(s.timer);
  if (s.rail) return;
  const [x, y] = s.from, w = s.r.width, h = s.r.height, still = Math.hypot(e.clientX - s.r.left - x, e.clientY - s.r.top - y) < 14;
  if (e.type === 'pointerup' && !s.steps && still && e.timeStamp - s.t0 < 700) {      // a tap: OK, or the arrow that was tapped
    const near = (cx, cy) => Math.hypot(x - cx, y - cy) < 38;
    const dir = near(w / 2, 36) ? 'u' : near(w / 2, h - 36) ? 'd' : near(36, h / 2) ? 'l' : near(w - 36, h / 2) ? 'r' : '';
    if (dir) light(dir);
    swipePress(dir ? ARROW[dir] : 'KEY_ENTER');
  }
  setTimeout(() => { if (!swipe && s.box.isConnected) { trail($('canvas', s.box), []); light('-'); } }, 220);
}
document.addEventListener('pointerup', swipeEnd); document.addEventListener('pointercancel', swipeEnd);

/* ---------- tabs ---------- */
let tab = localStorage.getItem('tvtab') || 'remote';
let appsLoaded = false;
function showTab(name, remember = true) {
  if (!$('#pane-' + name)) name = 'remote';
  if (tab === 'type' && name !== 'type') txt.blur();
  tab = name; if (remember) localStorage.setItem('tvtab', name);
  document.body.dataset.tab = name;
  $$('.pane').forEach(p => p.classList.toggle('on', p.dataset.pane === name));
  $$('.tab').forEach(t => t.setAttribute('aria-selected', String(t.dataset.tab === name)));
  $('main').scrollTop = 0; drawTop();
  if (name === 'apps' && !appsLoaded) { if (lastStatus && stateOf(lastStatus) === 'ready') loadApps(); else refresh(); }
  if (name === 'type') { renderKeyboard(); refresh(); }
}
document.addEventListener('click', e => { const t = e.target.closest('[data-tab]'); if (t && t !== document.body) { buzz(8); showTab(t.dataset.tab); } });
$('#backBtn').addEventListener('click', () => { buzz(8); showTab('remote'); });

/* ---------- press / hold-to-repeat ---------- */
let holdDelay = null, holdTick = null, holdBtn = null, inflight = false;
function stopHold() {
  clearTimeout(holdDelay); clearInterval(holdTick); holdDelay = holdTick = null;
  holdBtn?.classList.remove('is-pressed'); holdBtn = null;
}
document.addEventListener('pointerdown', e => {
  const b = e.target.closest('[data-key]');
  if (!b || e.button > 0) return;
  e.preventDefault();
  stopHold(); holdBtn = b; b.classList.add('is-pressed'); buzz(12);
  const key = b.dataset.key; press(key);
  if (b.hasAttribute('data-repeat')) {
    holdDelay = setTimeout(() => {
      holdTick = setInterval(async () => {
        if (inflight) return;
        inflight = true;
        try { if (!await press(key)) stopHold(); } finally { inflight = false; }   // don't keep repeating into a failure
      }, 140);
    }, 380);
  }
});
['pointerup', 'pointercancel'].forEach(t => document.addEventListener(t, stopHold));
window.addEventListener('blur', stopHold);
document.addEventListener('visibilitychange', () => { if (document.hidden) stopHold(); });
document.addEventListener('contextmenu', e => { if (e.target.closest('button')) e.preventDefault(); });
document.addEventListener('mousedown', e => { if (e.target.closest('[data-key]')) e.preventDefault(); });
document.addEventListener('click', e => { if (e.target.closest('[data-power]')) { buzz(22); power(); } });

/* ---------- typing: one keyboard, the method follows whatever is on the TV ---------- */
// YouTube, Prime Video and Couch TV draw their own keyboards, so there the remote steers them with arrow
// keys + OK. It starts by itself on a freshly opened search. Once a search has been sent, or the highlight was
// moved, the remote can't know where the highlight is, so it waits for one tap on Start.
// Everything else uses the TV's own keyboard, which takes the whole field contents in one command.
const txt = $('#txt'), kb = $('#kb'), kbhint = $('#kbhint'), kbStart = $('#kbstart');
let sendChain = Promise.resolve(), sendQueued = false, textTimer;
const OWN_KEYBOARD = { 'YouTube': 'A', 'Prime Video': 'a', 'Netflix': 'a', 'Couch TV': 'q', 'Hotstar': 'A' };   // app -> key highlighted when search opens
let kbTarget = 'tv';            // 'tv', or one of the apps above
let offered = [];               // apps the TV can't report as on screen (Couch TV, Hotstar), offered as buttons
let chosen = null;              // ...and the one picked, which we're now typing into
let liveApp = null;             // name of the app on screen
let tvKeyboard = false;         // the TV's own keyboard is open
let typist = { armed: false };  // YouTube steering state, as the server reports it
let blocked = '';               // '' = may start by itself; 'searched' | 'lost' = needs a tap on Start
let lastSent = '';              // '' means the next keystroke begins a new query
let epoch = 0;                  // bumped when we change the typist ourselves, so older status replies are ignored for it

function renderKeyboard() {
  let title, state, kind = '', icon = 'i-keyboard', start = false;
  const steering = kbTarget !== 'tv';
  if (steering) {
    title = kbTarget;
    if (typist.armed) {
      kind = 'on'; icon = 'i-check';
      state = typist.busy ? 'Typing… highlight is on ' + typist.cursor : 'Typing into ' + kbTarget + ' search';
    } else if (blocked === 'searched') {
      icon = 'i-search'; start = true; state = 'Search sent. For another, put the highlight on ' + OWN_KEYBOARD[kbTarget] + ', then tap Start.';
    } else if (blocked === 'lost') {
      kind = 'err'; icon = 'i-warn'; start = true; state = typist.error || 'The highlight was moved. Put it back on ' + OWN_KEYBOARD[kbTarget] + ', then tap Start.';
    } else {
      state = 'Open Search on the TV (' + OWN_KEYBOARD[kbTarget] + ' highlighted), then just type.';
    }
  } else if (tvKeyboard) {
    kind = 'on'; icon = 'i-check'; title = 'TV keyboard is open'; state = 'Type away. It appears on the TV.';
  } else if (offered.length) {
    title = 'TV keyboard';
    state = 'In ' + offered.join(' or ') + '? Open its Search, then tap its name.';
  } else {
    title = liveApp || 'TV keyboard';
    state = liveApp ? liveApp + ' may use its own keyboard. If nothing appears, use the pad below.'
                    : 'Open a text box on the TV, then type.';
  }
  $('#kbcard').className = 'status-card' + (kind ? ' ' + kind : '');
  $('#kbbadge').innerHTML = '<use href="#' + icon + '"/>';
  $('#kbTitle').textContent = title;
  $('#kbstate').textContent = state;
  kbStart.hidden = !start;
  renderPicks(!steering && !tvKeyboard ? offered : []);
  txt.placeholder = steering ? 'Search ' + kbTarget : 'Type text for the TV';
  kb.classList.toggle('live', kind === 'on');
  kbhint.textContent = kbTarget === 'YouTube' ? 'Letters appear one at a time, a little behind you. Enter runs the search.'
    : steering ? 'Letters appear one at a time and results update as you type. Pick one with the pad below.' : 'Enter submits on the TV.';
}

let picksShown = '';
function renderPicks(apps) {
  const box = $('#kbpick');
  box.hidden = !apps.length;
  if (apps.join() === picksShown) return;           // don't rebuild under the user's finger
  picksShown = apps.join(); box.textContent = '';
  for (const app of apps) {
    const b = document.createElement('button');
    b.type = 'button'; b.className = 'btn'; b.dataset.app = app; b.textContent = app; b.prepend(appMark(app));
    b.addEventListener('click', () => { chosen = kbTarget = app; offered = []; startTyping(); });
    box.appendChild(b);
  }
}

function syncKeyboard(s, current) {       // called with every status reply
  if (s.state && (!s.withApp || s.state !== 'ready')) {     // no look at the TV's screen in this one: keep what we know
    if (current && s.typing) {
      if (typist.armed && !s.typing.armed && !blocked) blocked = s.typing.error ? 'lost' : 'searched';
      typist = blocked ? { armed: false, error: s.typing.error || typist.error } : s.typing;
    }
    return renderKeyboard();
  }
  const maybe = s.maybe || [];
  if (chosen && (s.keyboard || s.app || !maybe.includes(chosen))) chosen = null;
  const target = (!s.keyboard && (OWN_KEYBOARD[s.app] ? s.app : chosen)) || 'tv';
  offered = !s.keyboard && !chosen && !s.app ? maybe : [];
  if (current) {
    const now = s.typing || { armed: false };
    if (typist.armed && !now.armed && !blocked) blocked = now.error ? 'lost' : 'searched';
    typist = blocked ? { armed: false, error: now.error || typist.error } : now;
  }
  const app = s.app || null, opened = !!s.keyboard && !tvKeyboard, closed = !s.keyboard && tvKeyboard;
  const elsewhere = target !== kbTarget || app !== liveApp;
  if (elsewhere || opened || closed) {      // a different place to type: start afresh
    if (kbTarget !== 'tv' && target !== kbTarget) { epoch++; api('/api/type/stop', {}); }
    if (lastSent) txt.value = '';           // drop text that went somewhere else, never text not yet sent
    if (elsewhere) { blocked = ''; typist = { armed: false }; }
    kbTarget = target; lastSent = '';
  }
  tvKeyboard = !!s.keyboard; liveApp = app; drawTop();
  if (opened && tab === 'type' && !document.hidden) txt.focus({ preventScroll: true });
  renderKeyboard();
}

async function typeOnScreen(value) {
  if (!typist.armed) {
    if (blocked || !value) return renderKeyboard();     // waiting for Start, or nothing to type yet
    epoch++;
    const a = await api('/api/type/arm', { app: kbTarget });     // fresh search keyboard: first key highlighted, box empty
    epoch++;
    if (!a.ok) return handleFailure(a);
    typist = a.typing;
  }
  const j = await api('/api/type', { text: value });
  if (!j.ok) { blocked = 'lost'; typist = { armed: false, error: j.error }; handleFailure(j); return renderKeyboard(); }
  typist = j.typing;
  if (j.dropped) toast(kbTarget + "'s keyboard doesn't have: " + [...j.dropped].join(' '), 'info');
  renderKeyboard();
}

function sendText() {
  // Requests must reach the TV in order. Keep at most one send queued behind the running one;
  // it reads the newest text when its turn comes, so quick typing coalesces safely.
  if (sendQueued) return sendChain;
  sendQueued = true;
  sendChain = sendChain.then(async () => {
    if (!lastSent) await refresh(true);    // new query: make sure we know what's on the TV right now
    sendQueued = false;
    const value = txt.value;
    lastSent = value;
    if (kbTarget !== 'tv') return typeOnScreen(value);
    const j = await api('/api/text', { text: value });
    if (!j.ok) handleFailure(j);
  }).catch(() => { sendQueued = false; });
  return sendChain;
}
txt.addEventListener('input', () => { clearTimeout(textTimer); textTimer = setTimeout(sendText, 90); });
kb.addEventListener('submit', async e => {
  e.preventDefault(); clearTimeout(textTimer);
  await sendText();
  if (kbTarget !== 'tv' && kbTarget !== 'YouTube') { txt.blur(); return; }   // no Search button: results are live
  if (kbTarget === 'YouTube') {
    if (!typist.armed) return;
    epoch++;
    const j = await api('/api/type/submit', {});
    epoch++;
    if (!j.ok) return handleFailure(j);
    blocked = 'searched'; typist = { armed: false }; txt.value = ''; lastSent = '';
    return renderKeyboard();
  }
  await new Promise(r => setTimeout(r, 150));
  if (await press('KEY_ENTER')) { txt.value = ''; lastSent = ''; }
});
$('#txtgo').addEventListener('click', () => { buzz(12); kb.requestSubmit(); });
$('#txtclear').addEventListener('click', () => {
  buzz(8); clearTimeout(textTimer); txt.value = '';
  if (kbTarget === 'tv' || typist.armed) sendText(); else lastSent = '';   // not typing yet: just empty the phone box
  txt.focus();
});
['#txtgo', '#txtclear'].forEach(s => $(s).addEventListener('mousedown', e => e.preventDefault()));  // keep the phone keyboard up
async function startTyping() {      // the person confirms: that app's search is open with its first key highlighted
  epoch++;
  const j = await api('/api/type/arm', { app: kbTarget });
  epoch++;
  if (!j.ok) return handleFailure(j);
  buzz(15); blocked = ''; typist = j.typing; txt.value = ''; lastSent = ''; renderKeyboard(); txt.focus();
}
kbStart.addEventListener('click', startTyping);

/* ---------- apps ---------- */
const BRAND = { couch:'#6d5ae0', netflix:'#e50914', youtube:'#ff1f3d', prime:'#1a98ff', apple:'#2b2d33', disney:'#1237c8', spotify:'#1db954',
  hotstar:'#1f2a6b', jio:'#c2185b', zee:'#6a1b9a', sony:'#1e88e5', browser:'#2a7de1', gallery:'#7e57c2', music:'#e53935', settings:'#546e7a' };
function brandColor(name) {
  const n = name.toLowerCase();
  for (const k in BRAND) if (n.includes(k)) return BRAND[k];
  let h = 0; for (const c of n) h = (h * 31 + c.charCodeAt(0)) % 360;
  return 'hsl(' + h + ' 45% 42%)';
}
const ICON_FOR = [['netflix', 'netflix'], ['youtube', 'youtube'], ['prime video', 'prime'], ['apple tv', 'appletv'], ['disney', 'disney'], ['hotstar', 'hotstar'], ['spotify', 'spotify'], ['couch tv', 'couch']];
function appMark(name) {                              // the app's own icon, or its first letter on its colour
  const el = document.createElement('span'), n = name.toLowerCase().trim(); el.className = 'mark';
  const hit = !/youtube (music|kids|tv)/.test(n) && ICON_FOR.find(([part]) => n.includes(part)), src = hit && 'icons/' + hit[1] + '.webp';
  if (src) { const im = document.createElement('img'); im.alt = ''; im.draggable = false; im.src = src; el.appendChild(im); }
  else { el.textContent = name.trim().charAt(0).toUpperCase(); el.style.background = brandColor(name); }
  return el;
}
let apps = [];                                        // remembered, so the icons are there the moment the app opens
try { apps = JSON.parse(localStorage.getItem('tvapps') || '[]').filter(a => a && a.id && a.name); } catch { apps = []; }
let appsBusy = false, appsNote = '';
async function openApp(a) {
  buzz(14);
  const r = await api('/api/app', { id: a.id });
  if (!r.ok) return handleFailure(r);
  toast('Opening ' + a.name + '…', 'info'); appAt = 0;
}
function appButton(a, cls, named) {
  const b = document.createElement('button'); b.type = 'button'; b.className = cls; b.setAttribute('aria-label', a.name); b.appendChild(appMark(a.name));
  if (named) { const s = document.createElement('span'); s.textContent = a.name; b.appendChild(s); }
  b.addEventListener('click', () => openApp(a)); return b;
}
function drawApps() {
  $$('#pane-remote [data-apps]').forEach(box => {
    const named = 'named' in box.dataset, some = apps.slice(0, +box.dataset.apps); box.textContent = '';
    some.forEach(a => box.appendChild(appButton(a, named ? 'ak' : '', named)));
    if (!named) { box.hidden = !some.length && appsLoaded; box.style.justifyContent = some.length < 5 ? 'space-evenly' : ''; }
  });
  const grid = $('#apps'); grid.textContent = '';
  if (!apps.length) {
    if (appsNote) { const d = document.createElement('div'); d.className = 'empty'; d.textContent = appsNote; grid.appendChild(d); }
    else grid.innerHTML = '<div class="skel"></div>'.repeat(4);
    return;
  }
  for (const a of apps) {
    const b = appButton(a, 'tile', true); b.dataset.now = a.name;
    const s = document.createElement('small'); s.textContent = 'On screen now'; s.hidden = true; b.lastChild.appendChild(s); grid.appendChild(b);
  }
  grid.insertAdjacentHTML('beforeend', `<button type="button" class="tile" data-key="KEY_SOURCE" aria-label="Input"><span class="plain">${I('source')}</span><span>Input</span></button>`);
  drawTop();
}
async function loadApps(force) {
  if (appsBusy) return; appsBusy = true;
  try {
    const j = await api('/api/apps' + (force ? '?refresh=1' : '')), got = (j.ok && j.apps) || [];
    appsNote = got.length ? '' : j.ok ? 'The TV did not list any apps.' : (j.error || 'Apps unavailable.');
    if (got.length) {
      appsLoaded = true;
      const fav = ['netflix', 'youtube', 'prime video', 'couch tv', 'apple tv', 'disney', 'spotify'];
      const rank = a => { const i = fav.findIndex(f => a.name.toLowerCase().includes(f)); return i < 0 ? 99 : i; };
      got.sort((a, b) => rank(a) - rank(b) || a.name.localeCompare(b.name));
      if (JSON.stringify(got) === JSON.stringify(apps) && $('#apps').children.length) return;
      apps = got; localStorage.setItem('tvapps', JSON.stringify(apps));
    } else if (force) toast(appsNote);
    drawApps();
  } finally { appsBusy = false; }
}
$('#appsRefresh').addEventListener('click', async () => { buzz(8); const b = $('#appsRefresh'); b.disabled = true; appsLoaded = false; await loadApps(true); b.disabled = false; });

/* ---------- pairing ---------- */
let pairing = false;
// One banner, driven by what the TV is doing. While a request is waiting on the TV there is no button,
// because a second request would mean a second popup.
const PAIR_TEXT = {
  waiting:  '<b>Look at the TV</b> and choose <b>Allow</b>. You only need to do this once.',
  refused:  '<b>The TV isn\u2019t accepting this phone.</b> Tap Pair, then choose <b>Allow</b> on the TV.',
  unpaired: '<b>Pair this phone with your TV.</b> Tap Pair, then choose <b>Allow</b> on the TV.',
};
const NEW_WIFI = {                                    // the TV takes a phone on another Wi-Fi for another phone
  waiting:  '<b>New Wi-Fi for your TV.</b> Choose <b>Allow</b> on the TV. It asks once for each Wi-Fi.',
  refused:  '<b>Your TV doesn\u2019t know this Wi-Fi yet.</b> Tap Pair, then choose <b>Allow</b> on the TV, once.',
};
function showPairing(state) {
  if (!PAIR_TEXT[state]) { showBanner(false); return; }
  showBanner(true, (lastStatus && lastStatus.new_wifi && NEW_WIFI[state]) || PAIR_TEXT[state]);
  $('#pairbtn').hidden = state === 'waiting';
}
async function pair() {
  if (pairing) return; pairing = true;
  if (!(lastStatus && lastStatus.connected)) toast('Asking the TV…', 'info');
  const j = await api('/api/pair', {});
  pairing = false;
  if (j.ok) { showBanner(false); toast(j.already ? 'Already paired. Nothing to allow.' : 'Paired. The TV won\u2019t ask again.', 'good'); appsLoaded = false; }
  else toast(j.error || 'Pairing failed');
  refresh();
}
$('#pairbtn').addEventListener('click', pair);

/* ---------- status ---------- */
let statusLine = 'Connecting…';
function setStatus(kind, sub) { $('#dot').className = 'dot ' + kind; statusLine = sub; drawRemote(); drawTop(); }
let lastStatus = null, looking = null, noticeSeen = null, appAt = 0;
const STATES = {                                 // state -> [dot, line under the TV's name]
  ready:      ['ok',   'Connected'],
  connecting: ['wait', 'Connecting…'],
  waking:     ['wait', 'Waking the TV…'],
  standby:    ['warn', 'Asleep · tap Power to wake it'],
  offline:    ['bad',  'Off · tap Power to wake it'],
  'no-wifi':  ['bad',  'This phone isn\u2019t on Wi-Fi'],
  searching:  ['wait', 'Looking for your TV…'],
  'no-tv':    ['bad',  'No TV set up · tap here'],
  asking:     ['warn', 'Choose Allow on the TV'],
  refused:    ['warn', 'Not accepted by the TV'],
  unpaired:   ['warn', 'Needs pairing'],
};
function stateOf(s) {                            // the web server doesn't send a state: work it out
  if (s.state) return s.state;
  return !s.reachable ? 'offline' : s.auth === 'waiting' ? 'asking' : s.auth === 'refused' ? 'refused' : !s.paired ? 'unpaired'
    : s.power === 'standby' ? 'standby' : s.connected ? 'ready' : 'connecting';
}
// Never two at once: a second caller gets the answer that's already on its way, unless it needs a newer one.
function refresh(newest) {
  if (looking && !newest) return looking;
  const run = (looking || Promise.resolve()).then(readStatus).catch(e => console.error(e));   // never leaves the page stuck
  const mine = looking = run.finally(() => { if (looking === mine) looking = null; });
  return mine;
}
async function readStatus() {
  const at = epoch;
  // Which app is on the TV: always while typing, otherwise a look every 8 s (and never while the link is still coming up).
  const withApp = tab === 'type' || (lastStatus && stateOf(lastStatus) === 'ready' && Date.now() - appAt > 8000);
  const j = await api('/api/status' + (withApp ? '?app=1' : ''));
  if (withApp) appAt = Date.now();
  if (!j.ok) { setStatus('bad', j.offline ? 'Remote server offline' : 'Not responding, trying again…'); return; }
  const s = lastStatus = j.status, state = stateOf(s);
  const [dot, line] = STATES[state] || STATES.connecting;
  if (state !== 'ready') { volume = null; liveApp = tab === 'type' ? liveApp : null; }
  setStatus(dot, line);
  if (!pairing || state === 'asking' || state === 'ready') showPairing(s.auth);
  if (s.notice_id && noticeSeen !== null && s.notice_id !== noticeSeen && s.notice) toast(s.notice);
  noticeSeen = s.notice_id || 0;
  syncKeyboard(s, at === epoch);
  if (state === 'ready') {
    if (!appsLoaded) loadApps();
    if (prefs.look === 'c' ? withApp || volume === null : false) readVolume();
    if (!prefs.told) { prefs.told = true; store.write(prefs); toast('New: three looks. Tap the TV\u2019s name.', 'info'); }
  }
  if ($('#sheet').classList.contains('on')) fillFacts();
}

/* ---------- settings sheet ---------- */
const sheet = $('#sheet'), scrim = $('#scrim');
function fillFacts() {
  const s = lastStatus || {};
  const dl = $('#tvfacts'); dl.textContent = '';
  const rows = [['Name', s.name || '—'], ['Model', s.model || '—'], ['Address', s.ip || '—'],
                ['Status', lastStatus ? (STATES[stateOf(s)] || STATES.connecting)[1] : 'Connecting…']];
  for (const [k, v] of rows) { const a = document.createElement('dt'), b = document.createElement('dd'); a.textContent = k; b.textContent = v; dl.append(a, b); }
  if (document.activeElement !== $('#ipInput')) $('#ipInput').value = s.ip || '';
}
function openSheet(e) { fillFacts(); toastEl.className = ''; sheet.scrollTop = e && e.currentTarget.dataset.sheet === 'tv' ? $('#tvpart').offsetTop - 14 : 0; sheet.classList.add('on'); scrim.classList.add('on'); sheet.setAttribute('aria-hidden', 'false'); }
function closeSheet() { sheet.classList.remove('on'); scrim.classList.remove('on'); sheet.setAttribute('aria-hidden', 'true'); }
$$('[data-sheet]').forEach(b => b.addEventListener('click', openSheet));
$('#brand').addEventListener('click', openSheet);
$('#sheetClose').addEventListener('click', closeSheet);
scrim.addEventListener('click', closeSheet);
$('#repair').addEventListener('click', () => { closeSheet(); pair(); });
$('#ipSave').addEventListener('click', async () => {
  const ip = $('#ipInput').value.trim();
  if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(ip)) return toast('Enter the TV address like 192.168.1.2');
  const j = await api('/api/config', { ip });
  if (!j.ok) return toast(j.error || 'Could not save');
  toast('Saved. Checking the TV…', 'info'); appsLoaded = false; refresh();
});
$('#findTv').addEventListener('click', async () => {
  const b = $('#findTv'); b.disabled = true; toast('Looking for Samsung TVs on this Wi-Fi…', 'info');
  const j = await api('/api/discover', {});
  b.disabled = false;
  if (!j.ok) return toast(j.error || 'Search failed');
  if (!j.tvs || !j.tvs.length) return toast('No Samsung TV answered. Is it on, and is this phone on the same Wi-Fi?');
  const mine = j.tvs.find(t => t.mine) || (j.tvs.length === 1 ? j.tvs[0] : null);
  if (mine) return useTv(mine);
  const box = $('#tvlist'); box.textContent = ''; box.hidden = false; toast('Found ' + j.tvs.length + ' TVs. Tap yours.', 'info');
  for (const t of j.tvs) {
    const p = document.createElement('button'); p.type = 'button'; p.className = 'btn ghost'; p.textContent = (t.name || 'Samsung TV') + ' · ' + t.ip;
    p.addEventListener('click', () => useTv(t)); box.appendChild(p);
  }
});
async function useTv(t) {
  $('#tvlist').hidden = true;
  const r = await api('/api/config', { ip: t.ip });
  if (!r.ok) return toast(r.error || 'Could not save');
  $('#ipInput').value = t.ip; toast('Found ' + (t.name || 'your TV') + ' at ' + t.ip, 'good'); appsLoaded = false; refresh(true);
}
// The diary explains a "sometimes it doesn't work": it lists what the connection did, never what was typed or pressed.
$('#shareLog').addEventListener('click', async () => {
  const j = await api('/api/log');
  if (!j.ok) return toast(j.error || 'No log available');
  if (native && native.share) return native.share('TV Remote connection log', j.log);
  try { await navigator.clipboard.writeText(j.log); toast('Log copied.', 'good'); } catch { toast('Could not copy the log.'); }
});
if (native) {
  $('#volkeysRow').hidden = false;
  const sw = $('#volkeys'); sw.setAttribute('aria-checked', String(!!native.getVolumeKeys()));
  sw.addEventListener('click', () => { const on = sw.getAttribute('aria-checked') !== 'true'; sw.setAttribute('aria-checked', String(on)); native.setVolumeKeys(on); buzz(8); });
}
$('#about').textContent = 'TV Remote' + (native && native.version ? ' ' + native.version() : '') + ' · Made by Rahul Ban';
if (native && native.openProject) { $('#project').hidden = false; $('#project').addEventListener('click', () => native.openProject()); }

/* ---------- updates (the Android app only; the app does the work, this shows it) ---------- */
let update = null;
function drawUpdate() {
  if (!native || !native.update) return;
  try { update = JSON.parse(native.update()); } catch { return; }
  const u = update, v = 'Version ' + u.version;
  $('#updates').hidden = false;
  $('#updateText').textContent = u.error ? u.error
    : u.state === 'checking' ? 'Looking for a new version…'
    : u.state === 'downloading' ? 'Downloading version ' + u.version + '… ' + u.percent + '%'
    : u.state === 'ready' ? (u.auto && u.silent ? v + ' is ready. It installs when you leave the app.' : v + ' is ready.')
    : u.state === 'installing' ? 'Installing. The app closes for a moment.'
    : 'You have version ' + u.current + '.';
  const b = $('#updateBtn'); b.textContent = u.state === 'ready' ? 'Update now' : 'Check for updates'; b.disabled = ['checking', 'downloading', 'installing'].includes(u.state);
  $('#updateNotes').textContent = u.state === 'ready' ? u.notes.replace(/[#*`]/g, '').trim().slice(0, 400) : '';
  $('#autoUpdate').setAttribute('aria-checked', String(!!u.auto));
  // Only bother the person where Android needs them: otherwise it installs by itself.
  $('#updateBar').hidden = !(u.state === 'ready' && !(u.auto && u.silent)) || !$('#banner').hidden;
  $('#updateBarText').innerHTML = '<b></b> ' + (u.allowed ? 'The app closes for a moment.' : 'Android asks you once to allow updates from this app.');
  $('#updateBarText b').textContent = v + ' is ready.';
  document.body.classList.toggle('hasbanner', !$('#banner').hidden || !$('#updateBar').hidden);
}
window.__tvUpdate = drawUpdate;                      // the app calls this whenever something about updates changes
$('#updateBtn').addEventListener('click', () => { buzz(8); if (update && update.state === 'ready') native.updateInstall(); else native.updateLook(); });
$('#updateBarBtn').addEventListener('click', () => { buzz(8); native.updateInstall(); });
$('#autoUpdate').addEventListener('click', () => { buzz(8); native.updateAuto($('#autoUpdate').getAttribute('aria-checked') !== 'true'); drawUpdate(); });
function welcomeBack() {                             // first start after an update
  drawUpdate();
  if (update && update.from) { toast('Updated to version ' + update.current + '.', 'good'); native.updateSeen(); }
}
// Android back button: close the sheet, or go back to the Remote tab, else let the app close.
window.__tvBack = () => {
  if (sheet.classList.contains('on')) { closeSheet(); return true; }
  if (tab !== 'remote') { showTab('remote'); return true; }
  return false;
};

/* ---------- desktop keyboard ---------- */
const KEYMAP = { ArrowUp:'KEY_UP', ArrowDown:'KEY_DOWN', ArrowLeft:'KEY_LEFT', ArrowRight:'KEY_RIGHT', Enter:'KEY_ENTER',
  Escape:'KEY_RETURN', Backspace:'KEY_RETURN', '+':'KEY_VOLUP', '=':'KEY_VOLUP', '-':'KEY_VOLDOWN', '_':'KEY_VOLDOWN',
  PageUp:'KEY_CHUP', PageDown:'KEY_CHDOWN', m:'KEY_MUTE', h:'KEY_HOME' };
document.addEventListener('keydown', e => {
  if (e.ctrlKey || e.metaKey || e.altKey || e.target.closest('summary,input,textarea')) return;
  if (e.key === 'Escape' && sheet.classList.contains('on')) { closeSheet(); return; }
  const btn = e.target.closest('button');
  if (btn && (e.key === 'Enter' || e.key === ' ')) {
    if (btn.dataset.key) { e.preventDefault(); if (!e.repeat) press(btn.dataset.key); }
    return;
  }
  if (e.key === 't' || e.key === 'T') { e.preventDefault(); showTab('type'); txt.focus(); return; }
  const key = KEYMAP[e.key] || (/^[0-9]$/.test(e.key) ? 'KEY_' + e.key : null);
  if (!key) return;
  e.preventDefault(); press(key);
});

/* ---------- start ---------- */
applyLook();
renderKeyboard();
showTab(tab, false);
welcomeBack();
refresh();
(async function poll() {
  for (;;) {
    const busy = !lastStatus || stateOf(lastStatus) !== 'ready';
    await new Promise(r => setTimeout(r, busy ? 1000 : tab === 'type' ? 1500 : 2500));
    if (document.hidden) continue;
    try { await refresh(); } catch (e) { console.error(e); }
  }
})();
document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(true); });
window.__tvWake = () => { drawUpdate(); refresh(true); };            // the Android app calls this when it comes back on screen
window.__tvNote = json => { try { handleFailure(JSON.parse(json)); } catch { refresh(); } };   // ...and this when a volume-button press failed
