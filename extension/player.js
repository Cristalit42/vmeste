// Работает внутри страницы Яндекс Музыки: читает состояние плеера и управляет им.
// Если Яндекс поменяет вёрстку, чинить нужно селекторы в S.
(() => {
  const YMT = {
    norm: v => String(v || '').toLowerCase().replace(/ё/g, 'е').replace(/[^\p{L}\p{N}]+/gu, ''),
    base: v => YMT.norm(String(v || '').replace(/[([].*?[)\]]/g, '')) || YMT.norm(v),
    artists: v => String(v || '').split(/,|;|&|\/| feat\.? | ft\.? /i).map(YMT.norm).filter(Boolean),
    same(a, b) {
      if (YMT.base(a.title) !== YMT.base(b.title)) return false;
      const x = YMT.artists(a.artist), y = YMT.artists(b.artist);
      return !x.length || !y.length || x.some(v => y.includes(v)) || YMT.norm(a.artist) === YMT.norm(b.artist);
    },
  };
  if (window.__ymTogether) return;
  window.__ymTogether = true;

  const S = {
    bar: 'section[class*="PlayerBar_root"]',
    playBtn: '[class*="sonataButtons"] button:nth-child(2)',
    modal: '[class*="TrackModal_root"]',
    modalPlay: '[class*="TrackModalControls_controlsContainer"] button',
    modalClose: 'button[class*="TrackModal_closeButton"]',
    row: '[class*="CommonTrack_root"]',
    title: '[class*="Meta_title__"]',
    version: '[class*="Meta_version"]',
    artists: '[class*="Meta_artists"]',
  };
  const now = () => performance.timeOrigin + performance.now();
  const wait = ms => new Promise(r => setTimeout(r, ms));

  // Журнал для отчёта: переживает перезагрузку страницы
  const note = (...x) => { try {
    const a = JSON.parse(sessionStorage.getItem('ymt-log') || '[]');
    a.push(new Date().toTimeString().slice(0, 8) + ' ' + x.join(' ')); sessionStorage.setItem('ymt-log', JSON.stringify(a.slice(-60)));
  } catch {} };
  note('--- страница', location.pathname, performance.getEntriesByType('navigation')[0]?.type);
  addEventListener('pagehide', () => note('страница закрывается', location.pathname));

  let audio = null;            // элемент, который играет сейчас
  let gestureAt = 0;           // последнее действие человека
  let endedAt = 0, startedAt = 0, idAt = 0, lastId = null;
  let blocked = false;         // браузер запретил автозапуск звука
  let muted = false, muteTimer = 0;
  let loadToken = 0;

  // --- перехват плеера: <audio> у Яндекса не лежит в DOM ---
  const seen = new WeakSet();
  const watch = a => {
    if (seen.has(a)) return;
    seen.add(a);
    a.addEventListener('ended', () => { if (a === audio) endedAt = now(); });
    for (const e of ['loadeddata', 'playing', 'seeked'])
      a.addEventListener(e, () => { if (a === audio) startedAt = now(); });
  };
  const origPlay = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function () {
    const p = origPlay.apply(this, arguments);
    if (this.id !== 'video-ad-player') {
      if (audio && audio !== this && muted) audio.muted = false;
      audio = this;
      watch(this);
      if (muted) this.muted = true;
      p?.then(() => { blocked = false; }, e => { if (e?.name === 'NotAllowedError') blocked = true; });
    }
    return p;
  };

  // --- действия человека: клики, клавиатура, медиаклавиши ---
  const onGesture = e => {
    if (e.isTrusted && e.target?.id !== 'ym-together-host') gestureAt = now();
  };
  addEventListener('pointerdown', onGesture, true);
  addEventListener('pointerup', onGesture, true);
  addEventListener('keydown', onGesture, true);
  if (window.MediaSession) {
    const orig = MediaSession.prototype.setActionHandler;
    MediaSession.prototype.setActionHandler = function (type, fn) {
      return orig.call(this, type, fn && function () { gestureAt = now(); return fn.apply(this, arguments); });
    };
  }

  // --- чтение состояния ---
  const bar = () => document.querySelector(S.bar);
  const icon = b => { const u = b?.querySelector('use'); return u ? (u.getAttribute('xlink:href') || u.getAttribute('href') || '') : ''; };
  const parse = href => /(?:\/album\/(\d+))?\/track\/([\w-]+)/.exec(href || '');

  const clean = e => (e?.textContent || '').replace(/\u00a0/g, ' ').trim();
  function names(root) {
    const t = clean(root?.querySelector(S.title)), v = clean(root?.querySelector(S.version));
    return { title: t && v ? `${t} (${v})` : t, artist: clean(root?.querySelector(S.artists)) };
  }

  function snap() {
    const link = bar()?.querySelector('a[href*="/track/"]');
    const m = parse(link?.getAttribute('href'));
    const id = m ? m[2] : null;
    const t = now();
    if (id !== lastId) { lastId = id; idAt = t; }
    const a = audio, n = names(bar());
    return {
      id, album: m?.[1] || null,
      title: n.title || navigator.mediaSession?.metadata?.title || '',
      artist: n.artist || navigator.mediaSession?.metadata?.artist || '',
      playing: !!a && !a.paused && !a.ended,
      ended: !!a && a.ended,
      pos: a ? a.currentTime : 0,
      dur: a && isFinite(a.duration) ? a.duration : 0,
      // панель плеера и звук обновляются не одновременно — ждём, пока совпадут
      ready: !!a && !!id && a.readyState >= 2 && (startedAt > idAt - 2000 || t - idAt > 4000),
      ts: t, gestureAt, endedAt, blocked,
    };
  }

  // --- управление ---
  const isPlayIcon = b => /#play_/.test(icon(b));

  function toggle(want) {
    const b = bar()?.querySelector(S.playBtn);
    if (b && isPlayIcon(b) === want) b.click();
  }

  function findRow(id) {
    for (const l of document.querySelectorAll(`a[href$="/track/${id}"]`)) {
      if (l.closest(S.bar)) continue;
      for (let e = l.parentElement, i = 0; e && i < 8; e = e.parentElement, i++) {
        const ids = new Set([...e.querySelectorAll('a[href*="/track/"]')].map(a => parse(a.getAttribute('href'))?.[2]));
        if (ids.size > 1) break;
        const b = [...e.querySelectorAll('button')].find(isPlayIcon);
        if (b) return b;
      }
    }
    return null;
  }

  const currentId = () => parse(bar()?.querySelector('a[href*="/track/"]')?.getAttribute('href'))?.[2];

  // Телефон знает только название — ищем трек поиском самой Яндекс Музыки
  function matchRow(want, exact) {
    for (const row of document.querySelectorAll(S.row)) {
      const n = names(row), id = parse(row.querySelector('a[href*="/track/"]')?.getAttribute('href'))?.[2];
      const btn = [...row.querySelectorAll('button')].find(isPlayIcon);
      if (id && btn && YMT.same(n, want) && (!exact || YMT.norm(n.title) === YMT.norm(want.title))) return { id, btn };
    }
    return null;
  }
  async function search(want) {
    const token = ++loadToken, alive = () => token === loadToken, router = window.next?.router;
    let hit = matchRow(want, true), pushed = false;
    const from = location.pathname + location.search;
    if (!hit) {
      const q = `${want.artist} ${want.attempt ? want.title.replace(/[([].*$/, '') : want.title}`.trim();
      const here = location.pathname.startsWith('/search') && new URLSearchParams(location.search).get('text') === q;
      if (!here) { // уже на нужном поиске — просто ждём результатов, второй раз не открываем
        if (!router?.push) return note('нет router');
        note('поиск', q);
        router.push('/search?text=' + encodeURIComponent(q));
        pushed = true;
      }
      for (const t0 = now(); alive() && !hit && now() - t0 < 9000;) {
        await wait(150);
        if (location.pathname.startsWith('/search') && (here || now() - t0 > 600)) hit = matchRow(want, now() - t0 < 2500);
      }
    }
    if (!alive()) return;
    note(hit ? 'нашёл ' + hit.id : 'не нашёл');
    if (hit) {
      hit.btn.click();
      for (const t0 = now(); alive() && currentId() !== hit.id && now() - t0 < 5000;) await wait(100);
      note('в плеере', currentId());
    }
    if (pushed && alive() && location.pathname.startsWith('/search') && !from.startsWith('/search')) router.push(from);
  }

  async function load(want) {
    const { id, album, title } = want;
    if (!id) return search(want);
    if (!/^[\w-]+$/.test(id) || (album && !/^\d+$/.test(album))) return;
    const token = ++loadToken;
    const alive = () => token === loadToken;
    const started = async ms => {
      for (const end = now() + ms; now() < end && alive(); await wait(100)) if (currentId() === id) return true;
      return false;
    };
    // 1. Трек уже виден на странице — просто жмём на него
    const row = findRow(id);
    if (row) { row.click(); if (await started(3000) || !alive()) return; }

    // 2. Открываем страницу трека без перезагрузки, запускаем и возвращаемся назад
    const path = (album ? `/album/${album}` : '') + `/track/${id}`;
    const pushed = location.pathname !== path, from = location.pathname + location.search;
    note('трек', path);
    if (pushed) {
      const router = window.next?.router;
      if (!router?.push) return note('нет router');
      router.push(path);
    }
    const t0 = now();
    let btn = null;
    while (alive() && now() - t0 < 10000 && !btn) {
      await wait(100);
      if (location.pathname !== path) continue;
      const modal = document.querySelector(S.modal);
      const right = modal && (!title || modal.textContent.includes(title.replace(/ [([].*$/, '')) || now() - t0 > 4000);
      if (right) btn = [...modal.querySelectorAll(S.modalPlay)].find(isPlayIcon);
      if (!btn) btn = findRow(id);
    }
    if (!btn || !alive()) return;
    btn.click();
    if (await started(6000) && alive()) {
      document.querySelector(S.modalClose)?.click();
      if (pushed) { await wait(300); if (alive() && location.pathname === path) window.next.router.push(from); }
    }
  }

  function setMute(on) {
    clearTimeout(muteTimer);
    if (on) muteTimer = setTimeout(() => setMute(false), 12000); // никогда не оставляем без звука
    if (on === muted) return;
    muted = on;
    if (audio) audio.muted = on;
  }

  const commands = {
    load,
    play: () => toggle(true),
    pause: () => toggle(false),
    seek: c => { if (audio) audio.currentTime = Math.max(0, c.pos); },
    rate: c => { if (audio && audio.playbackRate !== c.rate) audio.playbackRate = c.rate; },
    mute: c => setMute(!!c.on),
    get: () => document.dispatchEvent(new CustomEvent('ymt-state', { detail: JSON.stringify(snap()) })),
  };
  document.addEventListener('ymt-cmd', e => {
    try { const c = JSON.parse(e.detail); if (Object.hasOwn(commands, c.type)) commands[c.type](c); }
    catch (err) { console.warn('[Вместе]', err); }
  });
})();
