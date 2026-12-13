package com.caveirax.micbooster;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Roda DENTRO do Shizuku (processo "shell", uid 2000). Nao usa nenhuma classe do Capacitor.
 *
 * Fluxo: capta o microfone como "shell" -> para CADA app-alvo ligado monta a fonte escolhida
 * (MIC, REPLAY, MUSICA, MIC+MUSICA, MIC+REPLAY) com volume de cada uma, passa pela cadeia propria do app
 * e escreve no injetor (AudioPolicy) do UID dele. Apps nao ligados nao sao tocados.
 * Exige Android 13+ (MIX_ROLE_INJECTOR + RULE_MATCH_UID).
 */
public class InjectorUserService extends Binder {

    static final int T_ENABLE = 1, T_DISABLE = 2, T_STOP = 3, T_PARAMS = 4, T_STATUS = 5, T_CMD = 6, T_MUSIC = 7;
    private static final int T_DESTROY = 16777115;
    private static final String TAG = "CX-Injector";
    private static final int RATE = CxDsp.RATE;
    private static final int BLOCK = 960; // 20 ms
    private static final int MUSIC_MAX = RATE * 60 * 8;

    private final Context context;
    private final Object lock = new Object();

    private Object policy;
    private AudioManager audioManager;
    private AudioRecord rec;
    private Thread thread;
    private volatile boolean running;
    private String a11yState = "-", capState = "idle", lastErr = "", diag = "";
    private int[] a11yBaseline;
    private boolean a11yApplied, wantA11y = true;
    private volatile int srcUsed = -1;

    // fontes globais
    private final CxDsp.Player music = new CxDsp.Player(), replay = new CxDsp.Player();
    private final CxDsp.Recorder recorder = new CxDsp.Recorder();
    private final CxDsp.NoiseReducer calibNr = new CxDsp.NoiseReducer();
    private volatile boolean calibWatching;
    private final CxDsp.Tone tone = new CxDsp.Tone();

    /** um app-alvo: injetor, fonte, volumes e cadeia propria */
    private static final class Target {
        final int uid;
        final CxDsp.Chain chain = new CxDsp.Chain();
        final CxDsp.Limiter fin = new CxDsp.Limiter();
        volatile String src = "mic";
        volatile float vMic = 1, vRep = 1, vMus = 1;
        volatile boolean muted, toneOn;
        boolean rawMode;
        Object mix;
        volatile AudioTrack track;
        String state = "-";
        volatile long written, underruns;

        Target(int uid) {
            this.uid = uid;
            fin.on = true;
            fin.ceil = 0.95;
        }
    }

    private final LinkedHashMap<Integer, Target> map = new LinkedHashMap<>();
    private final List<Target> allTracks = new ArrayList<>();
    private volatile Target[] snap = new Target[0];

    public InjectorUserService(Context context) {
        this.context = context;
    }

    public InjectorUserService() {
        this.context = null;
    }

