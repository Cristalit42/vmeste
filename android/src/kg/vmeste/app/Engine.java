package kg.vmeste.app;

import java.util.*;
import org.json.*;

/** Синхронизация. Ведущий — тот, кто последним что-то нажал в плеере. Всё время в миллисекундах. */
public class Engine {
    public static class Snap {
        public String artist = "", title = ""; public long dur, pos, ts; public boolean playing, buffering;
        String key() { return artists(artist) + "|" + norm(title); }
    }
    public interface Player {
        Snap snap();                 // null — Яндекс Музыка не запущена
        void load(String artist, String title, int attempt);
        void play(); void pause(); void seek(long ms);
        boolean inCall();
    }
    public interface Io { void send(JSONObject m); void later(Runnable r, long ms); long now(); }
    static class Peer { String name, track = ""; boolean on, dismissed; long seen, n; Long offset; final ArrayDeque<long[]> samples = new ArrayDeque<>(); }
    static class State { long rev; String by; Snap s; }

    final Player player; final Io io; public final String me = Long.toString(new Random().nextLong() & Long.MAX_VALUE, 36);
    public String name; public volatile long trim;
    public String status = "Подключаюсь…"; public boolean online, on; public String notice = "";
    final LinkedHashMap<String, Peer> peers = new LinkedHashMap<>();
    State shared; Snap prev;
    long joined, alone; long lastPing, lastBeat, lastCmd, quiet, lastToggle = -99999, lastSeek = -99999, pendingAt, pendingSince, loadAt;
    int tries, seeks, off; long lead = 350; boolean learn, aligned, failed; String loadKey, accepted = "";

    public Engine(Player p, Io i, String n) { player = p; io = i; name = n; joined = i.now(); }

