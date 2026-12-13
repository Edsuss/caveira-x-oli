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
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * Bolha flutuante do equalizador do sistema.
 * Toque: liga/desliga os efeitos de audio do sistema. Segure: abre o Caveira X. Arraste: move.
 * O servico tambem mantem o processo vivo enquanto os efeitos estiverem ligados.
 */
public class EqBubbleService extends Service {

    static volatile EqBubbleService inst;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private WindowManager wm;
    private TextView bubble;
    private WindowManager.LayoutParams lp;
    private float downX, downY;
    private int startX, startY;
    private boolean moved, longed;

    private final Runnable longRun = new Runnable() {
        @Override
        public void run() {
            if (!moved) {
                longed = true;
                Intent i = new Intent(EqBubbleService.this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                try { startActivity(i); } catch (Exception e) { /* ignora */ }
            }
        }
    };

    /** liga, atualiza ou desliga o servico conforme o estado dos efeitos e da bolha */
    static void sync(final Context c) {
        final Context a = c.getApplicationContext();
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                boolean want = SystemFx.isOn() || SystemFx.bubbleWanted(a);
                EqBubbleService s = inst;
                if (!want) {
                    if (s != null) a.stopService(new Intent(a, EqBubbleService.class));
                    return;
                }
                if (s != null) {
                    s.refresh();
                    return;
                }
                try {
                    Intent i = new Intent(a, EqBubbleService.class);
                    if (Build.VERSION.SDK_INT >= 26) a.startForegroundService(i);
                    else a.startService(i);
                } catch (Throwable t) {
                    // sem permissao para iniciar em segundo plano: tenta de novo quando o app abrir
                }
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        inst = this;
        startFg();
        refresh();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        hideBubble();
        inst = null;
        stopForeground(true);
        super.onDestroy();
    }

    private void startFg() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("cx_eq", "Equalizador do sistema", NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int pf = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, pf);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "cx_eq") : new Notification.Builder(this);
        b.setContentTitle("Caveira X · Equalizador do sistema");
        b.setContentText(SystemFx.isOn() ? "Efeitos de áudio do sistema ligados." : "Bolha do equalizador ativa.");
        b.setSmallIcon(android.R.drawable.ic_lock_silent_mode_off);
        b.setContentIntent(pi);
        b.setOngoing(true);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(2, n, 0x40000000); // FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else startForeground(2, n);
    }

    void refresh() {
        if (!SystemFx.isOn() && !SystemFx.bubbleWanted(this)) {
            stopSelf();
            return;
        }
        if (SystemFx.bubbleWanted(this)) showBubble();
        else hideBubble();
        paint();
    }

    private void paint() {
        if (bubble == null) return;
        float d = getResources().getDisplayMetrics().density;
        boolean on = SystemFx.isOn();
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(Color.parseColor(on ? "#16a34a" : "#6b7280"));
        int stroke;
        try { stroke = Color.parseColor(BackgroundService.accent); } catch (Exception e) { stroke = Color.parseColor("#a855f7"); }
        g.setStroke((int) (3 * d), stroke);
        bubble.setBackground(g);
        bubble.setText(on ? "EQ" : "EQ\u00d7");
    }

    private void showBubble() {
        if (bubble != null) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return;
        try {
            wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            float d = getResources().getDisplayMetrics().density;
            int sz = (int) (54 * d);
            bubble = new TextView(this);
            bubble.setGravity(Gravity.CENTER);
            bubble.setTextSize(14);
            bubble.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            bubble.setTextColor(Color.WHITE);
            int type = Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE;
            lp = new WindowManager.LayoutParams(sz, sz, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = (int) (12 * d);
            lp.y = (int) (260 * d);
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
                                try { wm.updateViewLayout(bubble, lp); } catch (Exception ex) { /* ignora */ }
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            MAIN.removeCallbacks(longRun);
                            if (!moved && !longed) {
                                final Context c = EqBubbleService.this;
                                new Thread(new Runnable() {
                                    @Override
                                    public void run() {
                                        SystemFx.toggle(c);
                                    }
                                }).start();
                            }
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
            try { wm.removeView(bubble); } catch (Exception e) { /* ignora */ }
        }
        bubble = null;
    }
}
