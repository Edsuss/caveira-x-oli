package com.caveirax.micbooster;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.webkit.WebView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(AudioRoutePlugin.class);
        registerPlugin(RootManagerPlugin.class);
        registerPlugin(InjectorPlugin.class);
        super.onCreate(savedInstanceState);
        SystemFx.restoreIfEnabled(this);
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31
                && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        if (!need.isEmpty()) {
            ActivityCompat.requestPermissions(this, need.toArray(new String[0]), 77);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        BackgroundService.web = getBridge().getWebView();
        BackgroundService.setFg(true);
    }

    @Override
    public void onPause() {
        super.onPause();
        BackgroundService.setFg(false);
        keepAlive();
    }

    @Override
    public void onStop() {
        super.onStop();
        keepAlive();
    }

    /** com o servico ativo, nao deixa o WebView pausar (o microfone e o processamento continuam) */
    private void keepAlive() {
        if (BackgroundService.inst == null) return;
        WebView w = getBridge().getWebView();
        if (w != null) {
            w.onResume();
            w.resumeTimers();
        }
    }
}
