package com.caveirax.micbooster;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.Parcel;
import android.provider.Settings;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * APP ALVO: liga o servico InjectorUserService (no Shizuku) e troca a voz que o app-alvo
 * (HAGO, VEEKA, BIGO, Discord) recebe do microfone, escolhido pelo UID. Tambem: musica, replay, mixer, janela flutuante.
 */
@CapacitorPlugin(name = "Injector")
public class InjectorPlugin extends Plugin {

    private final ExecutorService ex = Executors.newSingleThreadExecutor();

    @Override
    public void load() {
        InjectorCtl.app = getContext().getApplicationContext();
    }

    private static String str(PluginCall c, String k) {
        JSObject o = c.getObject(k);
        return o == null ? "{}" : o.toString();
    }

    private String checkPkg(PluginCall call) {
        String pkg = call.getString("pkg", "");
        if (pkg == null || !InjectorCtl.allowed(pkg)) {
            call.reject("App nao permitido.");
            return null;
        }
        return pkg;
    }

    private interface Job { void run() throws Throwable; }

    private void bg(final PluginCall call, final Job j) {
        ex.execute(new Runnable() {
            @Override
            public void run() {
                try { j.run(); } catch (Throwable t) { call.reject(String.valueOf(t.getMessage() == null ? t.toString() : t.getMessage())); }
            }
        });
    }

    @PluginMethod
    public void apps(final PluginCall call) {
        JSArray a = new JSArray();
        for (String[] p : InjectorCtl.APPS) {
            JSObject o = new JSObject();
            int uid = InjectorCtl.uidOf(p[1]);
            o.put("name", p[0]);
            o.put("pkg", p[1]);
            o.put("installed", uid >= 0);
            o.put("uid", uid);
            a.put(o);
        }
        JSObject r = new JSObject();
        r.put("apps", a);
        r.put("shizuku", ShizukuShell.ready());
        call.resolve(r);
    }

    @PluginMethod
    public void enable(final PluginCall call) {
        final String pkg = checkPkg(call);
        if (pkg == null) return;
        InjectorCtl.setCfg(pkg, str(call, "cfg"));
        InjectorCtl.sel = pkg;
        final boolean a11y = call.getBoolean("a11y", true);
        bg(call, new Job() {
            public void run() throws Throwable {
                String r = InjectorCtl.enable(pkg, a11y);
                JSObject o = new JSObject();
                o.put("msg", r);
                call.resolve(o);
            }
        });
    }

