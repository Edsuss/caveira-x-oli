package com.caveirax.micbooster;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

/** Janela flutuante: iniciar, parar, mutar, mixer por app e EQ/pitch do app-alvo selecionado. */
public class CxFloatService extends Service {
    static volatile CxFloatService inst;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService io = java.util.concurrent.Executors.newSingleThreadExecutor();

    private WindowManager wm;
    private LinearLayout root, body;
    private WindowManager.LayoutParams lp;
    private TextView title;
    private boolean muted, expanded;
    private int tab; // 0 mixer, 1 eq/pitch
    private float dx, dy;
    private int sx, sy;

    static void set(Context c, boolean on) {
        Context a = c.getApplicationContext();
        if (!on) { a.stopService(new Intent(a, CxFloatService.class)); return; }
        try {
            Intent i = new Intent(a, CxFloatService.class);
            if (Build.VERSION.SDK_INT >= 26) a.startForegroundService(i); else a.startService(i);
        } catch (Throwable t) { /* ignora */ }
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        inst = this;
        if (InjectorCtl.app == null) InjectorCtl.app = getApplicationContext();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel("cx_float", "Janela flutuante", NotificationManager.IMPORTANCE_LOW));
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "cx_float") : new Notification.Builder(this);
        b.setContentTitle("Caveira X · Janela flutuante").setContentText("Controle do app-alvo").setSmallIcon(android.R.drawable.ic_lock_silent_mode_off).setOngoing(true);
        if (Build.VERSION.SDK_INT >= 34) startForeground(3, b.build(), 0x40000000); else startForeground(3, b.build());
        show();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try { if (root != null) wm.removeView(root); } catch (Throwable t) { /* ignora */ }
        root = null;
        inst = null;
        stopForeground(true);
        super.onDestroy();
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private Button btn(String t, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(t);
        b.setTextSize(11);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setPadding(dp(6), 0, dp(6), 0);
        b.setMinWidth(0); b.setMinimumWidth(0); b.setMinHeight(0); b.setMinimumHeight(dp(34));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(8));
        g.setColor(Color.parseColor("#6d28d9"));
        b.setBackground(g);
        b.setOnClickListener(l);
        return b;
    }

    private String pkg() { return InjectorCtl.sel; }

    private void toast(final String s) {
        MAIN.post(new Runnable() { public void run() { if (title != null) title.setText(s); } });
    }

    private void show() {
        if (root != null) return;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(8), dp(6), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(Color.parseColor("#E61a1030"));
        bg.setStroke(dp(2), Color.parseColor("#a855f7"));
        root.setBackground(bg);
        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(12);
        title.setText("CAVEIRA X ⠿ (arraste)");
        root.addView(title);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(btn("▶ Iniciar", new View.OnClickListener() { public void onClick(View v) {
            io.execute(new Runnable() { public void run() { try { InjectorCtl.enable(pkg(), true); toast("Ligado"); } catch (Throwable t) { toast("Erro: " + t.getMessage()); } } }); } }));
        row.addView(btn("■ Parar", new View.OnClickListener() { public void onClick(View v) {
            io.execute(new Runnable() { public void run() { try { InjectorCtl.disable(pkg()); toast("Parado"); } catch (Throwable t) { toast("Erro"); } } }); } }));
        final Button mu = btn("🔇 Mutar", null);
        mu.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            muted = !muted;
            mu.setText(muted ? "🔊 Voltar" : "🔇 Mutar");
            io.execute(new Runnable() { public void run() { try {
                InjectorCtl.cmd(new JSONObject().put("c", "mute").put("uid", InjectorCtl.uidOf(pkg())).put("on", muted).toString()); } catch (Throwable t) { toast("Erro: " + t.getMessage()); } } }); } });
        row.addView(mu);
        root.addView(row);
        LinearLayout row2 = new LinearLayout(this);
        row2.addView(btn("Mixer", new View.OnClickListener() { public void onClick(View v) { tab = 0; expanded = true; fill(); } }));
        row2.addView(btn("EQ/Pitch", new View.OnClickListener() { public void onClick(View v) { tab = 1; expanded = true; fill(); } }));
        row2.addView(btn("Abrir", new View.OnClickListener() { public void onClick(View v) {
            Intent i = new Intent(CxFloatService.this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            try { startActivity(i); } catch (Throwable t) { /* ignora */ } } }));
        row2.addView(btn("✕", new View.OnClickListener() { public void onClick(View v) { stopSelf(); } }));
        root.addView(row2);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        root.addView(body);
        int type = Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE;
        lp = new WindowManager.LayoutParams(dp(260), WindowManager.LayoutParams.WRAP_CONTENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = dp(10); lp.y = dp(120);
        title.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) { dx = e.getRawX(); dy = e.getRawY(); sx = lp.x; sy = lp.y; }
                else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    lp.x = sx + (int) (e.getRawX() - dx); lp.y = sy + (int) (e.getRawY() - dy);
                    try { wm.updateViewLayout(root, lp); } catch (Throwable t) { /* ignora */ }
                }
                return true;
            }
        });
        try { wm.addView(root, lp); } catch (Throwable t) { stopSelf(); }
    }

    private SeekBar bar(int max, int val, SeekBar.OnSeekBarChangeListener l) {
        SeekBar s = new SeekBar(this);
        s.setMax(max); s.setProgress(val);
        s.setOnSeekBarChangeListener(l);
        return s;
    }

    private TextView lab(String t) {
        TextView x = new TextView(this);
        x.setText(t); x.setTextColor(Color.parseColor("#d8b4fe")); x.setTextSize(11);
        return x;
    }

    private void fill() {
        body.removeAllViews();
        if (!expanded) return;
        if (tab == 0) {
            body.addView(lab("Carregando apps tocando..."));
            io.execute(new Runnable() { public void run() {
                try {
                    final JSONArray a = new JSONArray(InjectorCtl.cmd("{\"c\":\"mixerList\"}"));
                    MAIN.post(new Runnable() { public void run() {
                        body.removeAllViews();
                        if (a.length() == 0) body.addView(lab("Nenhum app tocando agora."));
                        for (int i = 0; i < a.length(); i++) {
                            final JSONObject o = a.optJSONObject(i);
                            String name = "UID " + o.optInt("uid");
                            try { String[] pk = getPackageManager().getPackagesForUid(o.optInt("uid")); if (pk != null) name = getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pk[0], 0)).toString(); } catch (Throwable t) { /* ignora */ }
                            body.addView(lab(name + (o.optBoolean("ctl") ? "" : " (sem controle)")));
                            body.addView(bar(100, o.optInt("vol", 100), new SeekBar.OnSeekBarChangeListener() {
                                public void onProgressChanged(SeekBar s, final int p, boolean u) { if (!u) return;
                                    io.execute(new Runnable() { public void run() { try { InjectorCtl.cmd(new JSONObject().put("c", "mixerSet").put("uid", o.optInt("uid")).put("vol", p / 100.0).toString()); } catch (Throwable t) { /* ignora */ } } }); }
                                public void onStartTrackingTouch(SeekBar s) {}
                                public void onStopTrackingTouch(SeekBar s) {}
                            }));
                        }
                    } });
                } catch (Throwable t) { toast("Ligue o app-alvo primeiro"); }
            } });
        } else {
            String[] n = {"60", "170", "310", "600", "1k", "3k", "6k", "12k"};
            JSONArray eq = null;
            try { eq = new JSONObject(InjectorCtl.cfg.containsKey(pkg()) ? InjectorCtl.cfg.get(pkg()) : "{}").optJSONArray("eq"); } catch (Throwable t) { /* ignora */ }
            final double[] cur = new double[8];
            for (int i = 0; i < 8; i++) cur[i] = eq == null ? 0 : eq.optDouble(i, 0);
            for (int i = 0; i < 8; i++) {
                final int k = i;
                body.addView(lab(n[i] + " Hz  (-12 a +12 dB)"));
                body.addView(bar(24, (int) Math.round(cur[i]) + 12, new SeekBar.OnSeekBarChangeListener() {
                    public void onProgressChanged(SeekBar s, int p, boolean u) { if (!u) return; cur[k] = p - 12; pushEq(cur); }
                    public void onStartTrackingTouch(SeekBar s) {}
                    public void onStopTrackingTouch(SeekBar s) {}
                }));
            }
            double pit = 0;
            try { pit = new JSONObject(InjectorCtl.cfg.containsKey(pkg()) ? InjectorCtl.cfg.get(pkg()) : "{}").optDouble("pitch", 0); } catch (Throwable t) { /* ignora */ }
            body.addView(lab("Pitch da voz (-12 a +12 semitons)"));
            body.addView(bar(24, (int) Math.round(pit) + 12, new SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(SeekBar s, int p, boolean u) { if (!u) return; InjectorCtl.patch(pkg(), "pitch", p - 12); push(); }
                public void onStartTrackingTouch(SeekBar s) {}
                public void onStopTrackingTouch(SeekBar s) {}
            }));
        }
    }

    private void pushEq(double[] v) {
        try {
            JSONArray a = new JSONArray();
            for (double d : v) a.put(d);
            InjectorCtl.patch(pkg(), "eq", a);
            InjectorCtl.patch(pkg(), "eqOn", true);
        } catch (Throwable t) { /* ignora */ }
        push();
    }

    private void push() {
        io.execute(new Runnable() { public void run() { try { InjectorCtl.pushParams(pkg()); } catch (Throwable t) { /* ignora */ } } });
    }
}
