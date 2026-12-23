package kg.vmeste.app;

import android.app.*;
import android.content.*;
import android.media.*;
import android.media.session.*;
import android.media.session.MediaController;
import android.os.*;
import java.util.List;
import org.json.JSONObject;

/** Фоновая служба: держит связь с комнатой и управляет Яндекс Музыкой через системный плеер. */
public class Together extends Service implements Engine.Player, Engine.Io, Net.Events {
    static final String YM = "ru.yandex.music", CHANNEL = "room", INVITES = "invites";
    static Together live; // для экрана; всё в главном потоке
    final Handler h = new Handler(Looper.getMainLooper());
    Engine engine; Net net; String code; PowerManager.WakeLock lock; String shown = "", invited;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("v", MODE_PRIVATE); }
    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String c = prefs(this).getString("room", ""), act = i == null || i.getAction() == null ? "" : i.getAction();
        if (engine != null && c.equals(code)) {
            if (act.equals("on")) engine.setOn(true, "");
            else if (act.equals("off")) engine.setOn(false, "");
            else if (act.equals("no")) engine.decline();
            else if (act.equals("poke")) { if (!engine.on) lock.acquire(8000); engine.ping(); poke(); }
            update(); return START_STICKY;
        }
        try { startForeground(1, note("Подключаюсь…", false)); } catch (RuntimeException e) { stopSelf(); return START_NOT_STICKY; }
        if (c.length() != 12) { leave(); return START_NOT_STICKY; }
        if (!c.equals(code)) { stopRoom(); startRoom(c); }
        return START_STICKY;
    }
    void startRoom(String c) {
        live = this; code = c;
        lock = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vmeste:room");
        lock.setReferenceCounted(false);
        engine = new Engine(this, this, prefs(this).getString("name", "Гость"));
        engine.trim = prefs(this).getInt("trim", 0);
        net = new Net(c, new Net.Clock() { public long now() { return SystemClock.elapsedRealtime(); } }, this);
        h.postDelayed(loop, 400); poke();
    }
    void stopRoom() {
        h.removeCallbacksAndMessages(null);
        ((AlarmManager) getSystemService(ALARM_SERVICE)).cancel(self("poke", 2));
        manager().cancel(2); invited = null;
        if (net != null) { engine.bye(); net.close(); }
        net = null; engine = null; code = null;
        if (lock != null && lock.isHeld()) lock.release();
        live = null; wasOn = false; shown = "";
    }
    void leave() { prefs(this).edit().remove("room").apply(); stopRoom(); stopForeground(true); stopSelf(); }
    @Override public void onDestroy() { stopRoom(); super.onDestroy(); }

    final Runnable loop = new Runnable() { public void run() {
        h.postDelayed(this, engine.on ? 400 : 2000);
        engine.tick(); update();
    } };
    /** Вызывается после каждого изменения: уведомления и режим сна. */
    void update() {
        if (engine == null) return;
        boolean on = engine.on;
        if (on && !wasOn) { lock.acquire(); h.removeCallbacks(loop); h.postDelayed(loop, 400); }
        else if (!on && wasOn && lock.isHeld()) lock.release(); // без общей музыки телефон может спать
        wasOn = on;
        String s = summary() + on;
        if (!s.equals(shown)) { shown = s; manager().notify(1, note(summary(), on)); }
        String inv = engine.inviteText();
        if (inv == null ? invited != null : !inv.equals(invited)) {
            if (inv == null) manager().cancel(2); else manager().notify(2, invite(inv));
            invited = inv;
        }
    }
    boolean wasOn;
    String summary() {
        return !engine.online ? "Нет связи, подключаюсь…" : engine.on ? engine.status : engine.notice.isEmpty() ? "Выключено. Каждый слушает своё" : engine.notice;
    }
    NotificationManager manager() { return (NotificationManager) getSystemService(NOTIFICATION_SERVICE); }
    PendingIntent self(String act, int n) { return PendingIntent.getService(this, n, new Intent(this, Together.class).setAction(act), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT); }
    /** Будим связь раз в несколько минут, чтобы приглашение дошло и до спящего телефона. */
    void poke() { ((AlarmManager) getSystemService(ALARM_SERVICE)).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 240000, self("poke", 2)); }

    /** Собираем с android.jar версии 23, поэтому то, что появилось в Android 8, вызываем через reflection. */
    Notification.Builder base(String channel, String title, int importance) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, Main.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this).setSmallIcon(android.R.drawable.ic_media_play).setContentIntent(open);
        try {
            Class<?> k = Class.forName("android.app.NotificationChannel");
            Object ch = k.getConstructor(String.class, CharSequence.class, int.class).newInstance(channel, title, importance);
            NotificationManager.class.getMethod("createNotificationChannel", k).invoke(manager(), ch);
            Notification.Builder.class.getMethod("setChannelId", String.class).invoke(b, channel);
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        return b;
    }
    Notification note(String text, boolean on) {
        return base(CHANNEL, "Связь", 2).setContentTitle(on ? "Слушаем вместе" : "Вместе").setContentText(text).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .addAction(new Notification.Action.Builder(null, on ? "Закончить" : "Позвать слушать вместе", self(on ? "off" : "on", on ? 3 : 4)).build()).build();
    }
    Notification invite(String text) {
        return base(INVITES, "Приглашения", 4).setContentTitle("Слушать вместе?").setContentText(text).setAutoCancel(true).setOnlyAlertOnce(true)
            .addAction(new Notification.Action.Builder(null, "Присоединиться", self("on", 4)).build())
            .addAction(new Notification.Action.Builder(null, "Не сейчас", self("no", 5)).build()).build();
    }

    // --- связь ---
    public void send(JSONObject m) { if (net != null) net.send(m); }
    public void later(final Runnable r, long ms) { h.postDelayed(r, ms); }
    public long now() { return SystemClock.elapsedRealtime(); }
    public void message(final JSONObject m, final long at) { h.post(new Runnable() { public void run() { if (engine != null) { engine.message(m, at); update(); } } }); }
    public void online(final boolean on) { h.post(new Runnable() { public void run() { if (engine != null) { engine.online(on); update(); } } }); }

    // --- плеер ---
    MediaController yandex() {
        try {
            List<MediaController> all = ((MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE)).getActiveSessions(new ComponentName(this, Listener.class));
            for (MediaController c : all) if (YM.equals(c.getPackageName())) return c;
        } catch (SecurityException e) { /* доступ к уведомлениям отобрали */ }
        return null;
    }
    static String text(MediaMetadata m, String k) { CharSequence s = m.getText(k); return s == null ? "" : s.toString(); }

    public Engine.Snap snap() {
        MediaController c = yandex();
        if (c == null) return null;
        MediaMetadata m = c.getMetadata(); PlaybackState p = c.getPlaybackState();
        if (m == null || p == null) return null;
        Engine.Snap s = new Engine.Snap();
        s.artist = text(m, MediaMetadata.METADATA_KEY_ARTIST); s.title = text(m, MediaMetadata.METADATA_KEY_TITLE);
        s.dur = Math.max(0, m.getLong(MediaMetadata.METADATA_KEY_DURATION));
        int st = p.getState();
        s.buffering = st == PlaybackState.STATE_BUFFERING || st == PlaybackState.STATE_CONNECTING;
        s.playing = s.buffering || st == PlaybackState.STATE_PLAYING;
        s.ts = SystemClock.elapsedRealtime(); s.pos = Math.max(0, p.getPosition());
        if (st == PlaybackState.STATE_PLAYING && p.getLastPositionUpdateTime() > 0)
            s.pos += (long) ((s.ts - p.getLastPositionUpdateTime()) * p.getPlaybackSpeed());
        return s;
    }
    public void load(String artist, String title, int attempt) {
        MediaController c = yandex(); if (c == null) return;
        Bundle x = new Bundle();
        if (attempt == 1) { // второй заход: подсказываем, где исполнитель, а где название
            x.putString("android.intent.extra.focus", "vnd.android.cursor.item/audio");
            x.putString("android.intent.extra.artist", artist); x.putString("android.intent.extra.title", title);
        }
        if (attempt == 2) title = title.replaceAll("[(\\[].*", ""); // третий заход: без «(из фильма …)»
        c.getTransportControls().playFromSearch(attempt == 2 ? title + " " + artist : artist + " " + title, x);
    }
    public void play() { MediaController c = yandex(); if (c != null) c.getTransportControls().play(); }
    public void pause() { MediaController c = yandex(); if (c != null) c.getTransportControls().pause(); }
    public void seek(long ms) { MediaController c = yandex(); if (c != null) c.getTransportControls().seekTo(ms); }
    public boolean inCall() { return ((AudioManager) getSystemService(AUDIO_SERVICE)).getMode() != AudioManager.MODE_NORMAL; }
}
