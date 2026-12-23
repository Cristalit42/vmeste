// Синхронизация и окошко «Вместе».
// Ведущий — тот, кто последним что-то нажал. Остальные подстраиваются под него.
(() => {
  const now = () => performance.timeOrigin + performance.now();
  const ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
  const norm = v => String(v || '').toLowerCase().replace(/ё/g, 'е').replace(/[^\p{L}\p{N}]+/gu, '');
  const base = v => norm(String(v || '').replace(/[([].*?[)\]]/g, '')) || norm(v);
  const artists = v => String(v || '').split(/,|;|&|\/| feat\.? | ft\.? /i).map(norm).filter(Boolean);
  const keyOf = s => `${artists(s.artist).join()}|${norm(s.title)}`;
  function same(a, b) {
    if (a.id && b.id && a.id === b.id) return true;
    if (base(a.title) !== base(b.title)) return false;
    const x = artists(a.artist), y = artists(b.artist);
    return !x.length || !y.length || x.some(v => y.includes(v));
  }
  const me = Math.random().toString(36).slice(2, 12);

  // --- плеер ---
  let answer = null;
  document.addEventListener('ymt-state', e => { answer = e.detail; });
  const cmd = (type, data) => document.dispatchEvent(new CustomEvent('ymt-cmd', { detail: JSON.stringify({ type, ...data }) }));
  const snap = () => { answer = null; cmd('get'); return answer ? JSON.parse(answer) : null; };

  // --- состояние ---
  let room = null, code = '', name = 'Гость', trim = 0;
  let on = false;              // переключатель «слушать вместе»: пока выключен, плеер не трогаем
  const gone = new Set();
  let sent = 0;                // номер сообщения: через два сервера они могут прийти не по порядку
  let accepted = '', aloneSince = 0, notice = '';
  let peers = new Map();       // id -> {name, seen, on, no, offset, samples}
  let shared = null;           // {rev, by, id, album, title, artist, playing, pos, dur, ts}
  let prev = null, joinedAt = 0, lastBeat = 0, lastPing = 0;
  let lastCmd = 0, lastToggle = 0, lastSeek = 0, pendingClaim = 0;
  let seekLead = 0.1, seekCheck = false, fineSeeks = 0;
  let aligned = false, loading = null, rateNow = 1, status = '';

  const leading = () => shared?.by === me;
  const online = id => { const p = peers.get(id); return !!p && now() - p.seen < 20000; };
  const send = m => room?.send({ ...m, from: me, name, on, n: ++sent });
  const act = (type, data) => { lastCmd = now(); cmd(type, data); };
  const setRate = r => { if (r !== rateNow) { rateNow = r; cmd('rate', { rate: r }); } };

  function broadcast(s, claim) {
    shared = {
      rev: (shared?.rev || 0) + (claim ? 1 : 0), by: me,
      id: s.id, album: s.album, title: s.title, artist: s.artist,
      playing: s.playing, pos: s.pos, dur: s.dur, ts: s.ts,
    };
    accepted = keyOf(shared);
    lastBeat = now(); aligned = true; loading = null;
    setRate(1); cmd('mute', { on: false });
    send({ k: 'state', s: { ...shared, pos: Math.round(s.pos * 1000), dur: Math.round(s.dur * 1000) } }); // между устройствами всё в миллисекундах
  }

  // --- сообщения ---
  const validState = s => s && Number.isFinite(s.rev) && typeof s.by === 'string' && typeof s.title === 'string' && s.title && (!s.id || /^[\w-]+$/.test(s.id)) &&
    (!s.album || /^\d+$/.test(s.album)) && Number.isFinite(s.pos) && Number.isFinite(s.ts);

  function onMessage(m, at) {
    if (typeof m.from !== 'string' || m.from === me) return;
    if (m.k === 'bye') { peers.delete(m.from); gone.add(m.from); return render(); }
    if (gone.has(m.from)) return; // запоздавшее сообщение ушедшего
    let p = peers.get(m.from);
    const fresh = !p;
    if (!p) peers.set(m.from, p = { samples: [], offset: null });
    p.name = String(m.name || 'Гость').slice(0, 24); p.seen = now();
    if (!(m.n > (p.n || 0))) { if (m.k !== 'ping' && m.k !== 'pong') return; } else { p.n = m.n; presence(p, m.on === true); }
    if (m.k === 'no' && on) { p.no = true; if (![...peers.values()].some(x => x.on)) setOn(false, `${p.name} сейчас не может`); }

    if (m.k === 'hello') { send({ k: 'here' }); if (leading()) beat(); }
    if (m.k === 'ping') send({ k: 'pong', to: m.from, t0: m.t0, t1: at });
    if (m.k === 'pong' && m.to === me) {
      const rtt = at - m.t0;
      if (rtt >= 0 && rtt < 10000) {
        p.samples = p.samples.filter(x => at - x.at < 90000).slice(-15);
        p.samples.push({ rtt, at, off: m.t1 - (m.t0 + at) / 2 });
        p.offset = p.samples.reduce((a, b) => (b.rtt < a.rtt ? b : a)).off; // самый быстрый ответ — самый точный
      }
    }
    if (m.k === 'state' && validState(m.s) && m.s.by === m.from) {
      p.track = m.s.title;
      if (!on) return render();
      const s = { ...m.s, pos: m.s.pos / 1000, dur: (+m.s.dur || 0) / 1000 };
      const newer = !shared || s.rev > shared.rev || (s.rev === shared.rev && s.by >= shared.by);
      if (newer) {
        if (!shared || keyOf(s) !== keyOf(shared)) { aligned = false; loading = null; fineSeeks = 0; }
        shared = s;
        tick();
      } else if (leading()) beat(); // у собеседника старая версия — поправим
    }
    if (fresh) { burst(); render(); }
  }
  // Кто-то включил или выключил совместное прослушивание
  function presence(p, v) {
    const was = p.on; p.on = v;
    if (v === was) return;
    if (!v) { p.dismissed = false; p.track = ''; }
    if (was && !v && on && ![...peers.values()].some(x => x.on)) setOn(false, `${p.name} больше не слушает вместе`);
    render();
  }
  const inviter = () => (on ? null : [...peers.values()].find(p => p.on && !p.dismissed && now() - p.seen < 30000));
  function setOn(v, why) {
    if (on === v) return;
    on = v; notice = why || '';
    shared = null; prev = null; aligned = false; loading = null; accepted = ''; pendingClaim = 0;
    joinedAt = aloneSince = now();
    if (!v) { setRate(1); cmd('mute', { on: false }); status = ''; }
    for (const p of peers.values()) p.no = false;
    try { sessionStorage.setItem('ymt-on', v ? '1' : ''); } catch {}
    send({ k: 'here' }); if (v) burst();
    render();
  }
  // Сколько раз страница загрузилась за последнюю минуту
  const reloads = () => { try { return JSON.parse(sessionStorage.getItem('ymt-times') || '[]').filter(x => Date.now() - x < 60000).length; } catch { return 0; } };
  try { sessionStorage.setItem('ymt-times', JSON.stringify([...JSON.parse(sessionStorage.getItem('ymt-times') || '[]'), Date.now()].slice(-10))); } catch {}
  const ping = () => { lastPing = now(); send({ k: 'ping', t0: now() }); };
  const burst = () => { for (let i = 0; i < 6; i++) setTimeout(ping, i * 350); };
  function beat() { const s = snap(); if (s?.id && s.ready && !s.ended) broadcast(s, false); }

  // --- главный цикл ---
  function tick() {
    if (!room) return;
    const t = now();
    for (const [id, p] of peers) if (t - p.seen > 150000) peers.delete(id);
    if (t - lastPing > (on ? 5000 : 15000)) ping();
    if (!on) return render();
    const partners = [...peers.values()].filter(p => p.on).length;
    if (partners) aloneSince = t;
    else if (t - aloneSince > 600000) return setOn(false, 'Никто не присоединился, выключил');

    const s = snap();
    if (!s) return;
    const old = prev; prev = s;
    if (detect(old, s, t)) return render();

    if (leading()) {
      status = partners ? 'Ты ведёшь — остальные слышат то же самое' : waiting();
      if (t - lastBeat > 3000) beat();
    } else if (!shared) {
      status = partners ? 'Подключаюсь к музыке…' : s.playing ? waiting() : 'Включи любой трек — он заиграет у обоих';
      if (partners && t - joinedAt > 6000) status = 'Включите любой трек — он заиграет у обоих';
      // в комнате тишина, а у меня уже играет музыка — делюсь ей
      if (t - joinedAt > (partners ? 6000 : 500) && room.online && s.playing && s.ready) broadcast(s, true);
    } else if (!online(shared.by)) {
      setRate(1); cmd('mute', { on: false });
      status = 'Ведущий отключился — музыка играет дальше';
      const first = [me, ...[...peers.keys()].filter(id => online(id) && peers.get(id).on)].sort()[0] === me;
      if (t - joinedAt > 6000 && first && s.playing && s.ready) broadcast(s, true);
    } else follow(s, t);
    render();
  }

  const waiting = () => peers.size ? `Жду ответа: ${[...peers.values()].map(p => p.name).join(', ')}` : 'Второй не на связи. Приглашение придёт, когда он появится';

  // Человек сам что-то нажал? Тогда он становится ведущим.
  function detect(old, s, t) {
    if (pendingClaim) {
      if (s.ready && !s.ended) { pendingClaim = 0; broadcast(s, true); return true; }
      if (t - pendingClaim < 12000) { status = 'Включаю…'; return true; }
      pendingClaim = 0;
    }
    if (!old || !s.id) return false;
    const changed = s.id !== old.id;
    const flipped = s.playing !== old.playing && !s.ended && !old.ended;
    const dt = (s.ts - old.ts) / 1000;
    const jumped = !changed && Math.abs(s.pos - old.pos - (old.playing && s.playing ? dt : 0)) > 1.5 && dt < 1.4;
    if (!changed && !flipped && !jumped) return false;

    if (leading()) {
      if (s.ready && !s.ended) broadcast(s, true); else if (changed) pendingClaim = t;
      return true;
    }
    const byHand = t - s.gestureAt < (changed ? 8000 : 2500) && s.gestureAt > lastCmd && s.gestureAt > s.endedAt;
    const mayLead = shared ? aligned || loading?.failed : t - joinedAt > 6000 || ![...peers.values()].some(p => p.on);
    if (!byHand || !mayLead || s.blocked) return false;
    if (s.ready && !s.ended) broadcast(s, true); else pendingClaim = t;
    return true;
  }

  function follow(s, t) {
    const T = shared, leader = peers.get(T.by), who = leader.name;
    if (leader.offset === null) { status = 'Сверяю часы…'; return; }
    const target = T.pos + (T.playing ? (t + leader.offset - T.ts) / 1000 : 0) + trim / 1000;

    const key = keyOf(T);
    if (loading && loading.key !== key) loading = null;
    // другая версия песни сойдёт, только если нужную найти не удалось
    const fits = same(s, T) && (accepted === key || (s.id && s.id === T.id) || !T.dur || !s.dur || Math.abs(s.dur - T.dur) < 4 || s.dur < 35 || loading?.tries >= 2);
    if (!fits) {
      setRate(1);
      if (T.dur && target > T.dur - 1.5) { cmd('mute', { on: true }); status = 'Жду следующий трек…'; return; }
      loading ||= { key, at: 0, tries: 0 };
      if (s.blocked && loading.tries) { status = 'click'; return; }
      if (document.readyState !== 'complete' || performance.now() < 4000) { status = 'Жду загрузки страницы…'; return; }
      if (t - loading.at > 14000) {
        if (loading.tries >= 2) {
          loading.failed = true; cmd('mute', { on: false });
          status = `Не получилось включить «${T.title}». Возможно, трек недоступен в твоём аккаунте`;
          return;
        }
        loading.tries++; loading.at = t;
        cmd('mute', { on: true });
        act('load', { id: T.id, album: T.album, title: T.title, artist: T.artist, attempt: loading.tries - 1 });
      }
      status = `Включаю «${T.title}»…`;
      return;
    }
    accepted = key;
    if (!s.ready) { status = 'Загружаю…'; return; }

    if (s.dur && s.dur < 35 && T.dur > 60) {
      status = 'У тебя играет только отрывок. Войди в аккаунт Яндекса с Плюсом'; cmd('mute', { on: false }); return;
    }
    const nearEnd = s.dur && target > s.dur - 0.7;
    if (s.playing !== T.playing && !nearEnd) {
      if (s.blocked && T.playing) { status = 'click'; if (t - lastToggle < 4000) return; }
      if (t - lastToggle > 1500) { lastToggle = t; act(T.playing ? 'play' : 'pause'); }
      return;
    }
    if (nearEnd) { setRate(1); return; }

    const diff = target - s.pos;
    if (!T.playing) {
      setRate(1);
      if (Math.abs(diff) > 0.3 && t - lastSeek > 1500) { lastSeek = t; act('seek', { pos: target }); }
      cmd('mute', { on: false }); aligned = true;
      status = `Пауза · управляет ${who}`;
      return;
    }
    if (seekCheck && t - lastSeek > 1200) { // учимся, сколько времени занимает перемотка на этом компьютере
      seekCheck = false;
      if (Math.abs(diff) < 1.5) seekLead = Math.max(0, Math.min(1.5, seekLead + diff * 0.7));
    }
    // большой разрыв — перематываем, маленький догоняем незаметным изменением скорости
    if (Math.abs(diff) > 0.8 || (Math.abs(diff) > 0.25 && fineSeeks < 3)) {
      if (t - lastSeek > 1500) { lastSeek = t; seekCheck = true; fineSeeks++; setRate(1); act('seek', { pos: target + seekLead }); }
      status = 'Догоняю…';
      return;
    }
    const a = Math.abs(diff);
    if (a > 0.05 || (rateNow !== 1 && a > 0.015)) setRate(+(1 + Math.max(-0.05, Math.min(0.05, diff * 0.4))).toFixed(3));
    else setRate(1);
    if (a < 0.3) { cmd('mute', { on: false }); aligned = true; }
    status = a < 0.12 ? `Играет синхронно · управляет ${who}` : `Подстраиваюсь… · управляет ${who}`;
  }

  // --- вход и выход ---
  const cleanCode = v => String(v).toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 12);
  const findCode = v => cleanCode((/(?<![A-Z0-9])[A-Z0-9]{4}[- ]?[A-Z0-9]{4}[- ]?[A-Z0-9]{4}(?![A-Z0-9])/.exec(String(v).toUpperCase()) || [''])[0]);
  const pretty = c => c.replace(/(.{4})(?=.)/g, '$1-');
  function newCode() {
    let c = '';
    while (c.length < 12) { const b = crypto.getRandomValues(new Uint8Array(1))[0]; if (b < 248) c += ALPHABET[b % 31]; }
    return c;
  }
  function join(c) {
    leave(true);
    code = c; joinedAt = now(); shared = null; prev = null; aligned = false; loading = null; pendingClaim = 0;
    peers = new Map(); status = 'Подключаюсь…';
    store({ last: c, room: c });
    on = false; notice = ''; accepted = '';
    let was = false;
    const r = room = new YmtRoom(c, (m, at) => { if (room === r) onMessage(m, at); }, () => {
      if (room !== r) return;
      if (r.online && !was) {
        let keep = ''; try { keep = sessionStorage.getItem('ymt-on'); } catch {}
        if (keep && !on && now() - joinedAt < 15000) { // страницу обновили посреди прослушивания
          if (reloads() > 2) {
            notice = 'Страница перезагружалась несколько раз подряд, поэтому я выключился. Нажми «Скопировать отчёт»';
            try { sessionStorage.setItem('ymt-on', ''); } catch {}
          } else setOn(true);
        }
        send({ k: 'hello' }); burst(); if (leading()) beat();
      }
      was = r.online; render();
    });
    render();
  }
  function leave(quiet) {
    if (!room) return;
    const r = room; send({ k: 'bye' }); room = null;
    setTimeout(() => r.close(), 400);
    setRate(1); cmd('mute', { on: false });
    shared = null; peers = new Map(); code = ''; on = false;
    if (!quiet) { store({ room: '' }); try { sessionStorage.removeItem('ymt-on'); } catch {} render(); }
  }
  const store = o => { try { chrome.storage.local.set(o); } catch {} };
  addEventListener('pagehide', () => send({ k: 'bye' }));

  // --- окошко ---
  const CSS = `
  :host{all:initial}
  *{box-sizing:border-box;font-family:"YS Text",system-ui,sans-serif}
  .fab{position:fixed;right:24px;bottom:108px;height:40px;padding:0 16px;border:0;border-radius:20px;background:#ffdb4d;color:#000;font-size:14px;font-weight:600;cursor:pointer;display:flex;gap:8px;align-items:center;z-index:2147483000;box-shadow:0 4px 16px #0006}
  .fab.off{background:#3a3a3a;color:#fff}
  .fab.on::before{content:"";width:8px;height:8px;border-radius:50%;background:#1a8f3c}
  .fab.wait::before{background:#c0392b}
  .box{position:fixed;right:24px;bottom:160px;width:304px;max-height:calc(100vh - 184px);overflow:auto;padding:20px;border-radius:16px;background:#1f1f1f;color:#fff;font-size:14px;line-height:1.4;z-index:2147483000;box-shadow:0 8px 32px #0009}
  [hidden]{display:none!important}
  h2{margin:0 0 12px;font-size:18px}
  label{display:block;margin:12px 0 4px;color:#a8a8a8;font-size:13px}
  input[type=text]{width:100%;height:40px;padding:0 12px;border:1px solid #444;border-radius:10px;background:#111;color:#fff;font-size:15px}
  input[type=range]{width:100%;accent-color:#ffdb4d}
  button.b{width:100%;height:40px;margin-top:12px;border:0;border-radius:10px;background:#333;color:#fff;font-size:14px;font-weight:600;cursor:pointer}
  button.y{background:#ffdb4d;color:#000}
  button:focus-visible,input:focus-visible{outline:2px solid #fff;outline-offset:2px}
  .or{margin:16px 0 0;padding-top:4px;border-top:1px solid #333}
  .code{font-size:20px;font-weight:700;letter-spacing:.04em;user-select:all}
  .st{margin:12px 0;padding:10px 12px;border-radius:10px;background:#2b2b2b}
  ul{margin:0;padding:0;list-style:none} li{padding:2px 0}
  .err{color:#ff8a7a;margin-top:8px}`;
  const HTML = `<style>${CSS}</style>
  <button class="fab" id="fab">Вместе</button>
  <div class="box" id="box" hidden role="dialog" aria-label="Слушать вместе">
    <div id="busy" hidden><h2>Слушать вместе</h2>Уже работает в другой вкладке Яндекс Музыки. Закрой её, чтобы управлять отсюда.</div>
    <div id="out"><h2>Связать устройства</h2>
      <label for="name">Твоё имя</label><input type="text" id="name" maxlength="24" autocomplete="off">
      <button class="b y" id="create">Создать код</button>
      <div class="or"><label for="code">Или вставь код второго человека</label>
      <input type="text" id="code" placeholder="XXXX-XXXX-XXXX" autocomplete="off" spellcheck="false">
      <div class="err" id="err" hidden>Нужен код из 12 символов</div>
      <button class="b" id="enter">Связать</button></div>
    </div>
    <div id="in" hidden><h2 id="head"></h2>
      <div class="st" id="status" role="status"></div>
      <button class="b y" id="kick" hidden>Включить звук</button>
      <button class="b y" id="toggle"></button>
      <button class="b" id="no" hidden>Не сейчас</button>
      <label>На связи</label><ul id="people"></ul>
      <div id="tune"><label for="trim">Сдвиг моего звука: <span id="trimv"></span></label>
      <input type="range" id="trim" min="-1000" max="1000" step="50"></div>
      <div class="or"><label>Код для связи</label><div class="code" id="showcode"></div>
      <button class="b" id="copy">Скопировать код</button>
      <button class="b" id="leave">Отвязать</button>
      <button class="b" id="report">Скопировать отчёт</button></div>
    </div>
  </div>`;
  let $ = null;
  function mount() {
    const host = document.createElement('div');
    host.id = 'ym-together-host';
    const root = host.attachShadow({ mode: 'open' });
    root.innerHTML = HTML;
    $ = id => root.getElementById(id);
    document.documentElement.append(host);
    for (const e of ['keydown', 'keyup', 'keypress']) host.addEventListener(e, x => x.stopPropagation()); // чтобы пробел в поле не ставил паузу

    const saveName = () => { name = $('name').value.trim() || 'Гость'; store({ name }); };
    $('fab').onclick = () => { if (room && status === 'click') return $('kick').onclick(); $('box').hidden = !$('box').hidden; render(); };
    $('name').onchange = saveName;
    $('create').onclick = () => { saveName(); join(newCode()); };
    $('enter').onclick = () => {
      const c = findCode($('code').value);
      $('err').hidden = c.length === 12;
      if (c.length === 12) { saveName(); join(c); }
    };
    $('code').onkeydown = e => { if (e.key === 'Enter') $('enter').click(); };
    $('leave').onclick = () => { $('code').value = pretty(code); leave(); };
    $('copy').onclick = async () => {
      const text = `Давай слушать вместе! Код для «Вместе»: ${pretty(code)}`;
      try { await navigator.clipboard.writeText(text); $('copy').textContent = 'Скопировано'; }
      catch { prompt('Скопируй код:', text); }
      setTimeout(() => { $('copy').textContent = 'Скопировать код'; }, 1500);
    };
    $('toggle').onclick = () => { try { sessionStorage.removeItem('ymt-times'); } catch {} setOn(!on); };
    $('report').onclick = async () => {
      const s = snap() || {}, slim = x => x && { id: x.id, artist: x.artist, title: x.title, dur: Math.round(x.dur), pos: Math.round(x.pos), playing: x.playing, ready: x.ready, blocked: x.blocked, rev: x.rev, mine: x.by === me };
      let log = []; try { log = JSON.parse(sessionStorage.getItem('ymt-log') || '[]'); } catch {}
      const t = ['Вместе ' + chrome.runtime.getManifest().version, navigator.userAgent, location.pathname, 'on=' + on + ' ' + status + ' ' + notice,
        'плеер ' + JSON.stringify(slim(s)), 'общее ' + JSON.stringify(slim(shared)), 'loading ' + JSON.stringify(loading), ...log].join('\n');
      try { await navigator.clipboard.writeText(t); text('report', 'Скопировано'); } catch { prompt('Скопируй отчёт:', t); }
      setTimeout(() => text('report', 'Скопировать отчёт'), 1500);
    };
    $('no').onclick = () => { for (const p of peers.values()) if (p.on) p.dismissed = true; send({ k: 'no' }); render(); };
    $('kick').onclick = () => {
      loading = null; lastToggle = 0;
      const s = snap();
      if (s && shared && same(s, shared)) act('play'); else tick();
    };
    $('trim').oninput = () => { trim = +$('trim').value; store({ trim }); render(); };
  }
  const text = (id, v) => { const e = $(id); if (e.textContent !== v) e.textContent = v; };
  function render() {
    if (!$) return;
    const inv = room ? inviter() : null, live = room && room.online;
    const click = on && status === 'click';
    $('fab').className = 'fab' + (inv || click || !room ? '' : on ? ' on' : ' off') + (on && !live ? ' wait' : '');
    text('fab', click ? 'Включить звук' : inv ? `${inv.name} зовёт слушать вместе` : on ? 'Слушаем вместе' : 'Вместе');
    if ($('box').hidden) return;
    $('busy').hidden = !busy; $('out').hidden = !!room || busy; $('in').hidden = !room;
    if (!room) return;
    text('head', on ? 'Слушаем вместе' : inv ? 'Приглашение' : 'Слушать вместе');
    text('showcode', pretty(code));
    text('status', !live ? 'Нет связи с сервером, подключаюсь…' : click ? 'Браузер ждёт твоего клика, чтобы включить звук'
      : on ? status : inv ? `${inv.name} зовёт слушать вместе${inv.track ? `: «${inv.track}»` : ''}`
      : notice || 'Выключено. Каждый слушает своё');
    $('kick').hidden = !click; $('no').hidden = !inv; $('tune').hidden = !on;
    text('toggle', on ? 'Закончить' : inv ? 'Присоединиться' : 'Позвать слушать вместе');
    $('toggle').className = on ? 'b' : 'b y';
    const list = [`${name} (ты)${on && leading() ? ' — ведёт' : ''}`, ...[...peers].map(([id, p]) => p.name + (shared?.by === id ? ' — ведёт' : p.on ? ' — слушает вместе' : ''))];
    if ($('people').dataset.v !== list.join('\n')) {
      $('people').dataset.v = list.join('\n');
      $('people').replaceChildren(...list.map(x => Object.assign(document.createElement('li'), { textContent: x })));
    }
    text('trimv', trim ? `${trim > 0 ? '+' : ''}${trim} мс` : 'нет');
  }

  // --- запуск ---
  let busy = true;
  async function start() {
    let saved = {};
    try { saved = await chrome.storage.local.get(['name', 'trim', 'last', 'room']); } catch {}
    name = saved.name || 'Гость'; trim = +saved.trim || 0;
    mount();
    $('name').value = saved.name || ''; $('trim').value = trim; $('code').value = pretty(saved.last || '');
    render();
    // Работает только одна вкладка, иначе трек заиграл бы сразу в нескольких
    navigator.locks.request('ym-together', async () => {
      busy = false;
      let c = ''; try { c = (await chrome.storage.local.get('room')).room || ''; } catch {}
      if (c.length === 12) join(c);
      render(); setInterval(tick, 250);
      await new Promise(() => {});
    });
  }
  if (document.readyState === 'loading') addEventListener('DOMContentLoaded', start); else start();
})();
