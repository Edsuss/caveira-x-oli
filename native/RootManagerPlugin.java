package com.caveirax.micbooster;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import rikka.shizuku.Shizuku;

/**
 * ROOT MANAGER: detecta o Shizuku, pede autorizacao, confere permissoes, concede o que o Shizuku
 * permite (sem Magisk) e controla o equalizador no audio do sistema.
 * Shizuku nao e root: roda como "shell" do ADB (uid 2000) ou como root se ele ja foi iniciado assim.
 */
@CapacitorPlugin(name = "RootManager")
public class RootManagerPlugin extends Plugin {

    static final String SHIZUKU = "moe.shizuku.privileged.api";
    static final String BREVENT = "me.piebridge.brevent";
    private static final int REQ = 4242;

    private final ExecutorService ex = Executors.newSingleThreadExecutor();
    private PluginCall pendingReq;

    private final Shizuku.OnRequestPermissionResultListener permL = new Shizuku.OnRequestPermissionResultListener() {
        @Override
        public void onRequestPermissionResult(int requestCode, int grantResult) {
            if (requestCode != REQ) return;
            PluginCall c = pendingReq;
            pendingReq = null;
            if (c != null) {
                c.resolve(status());
                getBridge().releaseCall(c);
            }
            notifyListeners("shizuku", status());
        }
    };
    private final Shizuku.OnBinderReceivedListener recvL = new Shizuku.OnBinderReceivedListener() {
        @Override
        public void onBinderReceived() {
            notifyListeners("shizuku", status());
        }
    };
    private final Shizuku.OnBinderDeadListener deadL = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            notifyListeners("shizuku", status());
        }
    };

    @Override
    public void load() {
        SystemFx.init(getContext());
        try {
            Shizuku.addRequestPermissionResultListener(permL);
            Shizuku.addBinderReceivedListenerSticky(recvL);
            Shizuku.addBinderDeadListener(deadL);
        } catch (Throwable t) {
            // ignora
        }
    }

    @Override
    protected void handleOnDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(permL);
            Shizuku.removeBinderReceivedListener(recvL);
            Shizuku.removeBinderDeadListener(deadL);
        } catch (Throwable t) {
            // ignora
        }
    }

    // ---------- utilidades ----------

    private boolean installed(String pkg) {
        try {
            getContext().getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean granted(String perm) {
        return ContextCompat.checkSelfPermission(getContext(), perm) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean overlay() {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(getContext());
    }

    private boolean battery() {
        try {
            PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
            return Build.VERSION.SDK_INT < 23 || pm.isIgnoringBatteryOptimizations(getContext().getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private int gInt(String name) {
        try {
            return Settings.Global.getInt(getContext().getContentResolver(), name, 0);
        } catch (Exception e) {
            return 0;
        }
    }

    JSObject status() {
        JSObject o = new JSObject();
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("release", Build.VERSION.RELEASE);
        o.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        o.put("shizukuInstalled", installed(SHIZUKU));
        boolean run = false;
        try { run = Shizuku.pingBinder(); } catch (Throwable t) { /* ignora */ }
        o.put("shizukuRunning", run);
        boolean ok = false;
        if (run) {
            try {
                ok = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
                o.put("shizukuVersion", Shizuku.getVersion());
                o.put("shizukuUid", Shizuku.getUid());
                o.put("preV11", Shizuku.isPreV11());
            } catch (Throwable t) {
                // ignora
            }
        }
        o.put("shizukuGranted", ok);
        o.put("brevent", installed(BREVENT));
        o.put("devOptions", gInt("development_settings_enabled") == 1);
        o.put("adbUsb", gInt("adb_enabled") == 1);
        o.put("adbWifi", gInt("adb_wifi_enabled") == 1);
        o.put("overlay", overlay());
        return o;
    }

    private JSObject perm(String id, String label, boolean applicable, boolean ok) {
        JSObject p = new JSObject();
        p.put("id", id);
        p.put("label", label);
        p.put("applicable", applicable);
        p.put("granted", ok);
        return p;
    }

    private JSArray perms() {
        JSArray a = new JSArray();
        int sdk = Build.VERSION.SDK_INT;
        a.put(perm("mic", "Microfone (RECORD_AUDIO)", true, granted(Manifest.permission.RECORD_AUDIO)));
        a.put(perm("notif", "Notificações", sdk >= 33, sdk < 33 || granted("android.permission.POST_NOTIFICATIONS")));
        a.put(perm("bt", "Bluetooth (conectar)", sdk >= 31, sdk < 31 || granted("android.permission.BLUETOOTH_CONNECT")));
        a.put(perm("overlay", "Exibir sobre outros apps (bolhas)", true, overlay()));
        a.put(perm("dump", "Ler estado do áudio (DUMP)", true, granted("android.permission.DUMP")));
        a.put(perm("battery", "Sem restrição de bateria", sdk >= 23, battery()));
        return a;
    }

    private String shellPerm(String id) {
        String p = getContext().getPackageName();
        switch (id) {
            case "mic": return "pm grant " + p + " android.permission.RECORD_AUDIO";
            case "notif": return "pm grant " + p + " android.permission.POST_NOTIFICATIONS";
            case "bt": return "pm grant " + p + " android.permission.BLUETOOTH_CONNECT";
            case "overlay": return "appops set " + p + " SYSTEM_ALERT_WINDOW allow";
            case "dump": return "pm grant " + p + " android.permission.DUMP";
            case "battery": return "cmd deviceidle whitelist +" + p;
            case "bgops": return "cmd appops set " + p + " RUN_IN_BACKGROUND allow && cmd appops set " + p + " RUN_ANY_IN_BACKGROUND allow";
            case "bucket": return "am set-standby-bucket " + p + " active";
            default: return null;
        }
    }

    private JSObject feat(String id, String label, String state, String detail) {
        JSObject f = new JSObject();
        f.put("id", id);
        f.put("label", label);
        f.put("state", state); // done | todo | na
        f.put("detail", detail);
        return f;
    }

    private JSObject permFeat(JSArray ps, String id, boolean sh) {
        try {
            for (int i = 0; i < ps.length(); i++) {
                JSObject p = JSObject.fromJSONObject(ps.getJSONObject(i));
                if (!id.equals(p.getString("id"))) continue;
                String label = p.getString("label");
                if (!Boolean.TRUE.equals(p.getBoolean("applicable"))) return feat(id, label, "na", "Não se aplica a este Android.");
                if (Boolean.TRUE.equals(p.getBoolean("granted"))) return feat(id, label, "done", "Já concedido.");
                if (sh) return feat(id, label, "todo", "Pode ser concedido pelo Shizuku.");
                return feat(id, label, "na", "Precisa do Shizuku autorizado.");
            }
        } catch (Exception e) {
            // ignora
        }
        return feat(id, id, "na", "Indisponível.");
    }

    // ---------- metodos expostos ao JS ----------

    @PluginMethod
    public void status(PluginCall call) {
        call.resolve(status());
    }

    @PluginMethod
    public void requestShizuku(PluginCall call) {
        try {
            if (!Shizuku.pingBinder()) {
                call.reject("O Shizuku não está em execução. Abra o Shizuku e toque em Iniciar.");
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                call.resolve(status());
                return;
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                call.reject("A autorização foi negada. No Shizuku, abra \"Apps autorizados\" e permita o Caveira X.");
                return;
            }
            pendingReq = call;
            getBridge().saveCall(call);
            Shizuku.requestPermission(REQ);
        } catch (Throwable t) {
            call.reject(String.valueOf(t.getMessage()));
        }
    }

    @PluginMethod
    public void openApp(PluginCall call) {
        String pkg = "brevent".equals(call.getString("app")) ? BREVENT : SHIZUKU;
        JSObject r = new JSObject();
        try {
            Intent i = getContext().getPackageManager().getLaunchIntentForPackage(pkg);
            boolean store = false;
            if (i == null) {
                store = true;
                i = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg));
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                getContext().startActivity(i);
            } catch (Exception e) {
                Intent w = new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + pkg));
                w.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(w);
            }
            r.put("store", store);
            call.resolve(r);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void openSettings(PluginCall call) {
        String t = call.getString("target", "dev");
        String action = "about".equals(t) ? Settings.ACTION_DEVICE_INFO_SETTINGS : Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS;
        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
        } catch (Exception e) {
            try {
                Intent i = new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
            } catch (Exception e2) {
                call.reject(String.valueOf(e2.getMessage()));
                return;
            }
        }
        call.resolve();
    }

    @PluginMethod
    public void checkCompat(final PluginCall call) {
        ex.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSObject st = status();
                    boolean sh = Boolean.TRUE.equals(st.getBoolean("shizukuGranted"));
                    JSArray ps = perms();
                    JSArray fs = new JSArray();
                    for (String id : new String[]{"mic", "notif", "bt", "overlay", "dump", "battery"}) fs.put(permFeat(ps, id, sh));
                    String pkg = getContext().getPackageName();
                    boolean breventRun = false;
                    if (sh) {
                        ShizukuShell.Res a = ShizukuShell.run("cmd appops get " + pkg + " RUN_ANY_IN_BACKGROUND");
                        boolean bg = a.ok() && a.out.toLowerCase().contains("allow");
                        fs.put(bg ? feat("bgops", "Permitir rodar em segundo plano", "done", "Já permitido.")
                                : feat("bgops", "Permitir rodar em segundo plano", "todo", "Libera o app nas restrições de segundo plano."));
                        if (Build.VERSION.SDK_INT >= 28) {
                            ShizukuShell.Res b = ShizukuShell.run("am get-standby-bucket " + pkg);
                            boolean act = b.ok() && b.out.trim().equals("10");
                            fs.put(act ? feat("bucket", "Prioridade \"ativo\" (standby bucket)", "done", "Já está como ativo.")
                                    : feat("bucket", "Prioridade \"ativo\" (standby bucket)", "todo", "Evita que o Android limite o app."));
                        }
                        ShizukuShell.Res c = ShizukuShell.run("ps -A");
                        breventRun = c.ok() && c.out.toLowerCase().contains("brevent");
                    } else {
                        fs.put(feat("bgops", "Permitir rodar em segundo plano", "na", "Precisa do Shizuku autorizado."));
                        if (Build.VERSION.SDK_INT >= 28) fs.put(feat("bucket", "Prioridade \"ativo\" (standby bucket)", "na", "Precisa do Shizuku autorizado."));
                    }
                    JSObject fx = SystemFx.probe();
                    boolean eq = Boolean.TRUE.equals(fx.getBoolean("eq"));
                    fs.put(eq ? feat("fx_eq", "Equalizador do sistema", "done", fx.getInteger("bands") + " bandas, " + fx.getDouble("minDb") + " a " + fx.getDouble("maxDb") + " dB")
                            : feat("fx_eq", "Equalizador do sistema", "na", "O Android/fabricante recusou: " + fx.getString("eqErr")));
                    fs.put(Boolean.TRUE.equals(fx.getBoolean("loud")) ? feat("fx_loud", "Realce de volume (LoudnessEnhancer)", "done", "Disponível.")
                            : feat("fx_loud", "Realce de volume (LoudnessEnhancer)", "na", "Não disponível neste aparelho."));
                    fs.put(Boolean.TRUE.equals(fx.getBoolean("bassOk")) ? feat("fx_bass", "Reforço de graves (BassBoost)", "done", "Disponível.")
                            : feat("fx_bass", "Reforço de graves (BassBoost)", "na", "Não disponível neste aparelho."));
                    JSObject r = new JSObject();
                    r.put("status", st);
                    r.put("perms", ps);
                    r.put("features", fs);
                    r.put("fx", fx);
                    r.put("breventRunning", breventRun);
                    r.put("shizukuOwner", sh);
                    call.resolve(r);
                } catch (Throwable t) {
                    call.reject(String.valueOf(t.getMessage()));
                }
            }
        });
    }

    @PluginMethod
    public void activate(final PluginCall call) {
        final JSArray ids = call.getArray("ids");
        ex.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!ShizukuShell.ready()) {
                        call.reject("O Shizuku não está ativo e autorizado para o Caveira X.");
                        return;
                    }
                    JSArray results = new JSArray();
                    if (ids != null) {
                        for (int i = 0; i < ids.length(); i++) {
                            String id = ids.getString(i);
                            String cmd = shellPerm(id);
                            if (cmd == null) continue;
                            ShizukuShell.Res r = ShizukuShell.run(cmd);
                            JSObject o = new JSObject();
                            o.put("id", id);
                            o.put("ok", r.ok());
                            o.put("out", r.out.length() > 160 ? r.out.substring(0, 160) : r.out);
                            results.put(o);
                        }
                    }
                    JSObject res = new JSObject();
                    res.put("results", results);
                    res.put("status", status());
                    res.put("perms", perms());
                    call.resolve(res);
                } catch (JSONException e) {
                    call.reject(String.valueOf(e.getMessage()));
                } catch (Throwable t) {
                    call.reject(String.valueOf(t.getMessage()));
                }
            }
        });
    }

    private double[] nums(JSArray a) {
        if (a == null) return null;
        try {
            double[] d = new double[a.length()];
            for (int i = 0; i < d.length; i++) d[i] = a.getDouble(i);
            return d;
        } catch (JSONException e) {
            return null;
        }
    }

    @PluginMethod
    public void setSystemFx(final PluginCall call) {
        ex.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Boolean on = call.getBoolean("on", false);
                    SystemFx.configure(getContext(), on != null && on, nums(call.getArray("freqs")), nums(call.getArray("gains")),
                            call.getInt("intensity", 100), call.getInt("loud", 0), call.getInt("bass", 0));
                    call.resolve(SystemFx.state());
                } catch (Throwable t) {
                    call.reject(String.valueOf(t.getMessage()));
                }
            }
        });
    }

    @PluginMethod
    public void getSystemFx(PluginCall call) {
        SystemFx.init(getContext());
        call.resolve(SystemFx.state());
    }

    @PluginMethod
    public void setBubble(final PluginCall call) {
        ex.execute(new Runnable() {
            @Override
            public void run() {
                Boolean on = call.getBoolean("on", false);
                boolean want = on != null && on;
                if (want && !overlay() && ShizukuShell.ready()) ShizukuShell.run(shellPerm("overlay"));
                JSObject r = new JSObject();
                r.put("overlay", overlay());
                if (want && !overlay()) {
                    r.put("bubble", false);
                } else {
                    SystemFx.setBubbleWanted(getContext(), want);
                    r.put("bubble", want);
                }
                call.resolve(r);
            }
        });
    }
}
