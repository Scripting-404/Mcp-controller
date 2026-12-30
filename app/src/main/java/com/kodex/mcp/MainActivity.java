package com.kodex.mcp;
import android.app.Activity;
import android.content.*;
import android.graphics.Color;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.Collections;

public class MainActivity extends Activity {
    private TextView info;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        SharedPreferences p = getSharedPreferences("kodex", MODE_PRIVATE);
        if (!p.contains("token")) {
            byte[] r = new byte[24];
            new SecureRandom().nextBytes(r);
            p.edit().putString("token", android.util.Base64.encodeToString(r, 11)).apply();
        }
        requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 96, 48, 48);
        info = text("", 14, "#A8A0A5");
        info.setTextIsSelectable(true);
        root.addView(text("KODEX MCP", 28, "#F04478"));
        Switch lan = new Switch(this);
        lan.setText("Allow Wi-Fi access");
        lan.setTextColor(Color.WHITE);
        lan.setChecked(p.getBoolean("lan", false));
        lan.setOnCheckedChangeListener((v, on) -> {
            p.edit().putBoolean("lan", on).apply();
            if (ControlService.instance != null) ControlService.instance.stopServer();
            refresh();
        });
        root.addView(lan);
        EditText url = new EditText(this);
        url.setHint("Worker URL (empty = local mode)");
        url.setSingleLine(true);
        url.setTextColor(Color.WHITE);
        url.setHintTextColor(Color.GRAY);
        url.setText(p.getString("url", "https://kodex-mcp.kafanalovable.workers.dev"));
        url.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            public void onTextChanged(CharSequence c, int a, int b, int d) { }
            public void afterTextChanged(android.text.Editable e) {
                p.edit().putString("url", e.toString().trim()).apply();
                if (ControlService.instance != null) ControlService.instance.stopServer();
                refresh();
            }
        });
        root.addView(url);
        button(root, "1. Enable Accessibility", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        button(root, "2. Start Server", () -> {
            if (ControlService.instance == null) toast("Enable Accessibility first");
            else toast(ControlService.instance.startServer());
            refresh();
        });
        button(root, "Stop Server", () -> {
            if (ControlService.instance != null) ControlService.instance.stopServer();
            refresh();
        });
        button(root, "Copy Token", () -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("token", p.getString("token", "")));
            toast("Token copied");
        });
        button(root, "Paste Token", () -> {
            ClipData d = getSystemService(ClipboardManager.class).getPrimaryClip();
            String t = d == null ? "" : String.valueOf(d.getItemAt(0).getText()).trim();
            if (!t.matches("[A-Za-z0-9_-]{32,}")) { toast("No valid token in clipboard"); return; }
            p.edit().putString("token", t).apply();
            if (ControlService.instance != null) ControlService.instance.stopServer();
            refresh();
        });
        root.addView(info);
        ScrollView s = new ScrollView(this);
        s.setBackgroundColor(Color.parseColor("#080808"));
        s.addView(root);
        setContentView(s);
    }

    private final android.os.Handler ui = new android.os.Handler(); private final Runnable tick = new Runnable() { public void run() { refresh(); ui.postDelayed(this, 1000); } }; @Override protected void onResume() { super.onResume(); tick.run(); } @Override protected void onPause() { ui.removeCallbacks(tick); super.onPause(); }

    private void refresh() {
        SharedPreferences p = getSharedPreferences("kodex", MODE_PRIVATE);
        String host = "127.0.0.1";
        if (p.getBoolean("lan", false)) {
            try {
                for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                    if (n.getName().startsWith("wlan"))
                        for (InetAddress a : Collections.list(n.getInetAddresses()))
                            if (a instanceof Inet4Address) host = a.getHostAddress();
            } catch (SocketException ignored) { }
        }
        boolean on = ControlService.instance != null && ControlService.instance.running();
        info.setText("\nStatus: " + (on ? "RUNNING" : "STOPPED") + "\n" + (p.getString("url", "https://kodex-mcp.kafanalovable.workers.dev").isEmpty() ? "URL: http://" + host + ":8765/mcp" : "Mode: Cloudflare relay") + "\nToken: " + p.getString("token", "") + (on ? "\nLink: " + McpServer.state : ""));
    }

    private TextView text(String s, int size, String color) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(Color.parseColor(color));
        return t;
    }

    private void button(LinearLayout root, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label); b.setTextColor(Color.WHITE);
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#8F183D")));
        b.setOnClickListener(v -> action.run());
        root.addView(b);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
