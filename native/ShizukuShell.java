package com.caveirax.micbooster;

import android.content.pm.PackageManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import rikka.shizuku.Shizuku;

/**
 * Executa comandos de shell com a identidade do Shizuku (ADB shell, uid 2000, ou root se o
 * Shizuku foi iniciado como root). So e chamado por acoes fixas do app, nunca com texto vindo da tela.
 */
final class ShizukuShell {

    static final class Res {
        int code = -1;
        String out = "";
        boolean ok() { return code == 0; }
    }

    private static Method newProcess;

    static boolean ready() {
        try {
            return Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static Res run(String cmd) {
        return run(cmd, 15000);
    }

    static Res run(String cmd, long timeoutMs) {
        final Res r = new Res();
        try {
            if (newProcess == null) {
                // a partir do Shizuku API 13 o newProcess e privado; o acesso por reflexao continua funcionando
                newProcess = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
                newProcess.setAccessible(true);
            }
            final Process p = (Process) newProcess.invoke(null, new Object[]{new String[]{"sh", "-c", cmd + " 2>&1"}, null, null});
            final StringBuilder sb = new StringBuilder();
            Thread rd = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (BufferedReader b = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String l;
                        while ((l = b.readLine()) != null) {
                            if (sb.length() < 200000) sb.append(l).append('\n');
                        }
                    } catch (Exception e) {
                        // ignora
                    }
                }
            });
            rd.start();
            rd.join(timeoutMs);
            if (rd.isAlive()) {
                p.destroy();
                r.code = -2;
                r.out = "tempo esgotado";
                return r;
            }
            r.code = p.waitFor();
            r.out = sb.toString().trim();
        } catch (Throwable t) {
            r.code = -1;
            r.out = String.valueOf(t.getMessage());
        }
        return r;
    }
}