    static String norm(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT).replace('ё', 'е').replaceAll("[^\\p{L}\\p{N}]+", ""); }
    /** Тот же трек? Исполнителей разные версии приложения могут перечислять по-разному. */
    static boolean same(Snap a, Snap b) {
        if (!base(a.title).equals(base(b.title))) return false;
        List<String> x = artists(a.artist), y = artists(b.artist);
        return x.isEmpty() || y.isEmpty() || !Collections.disjoint(x, y);
    }
    static String base(String t) { String b = norm(t.replaceAll("[(\\[].*?[)\\]]", "")); return b.isEmpty() ? norm(t) : b; }
    static List<String> artists(String a) {
        List<String> r = new ArrayList<>();
        for (String x : a.split("(?i),|;|&|/| feat\\.? | ft\\.? ")) if (!norm(x).isEmpty()) r.add(norm(x));
        return r;
    }
    public boolean leading() { return shared != null && shared.by.equals(me); }
    boolean alive(String id) { Peer p = peers.get(id); return p != null && io.now() - p.seen < 20000; }

    public List<String> people() {
        List<String> r = new ArrayList<>();
        r.add(name + " (ты)" + (on && leading() ? " — ведёт" : ""));
        for (Map.Entry<String, Peer> e : peers.entrySet()) r.add(e.getValue().name + (shared != null && shared.by.equals(e.getKey()) ? " — ведёт" : e.getValue().on ? " — слушает вместе" : ""));
        return r;
    }

    void send(Object... kv) {
        try {
            JSONObject m = new JSONObject();
            for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
            m.put("from", me); m.put("name", name); m.put("on", on); m.put("n", ++sent); io.send(m);
        } catch (JSONException e) { throw new RuntimeException(e); }
    }
    void ping() { lastPing = io.now(); send("k", "ping", "t0", io.now()); }
    void burst() { for (int i = 0; i < 6; i++) io.later(new Runnable() { public void run() { ping(); } }, i * 350); }
    public void online(boolean on) { online = on; if (on) { send("k", "hello"); burst(); if (leading()) beat(); } }
    final Set<String> gone = new HashSet<>();
    long sent; // номер сообщения: через два сервера они могут прийти не по порядку
    int partners() { int n = 0; for (Peer p : peers.values()) if (p.on) n++; return n; }

    /** Кто зовёт слушать вместе (null — никто). */
    public Peer inviter() {
        if (!on) for (Peer p : peers.values()) if (p.on && !p.dismissed && io.now() - p.seen < 60000) return p;
        return null;
    }
    public String inviteText() { Peer p = inviter(); return p == null ? null : p.name + " зовёт слушать вместе" + (p.track.isEmpty() ? "" : ": «" + p.track + "»"); }
    public void decline() { for (Peer p : peers.values()) if (p.on) p.dismissed = true; send("k", "no"); }

    /** Переключатель «слушать вместе». Пока выключен, плеер не трогаем и ничего о нём не сообщаем. */
    public void setOn(boolean v, String why) {
        if (on == v) return;
        on = v; notice = why; status = "Подключаюсь…";
        shared = null; prev = null; aligned = failed = learn = false; loadKey = null; accepted = ""; pendingAt = 0; quiet = 0; seeks = off = tries = 0;
        joined = alone = io.now();
        send("k", "here"); if (v) burst();
    }
    void presence(Peer p, boolean v) {
        boolean was = p.on; p.on = v;
        if (!v) { p.dismissed = false; p.track = ""; }
        if (was && !v && on && partners() == 0) setOn(false, p.name + " больше не слушает вместе");
    }
    public void bye() { send("k", "bye"); }

    void broadcast(Snap s, boolean claim) {
        State n = new State(); n.rev = (shared == null ? 0 : shared.rev) + (claim ? 1 : 0); n.by = me; n.s = s; shared = n;
        lastBeat = io.now(); aligned = true; failed = false; loadKey = null; accepted = s.key();
        try {
            JSONObject j = new JSONObject().put("rev", n.rev).put("by", me).put("artist", s.artist).put("title", s.title)
                .put("dur", s.dur).put("pos", s.pos).put("ts", s.ts).put("playing", s.playing);
            send("k", "state", "s", j);
        } catch (JSONException e) { throw new RuntimeException(e); }
    }
    void beat() { Snap s = player.snap(); if (s != null && !s.title.isEmpty() && !s.buffering && pendingAt == 0) broadcast(s, false); }

    public void message(JSONObject m, long at) {
        String from = m.optString("from"), k = m.optString("k");
        if (from.isEmpty() || from.equals(me)) return;
        if (k.equals("bye")) { peers.remove(from); gone.add(from); return; }
        if (gone.contains(from)) return; // запоздавшее сообщение ушедшего
        Peer p = peers.get(from); boolean fresh = p == null;
        if (fresh) peers.put(from, p = new Peer());
        String nm = m.optString("name", "Гость"); p.name = nm.length() > 24 ? nm.substring(0, 24) : nm; p.seen = io.now();
        long num = m.optLong("n");
        if (num > p.n) { p.n = num; presence(p, m.optBoolean("on")); }
        else if (!k.equals("ping") && !k.equals("pong")) return;
        if (k.equals("no") && on && partners() == 0) setOn(false, p.name + " сейчас не может");
        if (k.equals("hello")) { send("k", "here"); if (leading()) beat(); }
        else if (k.equals("ping")) send("k", "pong", "to", from, "t0", m.optLong("t0"), "t1", at);
        else if (k.equals("pong") && me.equals(m.optString("to"))) {
            long t0 = m.optLong("t0"), rtt = at - t0;
            if (rtt >= 0 && rtt < 10000) {
                p.samples.add(new long[]{rtt, at, m.optLong("t1") - (t0 + at) / 2});
                while (p.samples.size() > 16 || at - p.samples.peek()[1] > 90000) p.samples.poll();
                long[] best = null; for (long[] x : p.samples) if (best == null || x[0] < best[0]) best = x;
                p.offset = best[2]; // самый быстрый ответ — самый точный
            }
        } else if (k.equals("state")) {
            JSONObject j = m.optJSONObject("s");
            if (j != null) p.track = j.optString("title");
            if (on && j != null && from.equals(j.optString("by")) && !j.optString("title").isEmpty()) {
                State n = new State(); n.rev = j.optLong("rev"); n.by = from; n.s = new Snap();
                n.s.artist = j.optString("artist"); n.s.title = j.optString("title"); n.s.dur = j.optLong("dur");
                n.s.pos = j.optLong("pos"); n.s.ts = j.optLong("ts"); n.s.playing = j.optBoolean("playing");
                if (shared == null || n.rev > shared.rev || (n.rev == shared.rev && n.by.compareTo(shared.by) >= 0)) {
                    if (shared == null || !n.s.key().equals(shared.s.key())) { aligned = false; failed = false; loadKey = null; seeks = 0; off = 0; }
                    if (leading()) quiet = io.now() + 1500;
                    shared = n;
                } else if (leading()) beat();
            }
        }
        if (fresh) burst();
    }

    void cmd(long quietMs) { lastCmd = io.now(); quiet = Math.max(quiet, lastCmd + quietMs); }

    public void tick() {
        long t = io.now();
        for (Iterator<Peer> i = peers.values().iterator(); i.hasNext(); ) if (t - i.next().seen > 150000) i.remove();
        if (t - lastPing > (on ? 5000 : 20000)) ping();
        if (!on) return;
        int partners = partners();
        if (partners > 0) alone = t;
        else if (t - alone > 600000) { setOn(false, "Никто не присоединился, выключил"); return; }
        Snap s = player.snap();
        if (s == null || s.title.isEmpty()) { prev = null; pendingAt = 0; status = "Открой Яндекс Музыку и включи любой трек"; return; }
        Snap old = prev; prev = s;
        if (detect(old, s, t)) return;

        if (leading()) {
            status = partners == 0 ? waiting() : "Ты ведёшь — остальные слышат то же самое";
            if (t - lastBeat > 3000) beat();
        } else if (shared == null) {
            status = partners > 0 && t - joined < 6000 ? "Подключаюсь к музыке…" : partners == 0 && s.playing ? waiting() : "Включи любой трек — он заиграет у обоих";
            if (t - joined > (partners > 0 ? 6000 : 500) && online && s.playing && !s.buffering) broadcast(s, true);
        } else if (!alive(shared.by)) {
            status = "Ведущий отключился — музыка играет дальше";
            String first = me; for (String id : peers.keySet()) if (alive(id) && peers.get(id).on && id.compareTo(first) < 0) first = id;
            if (t - joined > 6000 && first.equals(me) && s.playing && !s.buffering) broadcast(s, true);
        } else follow(s, t);
    }

    String waiting() {
        if (peers.isEmpty()) return "Второй не на связи. Приглашение придёт, когда он появится";
        StringBuilder b = new StringBuilder("Жду ответа: ");
        String sep = ""; for (Peer p : peers.values()) { b.append(sep).append(p.name); sep = ", "; }
        return b.toString();
    }

    /** Плеер изменился не по нашей команде — значит, это сделал человек (или трек у ведущего кончился). */
    boolean detect(Snap old, Snap s, long t) {
        if (pendingAt != 0) {
            if (t < pendingAt || (s.buffering && t - pendingSince < 8000)) {
                if (old != null && !old.key().equals(s.key())) pendingAt = t + 1200;
                return true;
            }
            pendingAt = 0; broadcast(s, true); return true;
        }
        if (old == null) return false;
        boolean changed = !old.key().equals(s.key());
        boolean flipped = old.playing != s.playing;
        boolean jumped = !changed && !flipped
            && Math.abs(s.pos - old.pos - (s.playing ? s.ts - old.ts : 0)) > 2500;
        if (!changed && !flipped && !jumped) return false;
        if (!leading()) {
            if (t < quiet || (shared != null ? !aligned && !failed : partners() > 0 && t - joined < 6000)) return false;
            if (flipped && player.inCall()) return false;
        }
        pendingSince = t; pendingAt = t + (changed ? 1200 : 300);
        return true;
    }

    void follow(Snap s, long t) {
        Snap T = shared.s; Peer l = peers.get(shared.by);
        if (l.offset == null) { status = "Сверяю часы…"; return; }
        if (player.inCall()) { status = "Идёт звонок, продолжу после него"; return; }
        long target = T.pos + (T.playing ? t + l.offset - T.ts : 0) + trim;

        String key = T.key();
        // Другая версия песни сойдёт, только если нужную найти не удалось
        boolean fits = same(s, T) && (accepted.equals(key) || T.dur == 0 || s.dur == 0 || Math.abs(T.dur - s.dur) < 4000 || s.dur < 35000
            || (key.equals(loadKey) && (tries >= 2 || failed)));
        if (!fits) {
            if (T.dur > 0 && target > T.dur - 3000) { status = "Жду следующий трек…"; return; }
            if (!T.playing && !failed && loadKey == null) { status = "Пауза · управляет " + l.name; if (s.playing && t - lastToggle > 2000) { lastToggle = t; cmd(3000); player.pause(); } return; }
            if (!key.equals(loadKey)) { loadKey = key; tries = 0; loadAt = -99999; }
            if (failed) { status = "Не нашёл «" + T.title + "». Включи его вручную или дождись следующего"; return; }
            if (t - loadAt > 8000) {
                if (tries >= 3) { failed = true; return; }
                loadAt = t; cmd(9000); player.load(T.artist, T.title, tries++);
            }
            status = "Включаю «" + T.title + "»…";
            return;
        }
        if (loadKey != null) { loadKey = null; quiet = t + 3000; off = 0; }
        failed = false; accepted = key;
        if (s.buffering) { status = "Загружаю…"; return; }
        if (s.dur > 0 && s.dur < 35000 && T.dur > 60000) { status = "Играет только отрывок. Проверь, что в Яндекс Музыке работает Плюс"; return; }

        // Останавливаемся прямо перед концом, чтобы не заиграл чужой следующий трек
        if (s.dur > 0 && target > s.dur - 900) {
            if (s.playing && t - lastToggle > 2000) { lastToggle = t; cmd(4000); player.pause(); }
            status = "Жду следующий трек…"; return;
        }
        if (s.playing != T.playing) {
            if (t - lastToggle > 2000) { lastToggle = t; cmd(3000); if (T.playing) { player.play(); off = 0; } else player.pause(); }
            return;
        }
        long diff = target - s.pos;
        if (!T.playing) {
            if (Math.abs(diff) > 700 && t - lastSeek > 3000) { lastSeek = t; cmd(3000); player.seek(Math.max(0, target)); }
            aligned = true; status = "Пауза · управляет " + l.name; return;
        }
        long a = Math.abs(diff);
        if (t - lastSeek < 1800) { status = "Догоняю…"; return; }
        if (learn) { // учимся, сколько на этом телефоне занимает перемотка
            learn = false;
            if (a < 3000) lead = Math.max(0, Math.min(3000, lead + diff * 7 / 10));
        }
        off = a > 250 ? off + 1 : 0;
        if (a > 1500 || (off >= 3 && seeks < 4) || (a > 500 && off >= 3)) {
            if (t - lastSeek > (seeks < 4 ? 1800 : 8000)) {
                lastSeek = t; learn = true; off = 0; seeks++; cmd(3000);
                player.seek(Math.max(0, target + lead)); status = "Догоняю…"; return;
            }
        }
        if (a < 1500) aligned = true;
        boolean other = s.dur > 0 && T.dur > 0 && Math.abs(s.dur - T.dur) > 4000;
        status = (a <= 300 ? "Играет синхронно" : "Почти синхронно") + " · управляет " + l.name + (other ? " · версия трека отличается" : "");
    }
}
