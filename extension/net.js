// Связь между участниками: зашифрованные сообщения через публичные MQTT-серверы.
// Музыка через них не идёт — только «какой трек, на какой секунде».
const YMT_BROKERS = ['wss://broker.hivemq.com:8884/mqtt', 'wss://broker.emqx.io:8084/mqtt'];

class YmtMqtt {
  constructor(url, topic, onData, onStatus) {
    Object.assign(this, { url, topic, onData, onStatus, up: false, closed: false, retry: 1000 });
    this.open();
  }
  static str(s) { const b = new TextEncoder().encode(s); return [b.length >> 8, b.length & 255, ...b]; }
  static packet(head, body) {
    const len = []; let n = body.length;
    do { let b = n % 128; n = n >> 7; if (n) b |= 128; len.push(b); } while (n);
    const out = new Uint8Array(1 + len.length + body.length);
    out[0] = head; out.set(len, 1); out.set(body, 1 + len.length);
    return out;
  }
  open() {
    if (this.closed) return;
    let ws;
    try { ws = new WebSocket(this.url, 'mqtt'); } catch { return this.again(); }
    this.ws = ws; ws.binaryType = 'arraybuffer';
    this.buf = new Uint8Array(0);
    const giveUp = setTimeout(() => ws.close(), 12000);
    ws.onopen = () => {
      const id = 'ymt' + Math.random().toString(36).slice(2, 14);
      ws.send(YmtMqtt.packet(0x10, [...YmtMqtt.str('MQTT'), 4, 2, 0, 180, ...YmtMqtt.str(id)]));
    };
    ws.onmessage = e => {
      this.seen = Date.now();
      const d = new Uint8Array(e.data), b = new Uint8Array(this.buf.length + d.length);
      b.set(this.buf); b.set(d, this.buf.length); this.buf = b;
      this.parse(giveUp);
    };
    ws.onclose = () => { clearTimeout(giveUp); clearInterval(this.ping); if (this.ws === ws) { this.set(false); this.again(); } };
  }
  parse(giveUp) {
    for (;;) {
      const b = this.buf; let len = 0, i = 1, mul = 1;
      for (;;) { if (i >= b.length) return; const x = b[i++]; len += (x & 127) * mul; mul *= 128; if (!(x & 128)) break; if (i > 4) return this.ws.close(); }
      if (b.length < i + len) return;
      const body = b.slice(i, i + len); this.buf = b.slice(i + len);
      const type = b[0] >> 4;
      if (type === 2) {
        if (body[1] !== 0) return this.ws.close();
        this.ws.send(YmtMqtt.packet(0x82, [0, 1, ...YmtMqtt.str(this.topic), 0]));
      } else if (type === 9) {
        clearTimeout(giveUp); this.retry = 1000;
        this.ping = setInterval(() => {
          if (Date.now() - this.seen > 150000) return this.ws.close();
          this.ws.send(new Uint8Array([0xC0, 0]));
        }, 30000);
        this.set(true);
      } else if (type === 3) {
        const tl = (body[0] << 8) | body[1];
        this.onData(body.slice(2 + tl + ((b[0] >> 1) & 3 ? 2 : 0)));
      }
    }
  }
  set(up) { if (this.up !== up) { this.up = up; this.onStatus(); } }
  again() { if (!this.closed) { setTimeout(() => this.open(), this.retry); this.retry = Math.min(this.retry * 2, 20000); } }
  send(data) { if (this.up && this.ws.readyState === 1) this.ws.send(YmtMqtt.packet(0x30, [...YmtMqtt.str(this.topic), ...data])); }
  close() { this.closed = true; this.ws?.close(); }
}

class YmtRoom {
  constructor(code, onMessage, onStatus) { Object.assign(this, { onMessage, onStatus, links: [], ids: new Set(), closed: false }); this.start(code); }
  async start(code) {
    const enc = new TextEncoder();
    const base = await crypto.subtle.importKey('raw', enc.encode(code), 'PBKDF2', false, ['deriveBits']);
    const bits = await crypto.subtle.deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: enc.encode('ym-together-v2'), iterations: 200000 }, base, 512);
    this.key = await crypto.subtle.importKey('raw', bits.slice(0, 32), 'AES-GCM', false, ['encrypt', 'decrypt']);
    const topic = 'ymt1/' + [...new Uint8Array(bits.slice(32, 48))].map(x => x.toString(16).padStart(2, '0')).join('');
    if (this.closed) return;
    this.links = YMT_BROKERS.map(u => new YmtMqtt(u, topic, d => this.receive(d), () => this.onStatus()));
  }
  get online() { return this.links.some(l => l.up); }
  async send(msg) {
    if (!this.key) return;
    msg.u = Math.random().toString(36).slice(2);
    this.remember(msg.u); // свои сообщения сервер присылает обратно
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const ct = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, this.key, new TextEncoder().encode(JSON.stringify(msg))));
    const out = new Uint8Array(12 + ct.length); out.set(iv); out.set(ct, 12);
    for (const l of this.links) l.send(out);
  }
  remember(u) { this.ids.add(u); if (this.ids.size > 500) this.ids.delete(this.ids.values().next().value); }
  async receive(d) {
    const at = performance.timeOrigin + performance.now();
    try {
      const msg = JSON.parse(new TextDecoder().decode(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: d.slice(0, 12) }, this.key, d.slice(12))));
      if (this.closed || this.ids.has(msg.u)) return; // дубль со второго сервера
      this.remember(msg.u);
      this.onMessage(msg, at);
    } catch { /* чужое или битое сообщение */ }
  }
  close() { this.closed = true; for (const l of this.links) l.close(); }
}
