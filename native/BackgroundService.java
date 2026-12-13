package com.caveirax.micbooster;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.TextView;

/**
 * Servico em primeiro plano (tipo microfone) que mantem o processo vivo com a tela apagada
 * ou o app minimizado, e mostra a bolinha flutuante enquanto o app estiver fora da tela.
 * Toque curto: pausa/retoma a voz. Toque longo: encerra tudo. Arrastar: move a bolinha.
 */
public class BackgroundService extends Service {

    static volatile BackgroundService inst;
    static volatile WebView web;
    static volatile boolean appFg = true;
    static volatile boolean on = true;
    static volatile String accent = "#a855f7";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private WindowManager wm;
    private TextView bubble;
    private WindowManager.LayoutParams lp;
    private PowerManager.WakeLock wake;
    private float downX, downY;
    private int startX, startY;
    private boolean moved, longed;

    private final Runnable longRun = new Runnable() {
        @Override
        public void run() {
            if (!moved) {
                longed = true;
                js("window.__bubbleStop&&window.__bubbleStop()");
            }
        }
    };

    // ---------- chamadas estaticas (podem vir de qualquer thread) ----------

    static void js(final String code) {
        final WebView w = web;
        if (w == null) return;
        w.post(new Runnable() {
            @Override
            public void run() {
                w.evaluateJavascript(code, null);
            }
        });
    }

    static void setFg(boolean fg) {
        appFg = fg;
        poke();
    }

    static void setAccent(String a) {
        if (a != null && a.matches("#[0-9a-fA-F]{6}")) {
            accent = a;
            poke();
        }
    }

    private static int safeColor(String c) {
        try {
            return Color.parseColor(c);
        } catch (Exception e) {
            return Color.parseColor("#a855f7");
        }
    }

    static void setOn(boolean o) {
        on = o;
        poke();
    }

    static void poke() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                BackgroundService s = inst;
                if (s != null) s.refresh();
            }
        });
    }

    // ---------- ciclo de vida ----------

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        inst = this;
        on = true;
        startFg();
        try {
            if (wake == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "caveirax:bg");
                wake.acquire();
            }
        } catch (Exception e) {
            // ignora
        }
        refresh();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        hideBubble();
        try {
            if (wake != null && wake.isHeld()) wake.release();
        } catch (Exception e) {
            // ignora
        }
        wake = null;
        inst = null;
        stopForeground(true);
        super.onDestroy();
    }

    private void startFg() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("cx_bg", "Caveira X em segundo plano", NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int pf = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, pf);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "cx_bg")
                : new Notification.Builder(this);
        b.setContentTitle("Caveira X ativo");
        b.setContentText("Processando o microfone. Toque para abrir o app.");
        b.setSmallIcon(android.R.drawable.ic_btn_speak_now);
        b.setContentIntent(pi);
        b.setOngoing(true);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, n, 128); // FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            startForeground(1, n);
        }
    }

    // ---------- bolinha ----------

    private void refresh() {
        if (!appFg) showBubble();
        else hideBubble();
        paint();
    }

    private void paint() {
        if (bubble == null) return;
        float d = getResources().getDisplayMetrics().density;
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(Color.parseColor(on ? "#16a34a" : "#6b7280"));
        g.setStroke((int) (3 * d), safeColor(accent));
        bubble.setBackground(g);
        bubble.setText(on ? "🎙" : "🔇");
    }

    private void showBubble() {
        if (bubble != null) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return;
        try {
            wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            float d = getResources().getDisplayMetrics().density;
            int sz = (int) (58 * d);
            bubble = new TextView(this);
            bubble.setGravity(Gravity.CENTER);
            bubble.setTextSize(24);
            bubble.setTextColor(Color.WHITE);
            int type = Build.VERSION.SDK_INT >= 26
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            lp = new WindowManager.LayoutParams(sz, sz, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = (int) (12 * d);
            lp.y = (int) (180 * d);
            bubble.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX();
                            downY = e.getRawY();
                            startX = lp.x;
                            startY = lp.y;
                            moved = false;
                            longed = false;
                            MAIN.postDelayed(longRun, 700);
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float mx = e.getRawX() - downX, my = e.getRawY() - downY;
                            if (Math.abs(mx) > 12 || Math.abs(my) > 12) {
                                moved = true;
                                MAIN.removeCallbacks(longRun);
                            }
                            if (moved) {
                                lp.x = startX + (int) mx;
                                lp.y = startY + (int) my;
                                try {
                                    wm.updateViewLayout(bubble, lp);
                                } catch (Exception ex) {
                                    // ignora
                                }
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            MAIN.removeCallbacks(longRun);
                            if (!moved && !longed) js("window.__bubbleToggle&&window.__bubbleToggle()");
                            return true;
                        case MotionEvent.ACTION_CANCEL:
                            MAIN.removeCallbacks(longRun);
                            return true;
                        default:
                            return false;
                    }
                }
            });
            wm.addView(bubble, lp);
        } catch (Exception e) {
            bubble = null;
        }
    }

    private void hideBubble() {
        MAIN.removeCallbacks(longRun);
        if (bubble != null && wm != null) {
            try {
                wm.removeView(bubble);
            } catch (Exception e) {
                // ignora
            }
        }
        bubble = null;
    }
}