    // ---------------------------------------------------------------- binder

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == T_DESTROY) {
            try { stopAll(); } catch (Throwable t) { /* ignora */ }
            System.exit(0);
            return true;
        }
        if (code < T_ENABLE || code > T_MUSIC) return super.onTransact(code, data, reply, flags);
        String res;
        long id = Binder.clearCallingIdentity(); // o sistema precisa ver o "shell"
        try {
            synchronized (lock) {
                switch (code) {
                    case T_ENABLE: res = enable(data.readInt(), data.readInt() == 1, data.readString()); break;
                    case T_DISABLE: res = disable(data.readInt()); break;
                    case T_STOP: res = stopAll(); break;
                    case T_PARAMS: res = params(data.readInt(), data.readString()); break;
                    case T_CMD: res = cmd(data.readString()); break;
                    case T_MUSIC: res = musicLoad(ParcelFileDescriptor.CREATOR.createFromParcel(data)); break;
                    default: res = status(); break;
                }
            }
        } catch (Throwable t) {
            lastErr = root(t);
            Log.e(TAG, "falha " + code, t);
            res = "ERRO: " + lastErr;
        } finally {
            Binder.restoreCallingIdentity(id);
        }
        if (reply != null) {
            reply.writeNoException();
            reply.writeString(res);
        }
        return true;
    }

    private static String root(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }

    private void publish() {
        snap = map.values().toArray(new Target[0]);
    }

    // ---------------------------------------------------------------- configuracao (JSON)

    private static float f(JSONObject o, String k, double d) {
        return (float) o.optDouble(k, d);
    }

    private void applyCfg(Target t, String json) {
        try {
            JSONObject o = new JSONObject(json == null ? "{}" : json);
            CxDsp.Cfg c = t.chain.cfg;
            t.src = o.optString("src", t.src);
            t.vMic = f(o, "vMic", t.vMic * 100) / 100f;
            t.vRep = f(o, "vRep", t.vRep * 100) / 100f;
            t.vMus = f(o, "vMus", t.vMus * 100) / 100f;
            String m = o.optString("mode", "proc");
            c.mode = "direct".equals(m) ? 1 : "raw".equals(m) ? 2 : "studio".equals(m) ? 3 : 0;
            t.rawMode = c.mode == 2;
            c.gainDb = f(o, "gain", 6);
            c.hpf = f(o, "hpf", 80);
            c.nr = f(o, "nr", 0);
            c.micPitch = f(o, "pitch", 0);
            c.useEq = o.optBoolean("eqOn", false);
            JSONArray eq = o.optJSONArray("eq");
            for (int i = 0; i < 8; i++) c.eq[i] = eq == null ? 0 : (float) eq.optDouble(i, 0);
            JSONObject a = o.optJSONObject("c1");
            if (a != null) { c.c1On = a.optBoolean("on", true); c.c1Thr = f(a, "thr", -18); c.c1Ratio = f(a, "ratio", 3); c.c1Atk = f(a, "atk", 5); c.c1Rel = f(a, "rel", 120); }
            a = o.optJSONObject("c2");
            if (a != null) { c.c2On = a.optBoolean("on", false); c.c2Thr = f(a, "thr", -12); c.c2Ratio = f(a, "ratio", 2); c.c2Atk = f(a, "atk", 20); c.c2Rel = f(a, "rel", 250); }
            c.par = f(o, "par", 0);
            c.makeup = f(o, "makeup", 0);
            a = o.optJSONObject("agc");
            if (a != null) { c.agcOn = a.optBoolean("on", false); c.agcTarget = f(a, "tgt", -18); }
            c.sat = f(o, "sat", 0);
            a = o.optJSONObject("lim");
            if (a != null) { c.limOn = a.optBoolean("on", true); c.limCeil = f(a, "ceil", -1); }
            a = o.optJSONObject("echo");
            if (a != null) { c.echoOn = a.optBoolean("on", false); c.echoMs = f(a, "ms", 250); c.echoFb = f(a, "fb", 0.3); c.echoMix = f(a, "mix", 0.25); }
            c.dirty = true;
        } catch (Throwable e) {
            lastErr = "config: " + root(e);
        }
    }

    // ---------------------------------------------------------------- ligar / desligar um app

    private String enable(int uid, boolean a11y, String cfg) throws Exception {
        if (context == null) throw new IllegalStateException("UserService sem Context (precisa Shizuku API 13+)");
        StringBuilder dg = new StringBuilder();
        int me = Os.getuid();
        dg.append(me == 2000 || me == 0 ? "OK" : "FALHA").append("  servico como shell/root (uid ").append(me).append(")\n");
        if (me != 2000 && me != 0) { diag = dg.toString(); throw new SecurityException("O servico nao esta como shell/root; uid=" + me); }
        dg.append(Build.VERSION.SDK_INT >= 33 ? "OK" : "FALHA").append("  Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(", precisa 33+)\n");
        wantA11y = a11y;
        Target t = map.get(uid);
        boolean isNew = t == null;
        if (isNew) t = new Target(uid);
        applyCfg(t, cfg);
        if (isNew) {
            map.put(uid, t);
            try {
                rebuild();
                dg.append("OK  politica de audio registrada e injetor criado para o UID ").append(uid).append('\n');
            } catch (Throwable e) {
                map.remove(uid);
                publish();
                try { rebuild(); } catch (Throwable x) { /* ignora */ }
                diag = dg.append("FALHA  ").append(root(e)).append('\n').toString();
                throw e;
            }
        }
        publish();
        if (!running) startCapture();
        // espera a captura abrir para o diagnostico
        for (int i = 0; i < 40 && running && rec == null && !capState.startsWith("FALHA"); i++) SystemClock.sleep(100);
        dg.append(rec != null ? "OK" : "FALHA").append("  captura do microfone: ").append(capState).append('\n');
        dg.append("..  liberar captura (acessibilidade): ").append(a11yState).append('\n');
        diag = dg.toString();
        if (rec == null) throw new IllegalStateException(capState + " " + lastErr);
        return "INICIADO uid=" + uid + " apps=" + map.size();
    }

    private String disable(int uid) throws Exception {
        if (map.remove(uid) == null) return "JA PARADO";
        publish();
        if (map.isEmpty()) return stopAll();
        rebuild();
        return "PARADO uid=" + uid + " apps=" + map.size();
    }

    private String params(int uid, String cfg) {
        Target t = map.get(uid);
        if (t == null) return "NAO LIGADO";
        applyCfg(t, cfg);
        return "OK";
    }

    private String stopAll() {
        running = false;
        Thread th = thread;
        thread = null;
        if (th != null && th != Thread.currentThread()) {
            try { th.join(800); } catch (InterruptedException e) { /* ignora */ }
        }
        try { if (rec != null) { rec.stop(); rec.release(); } } catch (Throwable e) { /* ignora */ }
        rec = null;
        map.clear();
        publish();
        unregisterAndRelease();
        a11yRestore();
        recorder.stop();
        music.pause();
        replay.pause();
        capState = "idle";
        return "PARADO";
    }

    // ---------------------------------------------------------------- AudioPolicy (um injetor por UID)

    private void unregisterAndRelease() {
        try {
            if (audioManager != null && policy != null) {
                AudioManager.class.getMethod("unregisterAudioPolicy", Class.forName("android.media.audiopolicy.AudioPolicy"))
                        .invoke(audioManager, policy);
            }
        } catch (Throwable e) { /* ignora */ }
        policy = null;
        audioManager = null;
        for (Target t : allTracks) {
            AudioTrack k = t.track;
            t.track = null;
            try { if (k != null) { k.pause(); k.flush(); k.release(); } } catch (Throwable e) { /* ignora */ }
        }
        allTracks.clear();
    }

    /** refaz a politica com um injetor para cada app ligado; so esses UIDs sao tocados */
    private void rebuild() throws Exception {
        unregisterAndRelease();
        if (map.isEmpty()) return;
        if (Build.VERSION.SDK_INT < 33)
            throw new IllegalStateException("Precisa do Android 13 ou mais novo para injetar so no app escolhido (este aparelho: Android " + Build.VERSION.RELEASE + ").");

        Class<?> ruleB = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Class<?> ruleC = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> mixB = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Class<?> mixC = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> polC = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> polB = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();

        Object pb = polB.getConstructor(Context.class).newInstance(context);
        for (Target t : map.values()) {
            Object rb = ruleB.getConstructor().newInstance();
            rb = ruleB.getMethod("setTargetMixRole", int.class).invoke(rb, 1); // MIX_ROLE_INJECTOR
            rb = ruleB.getMethod("addMixRule", int.class, Object.class).invoke(rb, 4, Integer.valueOf(t.uid)); // RULE_MATCH_UID
            Object rule = ruleB.getMethod("build").invoke(rb);
            Object mb = mixB.getConstructor(ruleC).newInstance(rule);
            mixB.getMethod("setFormat", AudioFormat.class).invoke(mb, fmt);
            mixB.getMethod("setRouteFlags", int.class).invoke(mb, 2); // ROUTE_FLAG_LOOP_BACK
            t.mix = mixB.getMethod("build").invoke(mb);
            polB.getMethod("addMix", mixC).invoke(pb, t.mix);
        }
        policy = polB.getMethod("build").invoke(pb);
        audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) throw new IllegalStateException("AudioManager indisponivel");
        int rc = (Integer) AudioManager.class.getMethod("registerAudioPolicy", polC).invoke(audioManager, policy);
        if (rc != 0) throw new IllegalStateException("registerAudioPolicy rc=" + rc);
        for (Target t : map.values()) {
            Object o = polC.getMethod("createAudioTrackSource", mixC).invoke(policy, t.mix);
            if (!(o instanceof AudioTrack)) throw new IllegalStateException("createAudioTrackSource retornou " + o);
            AudioTrack k = (AudioTrack) o;
            if (k.getState() != AudioTrack.STATE_INITIALIZED)
                throw new IllegalStateException("AudioTrack do injetor nao inicializou; state=" + k.getState());
            k.play();
            t.track = k;
            t.state = "injetando";
            allTracks.add(t);
        }
        publish();
    }

    private void startCapture() {
        a11yApply();
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                capture();
            }
        }, "cx-injector");
        thread.start();
    }

    // ---------------------------------------------------------------- liberar captura em segundo plano

    private int[] enabledA11yUids() {
        List<Integer> l = new ArrayList<>();
        try {
            AccessibilityManager am = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                List<AccessibilityServiceInfo> s = am.getEnabledAccessibilityServiceList(-1);
                if (s != null) for (AccessibilityServiceInfo i : s) {
                    if (i.getResolveInfo() != null && i.getResolveInfo().serviceInfo != null
                            && i.getResolveInfo().serviceInfo.applicationInfo != null) {
                        Integer u = i.getResolveInfo().serviceInfo.applicationInfo.uid;
                        if (!l.contains(u)) l.add(u);
                    }
                }
            }
        } catch (Throwable e) { /* ignora */ }
        int[] r = new int[l.size()];
        for (int i = 0; i < r.length; i++) r[i] = l.get(i);
        return r;
    }

    private static int setA11y(int[] uids) throws Exception {
        Method m = Class.forName("android.media.AudioSystem").getDeclaredMethod("setA11yServicesUids", int[].class);
        m.setAccessible(true);
        Object r = m.invoke(null, (Object) uids);
        return r instanceof Integer ? (Integer) r : 0;
    }

    /** marca o uid shell como "acessibilidade" para o sistema nao silenciar a captura quando o app-alvo usa o microfone */
    private void a11yApply() {
        if (!wantA11y) { a11yState = "desligado"; return; }
        if (a11yApplied) return;
        try {
            a11yBaseline = enabledA11yUids();
            int[] n = new int[a11yBaseline.length + 1];
            System.arraycopy(a11yBaseline, 0, n, 0, a11yBaseline.length);
            n[a11yBaseline.length] = Os.getuid();
            int rc = setA11y(n);
            a11yApplied = rc == 0;
            a11yState = rc == 0 ? "ok" : "rc=" + rc;
        } catch (Throwable e) {
            a11yState = "falhou: " + root(e);
        }
    }

    private void a11yRestore() {
        if (!a11yApplied) return;
        try { setA11y(a11yBaseline != null ? a11yBaseline : new int[0]); } catch (Throwable e) { /* ignora */ }
        a11yApplied = false;
    }

    // ---------------------------------------------------------------- captura como shell

    private static final class ShellCtx extends ContextWrapper {
        private final int uid;

        ShellCtx(Context base, int uid) {
            super(base);
            this.uid = uid;
        }

        // sem @Override: o metodo e oculto no SDK publico, mas existe no sistema
        public String getOpPackageName() {
            return "com.android.shell";
        }

        @Override
        public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(uid).setPackageName("com.android.shell").build();
        }
    }

    private Context shellContext() {
        try {
            Context base = context.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
            return Build.VERSION.SDK_INT >= 31 ? new ShellCtx(base, Os.getuid()) : base;
        } catch (Throwable e) {
            return context;
        }
    }

    private AudioRecord openRecord(final int src, final Context sc) {
        final int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        final int size = Math.max(min, BLOCK * 2 * 4);
        final AtomicReference<AudioRecord> out = new AtomicReference<>();
        final CountDownLatch l = new CountDownLatch(1);
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    AudioRecord.Builder b = new AudioRecord.Builder().setAudioSource(src)
                            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                            .setBufferSizeInBytes(size);
                    if (Build.VERSION.SDK_INT >= 31) {
                        try {
                            Method m = AudioRecord.Builder.class.getMethod("setContext", Context.class);
                            m.invoke(b, sc);
                        } catch (Throwable e) {
                            Log.w(TAG, "setContext indisponivel", e);
                        }
                    }
                    out.set(b.build());
                } catch (Throwable e) {
                    lastErr = "src=" + src + " " + root(e);
                    Log.w(TAG, lastErr, e);
                } finally {
                    l.countDown();
                }
            }
        };
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) r.run();
            else {
                new Handler(Looper.getMainLooper()).post(r);
                if (!l.await(2500, TimeUnit.MILLISECONDS)) lastErr = "timeout ao criar AudioRecord";
            }
        } catch (Throwable e) {
            lastErr = root(e);
        }
        AudioRecord a = out.get();
        if (a == null) return null;
        try {
            if (a.getState() != AudioRecord.STATE_INITIALIZED) { a.release(); return null; }
            a.startRecording();
            SystemClock.sleep(120);
            if (a.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) { a.release(); return null; }
            try {
                if (Build.VERSION.SDK_INT >= 29 && a.getActiveRecordingConfiguration() != null
                        && a.getActiveRecordingConfiguration().isClientSilenced()) {
                    lastErr = "src=" + src + " silenciado pelo Android";
                    a.stop();
                    a.release();
                    return null;
                }
            } catch (Throwable ignore) {
                // segue sem a checagem
            }
            return a;
        } catch (Throwable e) {
            lastErr = "src=" + src + " " + root(e);
            try { a.release(); } catch (Throwable x) { /* ignora */ }
            return null;
        }
    }

    private void capture() {
        boolean failed = false;
        try {
            Context sc = shellContext();
            boolean wantRaw = false;
            for (Target t : snap) wantRaw |= t.rawMode;
            int[] order = wantRaw ? new int[]{9, 1, 7, 0, 6} : new int[]{1, 7, 0, 9, 6};
            AudioRecord a = null;
            for (int src : order) {
                capState = "tentando fonte " + src;
                a = openRecord(src, sc);
                if (a != null) { srcUsed = src; break; }
            }
            if (a == null) {
                capState = "FALHA: nenhuma fonte de microfone abriu (" + lastErr + ")";
                failed = true;
                return;
            }
            rec = a;
            capState = "captando (fonte " + srcUsed + ")";
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable e) { /* ignora */ }
            short[] buf = new short[BLOCK], outS = new short[BLOCK];
            float[] mic = new float[BLOCK], tmp = new float[BLOCK], mus = new float[BLOCK], rep = new float[BLOCK], cal = new float[BLOCK];
            while (running) {
                int n = a.read(buf, 0, BLOCK);
                if (n < 0) { capState = "FALHA: read=" + n; failed = true; break; }
                if (n == 0) continue;
                for (int i = 0; i < n; i++) mic[i] = buf[i] / 32768f;
                // calibracao do ruido (com o microfone cru)
                if (calibNr.calibRemainingMs() > 0) {
                    System.arraycopy(mic, 0, cal, 0, n);
                    calibNr.process(cal, n);
                    calibWatching = true;
                } else if (calibWatching) {
                    calibWatching = false;
                    for (Target t : snap) t.chain.nr.copyProfileFrom(calibNr);
                }
                recorder.write(mic, n);
                boolean pm = music.read(mus, n), pr = replay.read(rep, n);
                for (Target t : snap) {
                    AudioTrack k = t.track;
                    if (k == null) continue;
                    String s = t.src;
                    boolean useMic = s.contains("mic"), useRep = s.contains("replay"), useMus = s.contains("music");
                    if (t.chain.nr.hasProfile != calibNr.hasProfile && calibNr.hasProfile) t.chain.nr.copyProfileFrom(calibNr);
                    System.arraycopy(mic, 0, tmp, 0, n);
                    t.chain.process(tmp, n); // sempre roda para os medidores e o estado dos filtros
                    boolean extra = useRep || useMus;
                    for (int i = 0; i < n; i++) {
                        float v = useMic ? tmp[i] * t.vMic : 0f;
                        if (useRep && pr) v += rep[i] * t.vRep;
                        if (useMus && pm) v += mus[i] * t.vMus;
                        if (extra) v = t.fin.run(v);
                        if (t.muted) v = 0f;
                        outS[i] = (short) Math.max(-32768, Math.min(32767, Math.round(v * 32767f)));
                    }
                    if (t.toneOn) {
                        tone.fill(tmp, n, 1000, 0.25f);
                        for (int i = 0; i < n; i++) outS[i] = (short) Math.round(tmp[i] * 32767f);
                    }
                    int w = k.write(outS, 0, n, AudioTrack.WRITE_BLOCKING);
                    if (w > 0) t.written += w;
                    if (Build.VERSION.SDK_INT >= 24) t.underruns = k.getUnderrunCount();
                }
            }
        } catch (Throwable e) {
            capState = "FALHA: " + root(e);
            failed = true;
            Log.e(TAG, "captura", e);
        } finally {
            running = false;
            try { if (rec != null) { rec.stop(); rec.release(); } } catch (Throwable e) { /* ignora */ }
            rec = null;
        }
        if (failed) {
            // sem captura os injetores so entregariam silencio: solta todos os apps
            synchronized (lock) {
                String keep = capState;
                stopAll();
                capState = keep;
            }
        }
    }

    // ---------------------------------------------------------------- musica (arquivo ja convertido em PCM 16 bits, 48 kHz, mono)

    private String musicLoad(ParcelFileDescriptor pfd) throws Exception {
        music.stop();
        short[] d;
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(1 << 20);
            byte[] b = new byte[65536];
            int r;
            while ((r = in.read(b)) > 0) {
                bo.write(b, 0, r);
                if (bo.size() > MUSIC_MAX * 2) break;
            }
            byte[] all = bo.toByteArray();
            int n = Math.min(all.length / 2, MUSIC_MAX);
            d = new short[n];
            for (int i = 0; i < n; i++) d[i] = (short) ((all[2 * i] & 0xff) | (all[2 * i + 1] << 8));
        } catch (OutOfMemoryError e) {
            music.data = null;
            return "ERRO: sem memoria para essa musica";
        }
        music.load(d, d.length);
        return "OK " + music.lenMs();
    }

    // ---------------------------------------------------------------- comandos gerais

    private String cmd(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        String c = o.optString("c");
        switch (c) {
            case "musicPlay": music.speed = f(o, "speed", music.speed); music.pitchSt = f(o, "pitch", music.pitchSt); music.play(o.optBoolean("loop", false)); return "OK";
            case "musicPause": music.pause(); return "OK";
            case "musicResume": music.resume(); return "OK";
            case "musicStop": music.stop(); return "OK";
            case "musicParams": music.speed = f(o, "speed", music.speed); music.pitchSt = f(o, "pitch", music.pitchSt); music.loop = o.optBoolean("loop", music.loop); return "OK";
            case "musicSeek": music.pos = Math.max(0, Math.min(music.len, o.optDouble("ms", 0) * RATE / 1000)); return "OK";
            case "recStart": replay.stop(); recorder.start(); return "OK";
            case "recStop": recorder.stop(); replay.load(recorder.buf, recorder.len); return "OK " + (recorder.len * 1000 / RATE);
            case "replayPlay":
                if (recorder.recording) { recorder.stop(); }
                if (replay.data != recorder.buf || replay.len != recorder.len) replay.load(recorder.buf, recorder.len);
                replay.speed = f(o, "speed", replay.speed); replay.pitchSt = f(o, "pitch", replay.pitchSt); replay.formant = f(o, "formant", replay.formant);
                replay.play(o.optBoolean("loop", false)); return replay.len > 0 ? "OK" : "ERRO: nada gravado";
            case "replayPause": replay.pause(); return "OK";
            case "replayResume": replay.resume(); return "OK";
            case "replayStop": replay.stop(); return "OK";
            case "replayParams": replay.speed = f(o, "speed", replay.speed); replay.pitchSt = f(o, "pitch", replay.pitchSt); replay.formant = f(o, "formant", replay.formant); replay.loop = o.optBoolean("loop", replay.loop); return "OK";
            case "nrCalib": calibNr.calibrate(o.optInt("ms", 2000)); return "OK";
            case "mute": { Target t = map.get(o.optInt("uid")); if (t != null) t.muted = o.optBoolean("on"); return "OK"; }
            case "tone": { Target t = map.get(o.optInt("uid")); if (t != null) t.toneOn = o.optBoolean("on"); return "OK"; }
            case "mixerList": return mixerList();
            case "mixerSet": return mixerSet(o.optInt("uid"), (float) o.optDouble("vol", 1));
            default: return "ERRO: comando desconhecido";
        }
    }

    // ---------------------------------------------------------------- mixer de volume por app (UID)

    private final Map<Integer, Float> uidVol = new HashMap<>();
    private boolean pbCallback;

    private final AudioManager.AudioPlaybackCallback pbCb = new AudioManager.AudioPlaybackCallback() {
        @Override
        public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> cfgs) {
            try {
                for (AudioPlaybackConfiguration c : cfgs) {
                    Float v = uidVol.get(clientUid(c));
                    if (v != null) setPlayerVolume(c, v);
                }
            } catch (Throwable e) { /* ignora */ }
        }
    };

    private static int clientUid(AudioPlaybackConfiguration c) throws Exception {
        return (Integer) AudioPlaybackConfiguration.class.getMethod("getClientUid").invoke(c);
    }

    private static boolean started(AudioPlaybackConfiguration c) {
        try { return (Integer) AudioPlaybackConfiguration.class.getMethod("getPlayerState").invoke(c) == 2; } catch (Throwable e) { return true; }
    }

    private static boolean setPlayerVolume(AudioPlaybackConfiguration c, float v) throws Exception {
        Object p = AudioPlaybackConfiguration.class.getMethod("getPlayerProxy").invoke(c);
        if (p == null) return false;
        p.getClass().getMethod("setVolume", float.class).invoke(p, v);
        return true;
    }

    private String mixerList() throws Exception {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        JSONArray a = new JSONArray();
        Map<Integer, Boolean> seen = new LinkedHashMap<>();
        for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations()) {
            int uid = clientUid(c);
            if (uid < 10000 || !started(c)) continue;
            boolean ok = false;
            try { ok = AudioPlaybackConfiguration.class.getMethod("getPlayerProxy").invoke(c) != null; } catch (Throwable e) { /* ignora */ }
            if (!seen.containsKey(uid) || ok) seen.put(uid, ok);
        }
        for (Map.Entry<Integer, Boolean> e : seen.entrySet()) {
            JSONObject o = new JSONObject();
            o.put("uid", e.getKey());
            o.put("ctl", e.getValue());
            Float v = uidVol.get(e.getKey());
            o.put("vol", Math.round((v == null ? 1f : v) * 100));
            a.put(o);
        }
        return a.toString();
    }

    private String mixerSet(int uid, float vol) throws Exception {
        if (uid < 10000 || vol < 0 || vol > 1 || Float.isNaN(vol)) return "ERRO: volume invalido";
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        int found = 0, ok = 0;
        for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations()) {
            if (clientUid(c) != uid || !started(c)) continue;
            found++;
            try { if (setPlayerVolume(c, vol)) ok++; } catch (Throwable e) { lastErr = "mixer: " + root(e); }
        }
        if (ok == 0) return "ERRO: este app nao libera volume individual";
        uidVol.put(uid, vol);
        if (!pbCallback) {
            am.registerAudioPlaybackCallback(pbCb, new Handler(Looper.getMainLooper()));
            pbCallback = true;
        }
        return "OK " + ok + "/" + found;
    }

    // ---------------------------------------------------------------- status (JSON)

    private String status() {
        JSONObject o = new JSONObject();
        try {
            JSONArray act = new JSONArray(), ts = new JSONArray();
            for (Target t : snap) {
                act.put(t.uid);
                JSONObject j = new JSONObject();
                j.put("uid", t.uid);
                j.put("in", Math.round(t.chain.inDb));
                j.put("out", Math.round(t.chain.outDb));
                j.put("written", t.written);
                j.put("under", t.underruns);
                j.put("muted", t.muted);
                j.put("tone", t.toneOn);
                ts.put(j);
            }
            o.put("active", act);
            o.put("targets", ts);
            o.put("capture", capState);
            o.put("a11y", a11yState);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("err", lastErr);
            o.put("diag", diag);
            JSONObject m = new JSONObject();
            m.put("loaded", music.len > 0);
            m.put("playing", music.playing);
            m.put("pos", music.posMs());
            m.put("len", music.lenMs());
            m.put("ended", music.ended);
            o.put("music", m);
            JSONObject r = new JSONObject();
            r.put("rec", recorder.recording);
            r.put("recMs", recorder.len * 1000 / RATE);
            r.put("playing", replay.playing);
            r.put("pos", replay.posMs());
            r.put("len", replay.lenMs());
            r.put("ended", replay.ended);
            o.put("replay", r);
            JSONObject n = new JSONObject();
            n.put("has", calibNr.hasProfile);
            n.put("calibMs", calibNr.calibRemainingMs());
            o.put("nr", n);
        } catch (Throwable e) {
            return "{\"err\":\"" + root(e) + "\"}";
        }
        return o.toString();
    }
}