    @PluginMethod
    public void disable(final PluginCall call) {
        final String pkg = checkPkg(call);
        if (pkg == null) return;
        bg(call, new Job() {
            public void run() throws Throwable {
                InjectorCtl.disable(pkg);
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void params(final PluginCall call) {
        final String pkg = checkPkg(call);
        if (pkg == null) return;
        InjectorCtl.setCfg(pkg, str(call, "cfg"));
        InjectorCtl.sel = pkg;
        bg(call, new Job() {
            public void run() throws Throwable {
                InjectorCtl.pushParams(pkg);
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void stopAll(final PluginCall call) {
        bg(call, new Job() {
            public void run() {
                InjectorCtl.stopAll();
                call.resolve();
            }
        });
    }

    /** estado completo (JSON do servico) + revisao das mudancas feitas pela janela flutuante */
    @PluginMethod
    public void status(final PluginCall call) {
        ex.execute(new Runnable() {
            @Override
            public void run() {
                JSObject r = new JSObject();
                r.put("shizuku", ShizukuShell.ready());
                boolean up = InjectorCtl.bound();
                r.put("bound", up);
                r.put("rev", InjectorCtl.rev);
                r.put("sel", InjectorCtl.sel);
                try {
                    if (up) r.put("st", new JSObject(InjectorCtl.status()));
                } catch (Throwable t) {
                    r.put("error", String.valueOf(t.getMessage()));
                }
                call.resolve(r);
            }
        });
    }

    /** configuracoes que a janela flutuante alterou (para a tela refletir) */
    @PluginMethod
    public void sync(PluginCall call) {
        JSObject r = new JSObject();
        r.put("rev", InjectorCtl.rev);
        r.put("sel", InjectorCtl.sel);
        JSObject m = new JSObject();
        synchronized (InjectorCtl.class) {
            for (java.util.Map.Entry<String, String> e : InjectorCtl.cfg.entrySet()) {
                try { m.put(e.getKey(), new JSObject(e.getValue())); } catch (Throwable t) { /* ignora */ }
            }
        }
        r.put("cfg", m);
        call.resolve(r);
    }

    @PluginMethod
    public void cmd(final PluginCall call) {
        final String j = str(call, "cmd");
        bg(call, new Job() {
            public void run() throws Throwable {
                if (!InjectorCtl.bound()) throw new IllegalStateException("Ligue o app-alvo primeiro (INICIAR MIC AO VIVO).");
                String r = InjectorCtl.cmd(j);
                JSObject o = new JSObject();
                o.put("r", r);
                if (r != null && r.startsWith("ERRO")) call.reject(r);
                else call.resolve(o);
            }
        });
    }

    // ---- biblioteca de musicas

    @PluginMethod
    public void libList(PluginCall call) {
        JSObject r = new JSObject();
        r.put("items", MusicLib.list(getContext()));
        call.resolve(r);
    }

    @PluginMethod
    public void libAdd(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(call, i, "libPicked");
    }

    @ActivityCallback
    private void libPicked(final PluginCall call, ActivityResult res) {
        if (call == null) return;
        if (res.getResultCode() != Activity.RESULT_OK || res.getData() == null) { call.reject("cancelado"); return; }
        final Intent d = res.getData();
        ex.execute(new Runnable() {
            @Override
            public void run() {
                int ok = 0;
                String err = "";
                try {
                    java.util.List<Uri> us = new java.util.ArrayList<>();
                    if (d.getClipData() != null) for (int i = 0; i < d.getClipData().getItemCount(); i++) us.add(d.getClipData().getItemAt(i).getUri());
                    else if (d.getData() != null) us.add(d.getData());
                    for (Uri u : us) {
                        try { MusicLib.add(getContext(), u); ok++; } catch (Throwable t) { err = String.valueOf(t.getMessage()); }
                    }
                } catch (Throwable t) { err = String.valueOf(t.getMessage()); }
                JSObject r = new JSObject();
                r.put("added", ok);
                r.put("error", err);
                r.put("items", MusicLib.list(getContext()));
                call.resolve(r);
            }
        });
    }

    @PluginMethod
    public void libRemove(PluginCall call) {
        String id = call.getString("id", "");
        if (id != null && id.matches("[a-z0-9]+")) MusicLib.remove(getContext(), id);
        JSObject r = new JSObject();
        r.put("items", MusicLib.list(getContext()));
        call.resolve(r);
    }

    /** manda a musica escolhida ao servico (por descritor de arquivo) */
    @PluginMethod
    public void musicLoad(final PluginCall call) {
        final String id = call.getString("id", "");
        bg(call, new Job() {
            public void run() throws Throwable {
                if (id == null || !id.matches("[a-z0-9]+")) throw new IllegalArgumentException("id invalido");
                if (!InjectorCtl.bound()) throw new IllegalStateException("Ligue o app-alvo primeiro.");
                File f = MusicLib.pcm(getContext(), id);
                if (!f.exists()) throw new IllegalStateException("Musica nao encontrada.");
                ParcelFileDescriptor pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                Parcel d = Parcel.obtain();
                pfd.writeToParcel(d, 0);
                pfd.close();
                String r = InjectorCtl.tx(InjectorUserService.T_MUSIC, d);
                if (r == null || !r.startsWith("OK")) throw new IllegalStateException(String.valueOf(r));
                JSObject o = new JSObject();
                o.put("ms", Integer.parseInt(r.substring(3).trim()));
                call.resolve(o);
            }
        });
    }

    // ---- mixer por app (UID)

    @PluginMethod
    public void mixerList(final PluginCall call) {
        bg(call, new Job() {
            public void run() throws Throwable {
                if (!InjectorCtl.bound()) throw new IllegalStateException("Ligue o app-alvo primeiro.");
                JSONArray a = new JSONArray(InjectorCtl.cmd("{\"c\":\"mixerList\"}"));
                JSArray out = new JSArray();
                android.content.pm.PackageManager pm = getContext().getPackageManager();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    String name = "UID " + o.getInt("uid");
                    try {
                        String[] pk = pm.getPackagesForUid(o.getInt("uid"));
                        if (pk != null && pk.length > 0) name = pm.getApplicationLabel(pm.getApplicationInfo(pk[0], 0)).toString();
                    } catch (Throwable t) { /* ignora */ }
                    o.put("name", name);
                    out.put(o);
                }
                JSObject r = new JSObject();
                r.put("items", out);
                call.resolve(r);
            }
        });
    }

    // ---- janela flutuante

    @PluginMethod
    public void floatSet(PluginCall call) {
        boolean on = call.getBoolean("on", false);
        Boolean can = true;
        if (on && android.os.Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(getContext())) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getContext().getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
            } catch (Throwable t) { /* ignora */ }
            can = false;
        }
        if (can) CxFloatService.set(getContext(), on);
        JSObject r = new JSObject();
        r.put("ok", can);
        r.put("on", can && on);
        call.resolve(r);
    }
}
