package com.caveirax.micbooster;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.Virtualizer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Motor do equalizador no audio do sistema (API publica android.media.audiofx).
 * Aplica o EQ de 8 bandas do Caveira X, um realce de volume (LoudnessEnhancer) e grave (BassBoost)
 * na sessao global 0 e nas sessoes de audio dos outros apps que o app conseguir descobrir
 * (broadcast OPEN_AUDIO_EFFECT_CONTROL_SESSION e, com o Shizuku, "dumpsys audio").
 * Se o fabricante bloquear a sessao 0, a verificacao de compatibilidade mostra isso com clareza.
 */
final class SystemFx {

    private static final class Slot {
        int session;
        Equalizer eq;
        LoudnessEnhancer le;
        BassBoost bb;
    }

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static final ExecutorService EX = Executors.newSingleThreadExecutor();
    private static final Map<Integer, Slot> slots = new HashMap<>();
    private static final Set<Integer> extra = new LinkedHashSet<>();

    private static Context app;
    private static boolean loaded, on, rxOn, scanning;
    private static double[] freqs = {60, 170, 310, 600, 1000, 3000, 6000, 12000};
    private static double[] gains = new double[8];
    private static int intensity = 100, loudMb = 0, bass = 0;
    private static String note = "";

    // ---------- estado / preferencias ----------

    private static SharedPreferences sp() {
        return app.getSharedPreferences("rootmgr", Context.MODE_PRIVATE);
    }

    static synchronized void init(Context c) {
        if (loaded) return;
        app = c.getApplicationContext();
        SharedPreferences p = sp();
        on = p.getBoolean("fx_on", false);
        intensity = p.getInt("fx_int", 100);
        loudMb = p.getInt("fx_loud", 0);
        bass = p.getInt("fx_bass", 0);
        double[] f = parse(p.getString("fx_freqs", ""));
        double[] g = parse(p.getString("fx_gains", ""));
        if (f != null && g != null && f.length == g.length && f.length > 1) {
            freqs = f;
            gains = g;
        }
        loaded = true;
    }

    private static double[] parse(String s) {
        try {
            if (s == null || s.isEmpty()) return null;
            String[] a = s.split(",");
            double[] d = new double[a.length];
            for (int i = 0; i < a.length; i++) d[i] = Double.parseDouble(a[i]);
            return d;
        } catch (Exception e) {
            return null;
        }
    }

