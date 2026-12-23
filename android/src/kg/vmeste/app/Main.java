package kg.vmeste.app;

import android.app.Activity;
import android.content.*;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.security.SecureRandom;
import java.util.regex.*;

public class Main extends Activity {
    static final int YELLOW = 0xFFFFDB4D, BG = 0xFF161616, CARD = 0xFF2B2B2B, GREY = 0xFFA8A8A8;
    final Handler h = new Handler(Looper.getMainLooper());
    LinearLayout setup, out, room; EditText name, code; TextView setupText, shownCode, status, people, trimText; Button setupBtn, battery, toggle, no; LinearLayout live;
    boolean askedNotes;

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    GradientDrawable box(int color) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(12)); return g; }
    void put(LinearLayout l, View v, int top) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2); p.topMargin = dp(top); l.addView(v, p); }
    LinearLayout column(LinearLayout parent) { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); put(parent, l, 0); return l; }
    TextView text(LinearLayout l, String s, int size, int color, int top) { TextView t = new TextView(this); t.setText(s); t.setTextSize(size); t.setTextColor(color); put(l, t, top); return t; }
    Button button(LinearLayout l, String s, boolean main, View.OnClickListener c) {
        Button b = new Button(this); b.setText(s); b.setAllCaps(false); b.setTextSize(16); b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(main ? 0xFF000000 : 0xFFFFFFFF); b.setBackground(box(main ? YELLOW : 0xFF3A3A3A)); b.setMinHeight(dp(50)); b.setStateListAnimator(null);
        b.setOnClickListener(c); put(l, b, 12); return b;
    }
    EditText field(LinearLayout l, String label, int type) {
        text(l, label, 14, GREY, 16);
        EditText e = new EditText(this); e.setSingleLine(true); e.setInputType(type); e.setTextSize(18); e.setTextColor(0xFFFFFFFF);
        e.setBackground(box(CARD)); e.setPadding(dp(14), dp(12), dp(14), dp(12)); put(l, e, 4); return e;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG); getWindow().setNavigationBarColor(BG);
        final SharedPreferences p = Together.prefs(this);
        LinearLayout all = new LinearLayout(this); all.setOrientation(LinearLayout.VERTICAL); all.setPadding(dp(20), dp(24), dp(20), dp(24));
        ScrollView sc = new ScrollView(this); sc.setBackgroundColor(BG); sc.setFillViewport(true); sc.addView(all); setContentView(sc);
        text(all, "Вместе", 28, 0xFFFFFFFF, 0).setTypeface(Typeface.DEFAULT_BOLD);

        setup = column(all);
        setupText = text(setup, "", 16, 0xFFFFFFFF, 12);
        setupBtn = button(setup, "Дать доступ", true, new View.OnClickListener() { public void onClick(View v) { openAccess(); } });
        button(setup, "Не включается: «Настройка ограничена»", false, new View.OnClickListener() { public void onClick(View v) {
            Toast.makeText(Main.this, "Нажми три точки справа вверху → «Разрешить ограниченные настройки»", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        } });

        out = column(all);
        name = field(out, "Твоё имя", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS); name.setText(p.getString("name", ""));
        button(out, "Создать код", true, new View.OnClickListener() { public void onClick(View v) {
            String a = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"; StringBuilder c = new StringBuilder(); SecureRandom r = new SecureRandom();
            while (c.length() < 12) c.append(a.charAt(r.nextInt(a.length()))); join(c.toString());
        } });
        code = field(out, "Или вставь код либо всё сообщение с кодом", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setHint("XXXX-XXXX-XXXX"); code.setHintTextColor(0xFF777777); code.setText(pretty(p.getString("last", "")));
        button(out, "Связать", false, new View.OnClickListener() { public void onClick(View v) {
            String c = find(code.getText().toString());
            if (c == null) code.setError("Нужен код из 12 символов"); else join(c);
        } });

        room = column(all);
        status = text(room, "", 17, 0xFFFFFFFF, 16); status.setBackground(box(CARD)); status.setPadding(dp(14), dp(16), dp(14), dp(16));
        toggle = button(room, "", true, new View.OnClickListener() { public void onClick(View v) {
            Together t = Together.live; if (t == null || t.engine == null) return;
            t.engine.setOn(!t.engine.on, ""); t.update(); render();
        } });
        no = button(room, "Не сейчас", false, new View.OnClickListener() { public void onClick(View v) {
            Together t = Together.live; if (t != null && t.engine != null) { t.engine.decline(); t.update(); render(); }
        } });
        button(room, "Открыть Яндекс Музыку", false, new View.OnClickListener() { public void onClick(View v) {
            Intent i = getPackageManager().getLaunchIntentForPackage(Together.YM);
            if (i != null) startActivity(i); else Toast.makeText(Main.this, "Яндекс Музыка не установлена", Toast.LENGTH_LONG).show();
        } });
        battery = button(room, "Разрешить работу в фоне", false, new View.OnClickListener() { public void onClick(View v) {
            try { startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))); }
            catch (ActivityNotFoundException e) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
        } });
        text(room, "На связи", 14, GREY, 16); people = text(room, "", 16, 0xFFFFFFFF, 2);
        live = column(room);
        trimText = text(live, "", 14, GREY, 16);
        SeekBar s = new SeekBar(this); s.setMax(40); s.setProgress(p.getInt("trim", 0) / 50 + 20); put(live, s, 4);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int v, boolean user) { showTrim((v - 20) * 50); }
            public void onStartTrackingTouch(SeekBar b) { }
            public void onStopTrackingTouch(SeekBar b) { int v = (b.getProgress() - 20) * 50; p.edit().putInt("trim", v).apply(); if (Together.live != null && Together.live.engine != null) Together.live.engine.trim = v; }
        });
        showTrim(p.getInt("trim", 0));
        text(room, "Код для связи", 14, GREY, 20);
        shownCode = text(room, "", 24, 0xFFFFFFFF, 2); shownCode.setTypeface(Typeface.DEFAULT_BOLD); shownCode.setTextIsSelectable(true);
        button(room, "Отправить код", false, new View.OnClickListener() { public void onClick(View v) {
            startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "Давай слушать вместе! Код для «Вместе»: " + shownCode.getText()), "Отправить код"));
        } });
        button(room, "Отвязать", false, new View.OnClickListener() { public void onClick(View v) {
            code.setText(shownCode.getText());
            if (Together.live != null) Together.live.leave(); else Together.prefs(Main.this).edit().remove("room").apply();
            render();
        } });
        if (inRoom() && allowed()) start();
    }
    void showTrim(int v) { trimText.setText("Сдвиг моего звука: " + (v == 0 ? "нет" : (v > 0 ? "раньше на " : "позже на ") + Math.abs(v) + " мс")); }
    static String pretty(String c) { return c.length() == 12 ? c.substring(0, 4) + "-" + c.substring(4, 8) + "-" + c.substring(8) : ""; }
    static String find(String s) {
        Matcher m = Pattern.compile("(?<![A-Z0-9])([A-Z0-9]{4})[- ]?([A-Z0-9]{4})[- ]?([A-Z0-9]{4})(?![A-Z0-9])").matcher(s.toUpperCase(java.util.Locale.ROOT));
        return m.find() ? m.group(1) + m.group(2) + m.group(3) : null;
    }
    boolean allowed() { String s = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners"); return s != null && s.contains(getPackageName() + "/"); }
    boolean inRoom() { return Together.prefs(this).getString("room", "").length() == 12; }
    void openAccess() {
        try { startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")); }
        catch (ActivityNotFoundException e) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
    }
    void join(String c) {
        String n = name.getText().toString().trim();
        Together.prefs(this).edit().putString("name", n.isEmpty() ? "Гость" : n).putString("room", c).putString("last", c).apply();
        View f = getCurrentFocus();
        if (f != null) ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(f.getWindowToken(), 0);
        if (Build.VERSION.SDK_INT >= 33 && !askedNotes) { askedNotes = true; requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1); }
        start(); render();
    }
    void start() { // активность на экране, поэтому обычного startService достаточно; дальше служба сама становится foreground
        startService(new Intent(this, Together.class));
    }
    final Runnable loop = new Runnable() { public void run() { render(); h.postDelayed(this, 500); } };
    @Override protected void onResume() { super.onResume(); h.post(loop); }
    @Override protected void onPause() { h.removeCallbacks(loop); super.onPause(); }

    static void set(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }
    static void show(View v, boolean on) { int x = on ? View.VISIBLE : View.GONE; if (v.getVisibility() != x) v.setVisibility(x); }
    void render() {
        boolean ok = allowed(), in = inRoom();
        show(setup, !ok); show(out, ok && !in); show(room, ok && in);
        set(setupText, "Дай приложению доступ к уведомлениям. Так Android показывает, что играет в Яндекс Музыке, и позволяет ставить паузу и включать треки. Сами уведомления приложение не читает.");
        if (!ok || !in) return;
        set(shownCode, pretty(Together.prefs(this).getString("room", "")));
        Together t = Together.live;
        if (t == null || t.engine == null) { set(status, "Подключаюсь…"); set(people, ""); return; }
        String inv = t.engine.inviteText(); boolean on = t.engine.on;
        set(status, inv != null ? inv : t.summary());
        String label = on ? "Закончить" : inv != null ? "Присоединиться" : "Позвать слушать вместе";
        if (!label.contentEquals(toggle.getText())) { toggle.setText(label); toggle.setTextColor(on ? 0xFFFFFFFF : 0xFF000000); toggle.setBackground(box(on ? 0xFF3A3A3A : YELLOW)); }
        show(no, inv != null); show(live, on);
        StringBuilder b = new StringBuilder(); for (String s : t.engine.people()) b.append(b.length() > 0 ? "\n" : "").append(s);
        set(people, b.toString());
        show(battery, !((PowerManager) getSystemService(POWER_SERVICE)).isIgnoringBatteryOptimizations(getPackageName()));
    }
}
