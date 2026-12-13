package com.caveirax.micbooster;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/** Controle unico do servico do Shizuku, usado pelo plugin (app) e pela janela flutuante. */
final class InjectorCtl {
    static final String[][] APPS = {
            {"HAGO", "com.yy.hiyo"},
            {"VEEKA", "sg.partying.android.lite"},
            {"BIGO LIVE", "sg.bigo.live"},
            {"DISCORD", "com.discord"}
    };

    private static volatile IBinder svc;
    private static ServiceConnection conn;
    /** configuracao (JSON) de cada app; a interface e a janela flutuante editam aqui */
    static final Map<String, String> cfg = new LinkedHashMap<>();
    static volatile String sel = "com.yy.hiyo";
    static volatile int rev = 0;
    static volatile Context app;

    private InjectorCtl() {}

    static boolean allowed(String pkg) {
        for (String[] p : APPS) if (p[1].equals(pkg)) return true;
        return false;
    }

    static int uidOf(String pkg) {
        try {
            return app.getPackageManager().getApplicationInfo(pkg, 0).uid;
        } catch (Exception e) {
            return -1;
        }
    }

    static boolean bound() {
        return svc != null && svc.pingBinder();
    }

    private static Shizuku.UserServiceArgs userArgs() {
        return new Shizuku.UserServiceArgs(new ComponentName(app.getPackageName(), InjectorUserService.class.getName()))
                .processNameSuffix("injector").debuggable(false).daemon(false).version(3);
    }

    /** solta qualquer conexao antiga/travada e mata o processo remoto, para a proxima tentativa nascer limpa */
    private static void cleanup() {
        try {
            if (conn != null) Shizuku.unbindUserService(userArgs(), conn, true);
        } catch (Throwable t) { /* ignora */ }
        conn = null;
        svc = null;
    }

    private static IBinder bindOnce(long waitMs) throws Exception {
        final CountDownLatch l = new CountDownLatch(1);
        final IBinder[] out = new IBinder[1];
        conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName n, IBinder b) {
                out[0] = b;
                l.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName n) {
                svc = null;
            }
        };
        Shizuku.bindUserService(userArgs(), conn);
        if (!l.await(waitMs, TimeUnit.MILLISECONDS)) return null;
        return out[0];
    }

    static synchronized IBinder ensure() throws Exception {
        if (bound()) return svc;
        if (!ShizukuShell.ready()) throw new IllegalStateException("Shizuku nao esta rodando ou o Caveira X nao foi autorizado (aba ROOT MANAGER).");
        try {
            if (Shizuku.isPreV11() || Shizuku.getVersion() < 11)
                throw new IllegalStateException("Shizuku muito antigo (v" + Shizuku.getVersion() + "). Atualize o app Shizuku.");
        } catch (IllegalStateException e) {
            throw e;
        } catch (Throwable t) { /* segue */ }
        cleanup();
        // 1a tentativa: o primeiro start do processo remoto (app_process + dex) pode demorar em aparelhos lentos
        IBinder b = bindOnce(25000);
        if (b == null) {
            // 2a tentativa: derruba o que ficou pendurado e tenta de novo
            cleanup();
            try { Thread.sleep(600); } catch (InterruptedException e) { /* ignora */ }
            b = bindOnce(25000);
        }
        if (b == null) {
            cleanup();
            throw new IllegalStateException("O Shizuku nao iniciou o servico do injetor (tempo esgotado). "
                    + "Abra o app Shizuku e confirme que mostra 'Shizuku esta em execucao'; se estiver por ADB sem fio, "
                    + "reinicie-o. Depois force o fechamento do Caveira X e tente de novo.");
        }
        svc = b;
        return svc;
    }

    static String tx(int code, Parcel d) throws Exception {
        IBinder b = ensure();
        Parcel r = Parcel.obtain();
        try {
            b.transact(code, d, r, 0);
            r.readException();
            return r.readString();
        } finally {
            r.recycle();
            d.recycle();
        }
    }

    private static String cfgOf(String pkg) {
        String c = cfg.get(pkg);
        return c == null ? "{}" : c;
    }

    static String enable(String pkg, boolean a11y) throws Exception {
        int uid = uidOf(pkg);
        if (!allowed(pkg) || uid < 0) throw new IllegalStateException("App nao permitido ou nao instalado.");
        Parcel p = Parcel.obtain();
        p.writeInt(uid);
        p.writeInt(a11y ? 1 : 0);
        p.writeString(cfgOf(pkg));
        String r = tx(InjectorUserService.T_ENABLE, p);
        if (r == null || !r.startsWith("INICIADO")) throw new IllegalStateException(String.valueOf(r));
        return r;
    }

    static void disable(String pkg) throws Exception {
        int uid = uidOf(pkg);
        if (!allowed(pkg) || uid < 0 || !bound()) return;
        Parcel p = Parcel.obtain();
        p.writeInt(uid);
        tx(InjectorUserService.T_DISABLE, p);
    }

    static void stopAll() {
        try { if (bound()) tx(InjectorUserService.T_STOP, Parcel.obtain()); } catch (Throwable t) { /* ignora */ }
    }

    static void pushParams(String pkg) throws Exception {
        int uid = uidOf(pkg);
        if (!allowed(pkg) || uid < 0 || !bound()) return;
        Parcel p = Parcel.obtain();
        p.writeInt(uid);
        p.writeString(cfgOf(pkg));
        tx(InjectorUserService.T_PARAMS, p);
    }

    static String cmd(String json) throws Exception {
        Parcel p = Parcel.obtain();
        p.writeString(json);
        return tx(InjectorUserService.T_CMD, p);
    }

    static String status() throws Exception {
        return tx(InjectorUserService.T_STATUS, Parcel.obtain());
    }

    /** altera so alguns campos do JSON de um app (usado pela janela flutuante) */
    static synchronized void patch(String pkg, String key, Object val) {
        try {
            JSONObject o = new JSONObject(cfgOf(pkg));
            o.put(key, val);
            cfg.put(pkg, o.toString());
            rev++;
        } catch (Throwable t) { /* ignora */ }
    }

    static synchronized void setCfg(String pkg, String json) {
        cfg.put(pkg, json);
    }

    static boolean isActive(String pkg) {
        try {
            if (!bound()) return false;
            JSONObject o = new JSONObject(status());
            int uid = uidOf(pkg);
            for (int i = 0; i < o.getJSONArray("active").length(); i++) if (o.getJSONArray("active").getInt(i) == uid) return true;
        } catch (Throwable t) { /* ignora */ }
        return false;
    }
}