    private static String join(double[] d) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < d.length; i++) b.append(i > 0 ? "," : "").append(d[i]);
        return b.toString();
    }

    private static void save() {
        sp().edit().putBoolean("fx_on", on).putInt("fx_int", intensity).putInt("fx_loud", loudMb)
                .putInt("fx_bass", bass).putString("fx_freqs", join(freqs)).putString("fx_gains", join(gains)).apply();
    }

    static synchronized boolean isOn() {
        return on;
    }

    static boolean bubbleWanted(Context c) {
        return c.getApplicationContext().getSharedPreferences("rootmgr", Context.MODE_PRIVATE).getBoolean("bubble", false);
    }

    static void setBubbleWanted(Context c, boolean b) {
        c.getApplicationContext().getSharedPreferences("rootmgr", Context.MODE_PRIVATE).edit().putBoolean("bubble", b).apply();
        EqBubbleService.sync(c);
    }

    // ---------- controle ----------

    static synchronized void configure(Context c, boolean enable, double[] f, double[] g, int inten, int loud, int bs) {
        init(c);
        if (f != null && g != null && f.length == g.length && f.length > 1) {
            freqs = f;
            gains = g;
        }
        intensity = Math.max(0, Math.min(100, inten));
        loudMb = Math.max(0, Math.min(1500, loud));
        bass = Math.max(0, Math.min(100, bs));
        setEnabled(c, enable);
    }

    static synchronized void setEnabled(Context c, boolean e) {
        init(c);
        on = e;
        save();
        if (on) {
            registerRx();
            applyAll();
            startScan();
        } else {
            releaseAll();
            unregisterRx();
            note = "Equalizador do sistema desligado.";
        }
        EqBubbleService.sync(app);
        BackgroundService.js("window.__rmFx&&window.__rmFx(" + on + ")");
    }

    static synchronized void toggle(Context c) {
        setEnabled(c, !on);
    }

    static synchronized void restoreIfEnabled(Context c) {
        init(c);
        if (on) setEnabled(c, true);
    }

    static synchronized JSObject state() {
        JSObject o = new JSObject();
        o.put("on", on);
        o.put("slots", slots.size());
        JSArray ss = new JSArray();
        for (int v : extra) ss.put(v);
        o.put("sessions", ss);
        o.put("note", note);
        o.put("intensity", intensity);
        o.put("loud", loudMb);
        o.put("bass", bass);
        o.put("bubble", app != null && bubbleWanted(app));
        return o;
    }

    // ---------- aplicacao dos efeitos ----------

    private static double gainAt(double hz) {
        int n = freqs.length;
        if (hz <= freqs[0]) return gains[0];
        if (hz >= freqs[n - 1]) return gains[n - 1];
        for (int i = 0; i < n - 1; i++) {
            if (hz >= freqs[i] && hz <= freqs[i + 1]) {
                double a = Math.log(freqs[i]), b = Math.log(freqs[i + 1]);
                double t = (Math.log(hz) - a) / (b - a);
                return gains[i] + (gains[i + 1] - gains[i]) * t;
            }
        }
        return 0;
    }

    private static void applyAll() {
        List<Integer> ids = new ArrayList<>();
        ids.add(0);
        ids.addAll(extra);
        int ok = 0;
        String lastErr = "";
        for (int s : ids) {
            Slot sl = slots.get(s);
            if (sl == null) {
                sl = new Slot();
                sl.session = s;
                slots.put(s, sl);
            }
            String err = applySlot(sl);
            if (err == null) ok++;
            else {
                lastErr = err;
                if (s != 0) {
                    release(sl);
                    slots.remove(s);
                    extra.remove(s);
                }
            }
        }
        note = ok > 0 ? "Efeitos ativos em " + ok + " sessão(ões) de áudio." : "O Android recusou os efeitos: " + lastErr;
    }

    private static String applySlot(Slot s) {
        try {
            if (s.eq == null) s.eq = new Equalizer(0, s.session);
            short n = s.eq.getNumberOfBands();
            short[] r = s.eq.getBandLevelRange();
            for (short b = 0; b < n; b++) {
                double cf = s.eq.getCenterFreq(b) / 1000.0;
                int mb = (int) Math.round(gainAt(cf) * intensity / 100.0 * 100.0);
                mb = Math.max(r[0], Math.min(r[1], mb));
                s.eq.setBandLevel(b, (short) mb);
            }
            s.eq.setEnabled(true);
        } catch (Throwable t) {
            release(s);
            return String.valueOf(t.getMessage());
        }
        try {
            if (loudMb > 0) {
                if (s.le == null) s.le = new LoudnessEnhancer(s.session);
                s.le.setTargetGain(loudMb);
                s.le.setEnabled(true);
            } else if (s.le != null) {
                s.le.setEnabled(false);
            }
        } catch (Throwable t) {
            s.le = null;
        }
        try {
            if (bass > 0) {
                if (s.bb == null) s.bb = new BassBoost(0, s.session);
                if (s.bb.getStrengthSupported()) {
                    s.bb.setStrength((short) (bass * 10));
                    s.bb.setEnabled(true);
                }
            } else if (s.bb != null) {
                s.bb.setEnabled(false);
            }
        } catch (Throwable t) {
            s.bb = null;
        }
        return null;
    }

    private static void release(Slot s) {
        try { if (s.eq != null) s.eq.release(); } catch (Throwable t) { /* ignora */ }
        try { if (s.le != null) s.le.release(); } catch (Throwable t) { /* ignora */ }
        try { if (s.bb != null) s.bb.release(); } catch (Throwable t) { /* ignora */ }
        s.eq = null;
        s.le = null;
        s.bb = null;
    }

    private static void releaseAll() {
        for (Slot s : slots.values()) release(s);
        slots.clear();
        extra.clear();
        scanning = false;
    }

    // ---------- descoberta de sessoes de outros apps ----------

    private static final BroadcastReceiver RX = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int s = i.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1);
            if (s <= 0) return;
            synchronized (SystemFx.class) {
                if (AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION.equals(i.getAction())) {
                    extra.add(s);
                    if (on) applyAll();
                } else {
                    extra.remove(s);
                    Slot sl = slots.remove(s);
                    if (sl != null) release(sl);
                }
            }
        }
    };

    private static void registerRx() {
        if (rxOn) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
            f.addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(RX, f, Context.RECEIVER_EXPORTED);
            else app.registerReceiver(RX, f);
            rxOn = true;
        } catch (Throwable t) {
            // ignora
        }
    }

    private static void unregisterRx() {
        if (!rxOn) return;
        try { app.unregisterReceiver(RX); } catch (Throwable t) { /* ignora */ }
        rxOn = false;
    }

    private static final Pattern SES = Pattern.compile("(?i)session(?:\\s*id)?\\s*[:=]\\s*(\\d+)");

    private static void startScan() {
        if (scanning) return;
        scanning = true;
        H.postDelayed(new Runnable() {
            @Override
            public void run() {
                synchronized (SystemFx.class) {
                    if (!on || !scanning) return;
                }
                EX.execute(new Runnable() {
                    @Override
                    public void run() {
                        scanDumpsys();
                    }
                });
                H.postDelayed(this, 10000);
            }
        }, 1500);
    }

    /** melhor esforco: le "dumpsys audio" (precisa do Shizuku) e tenta anexar os efeitos as sessoes em reproducao */
    private static void scanDumpsys() {
        if (!ShizukuShell.ready()) return;
        ShizukuShell.Res r = ShizukuShell.run("dumpsys audio", 12000);
        if (!r.ok()) return;
        Set<Integer> found = new LinkedHashSet<>();
        for (String line : r.out.split("\n")) {
            if (!line.toLowerCase().contains("state:started")) continue;
            Matcher m = SES.matcher(line);
            while (m.find() && found.size() < 16) {
                try {
                    int v = Integer.parseInt(m.group(1));
                    if (v > 0) found.add(v);
                } catch (Exception e) {
                    // ignora
                }
            }
        }
        synchronized (SystemFx.class) {
            if (!on) return;
            if (!extra.containsAll(found)) {
                extra.addAll(found);
                applyAll();
            }
        }
    }

    // ---------- verificacao de compatibilidade ----------

    private static boolean has(java.util.UUID t) {
        try {
            for (AudioEffect.Descriptor d : AudioEffect.queryEffects()) if (t.equals(d.type)) return true;
        } catch (Throwable e) {
            // ignora
        }
        return false;
    }

    static JSObject probe() {
        JSObject o = new JSObject();
        JSArray names = new JSArray();
        try {
            for (AudioEffect.Descriptor d : AudioEffect.queryEffects()) names.put(d.name);
        } catch (Throwable e) {
            // ignora
        }
        o.put("effects", names);
        o.put("listedEq", has(AudioEffect.EFFECT_TYPE_EQUALIZER));
        o.put("listedBass", has(AudioEffect.EFFECT_TYPE_BASS_BOOST));
        o.put("listedLoud", has(AudioEffect.EFFECT_TYPE_LOUDNESS_ENHANCER));
        o.put("listedVirt", has(AudioEffect.EFFECT_TYPE_VIRTUALIZER));

        Equalizer e = null;
        try {
            e = new Equalizer(0, 0);
            short[] r = e.getBandLevelRange();
            JSArray cf = new JSArray();
            for (short b = 0; b < e.getNumberOfBands(); b++) cf.put(e.getCenterFreq(b) / 1000);
            o.put("eq", true);
            o.put("bands", e.getNumberOfBands());
            o.put("minDb", r[0] / 100.0);
            o.put("maxDb", r[1] / 100.0);
            o.put("centers", cf);
        } catch (Throwable t) {
            o.put("eq", false);
            o.put("eqErr", String.valueOf(t.getMessage()));
        } finally {
            if (e != null) try { e.release(); } catch (Throwable t) { /* ignora */ }
        }
        LoudnessEnhancer le = null;
        try {
            le = new LoudnessEnhancer(0);
            o.put("loud", true);
        } catch (Throwable t) {
            o.put("loud", false);
        } finally {
            if (le != null) try { le.release(); } catch (Throwable t) { /* ignora */ }
        }
        BassBoost bb = null;
        try {
            bb = new BassBoost(0, 0);
            o.put("bassOk", bb.getStrengthSupported());
        } catch (Throwable t) {
            o.put("bassOk", false);
        } finally {
            if (bb != null) try { bb.release(); } catch (Throwable t) { /* ignora */ }
        }
        Virtualizer vz = null;
        try {
            vz = new Virtualizer(0, 0);
            o.put("virtOk", vz.getStrengthSupported());
        } catch (Throwable t) {
            o.put("virtOk", false);
        } finally {
            if (vz != null) try { vz.release(); } catch (Throwable t) { /* ignora */ }
        }
        return o;
    }
}
