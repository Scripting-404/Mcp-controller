package com.kodex.mcp;
import android.accessibilityservice.*;
import android.app.*;
import android.content.*;
import android.graphics.*;
import android.os.*;
import android.util.Base64;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.*;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class ControlService extends AccessibilityService {
    static volatile ControlService instance;
    final AtomicLong changes = new AtomicLong();
    private McpServer server;
    private final ExecutorService shots = Executors.newSingleThreadExecutor();
    private final BroadcastReceiver stop = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { stopServer(); }
    };

    @Override protected void onServiceConnected() {
        instance = this;
        IntentFilter f = new IntentFilter("com.kodex.mcp.STOP");
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stop, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(stop, f);
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) { changes.incrementAndGet(); }
    @Override public void onInterrupt() { }
    @Override public void onDestroy() {
        stopServer();
        if (instance != null) unregisterReceiver(stop);
        instance = null;
        super.onDestroy();
    }

    synchronized boolean running() { return server != null; }

    synchronized String startServer() {
        if (server != null) return "Already running";
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!nm.areNotificationsEnabled()) return "Allow notifications first";
        SharedPreferences p = getSharedPreferences("kodex", MODE_PRIVATE);
        try {
            server = new McpServer(this, p.getString("token", ""), p.getBoolean("lan", false));
        } catch (Exception e) { return "Failed: " + e.getMessage(); }
        nm.createNotificationChannel(new NotificationChannel("mcp", "MCP Server", NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi = PendingIntent.getBroadcast(this, 0, new Intent("com.kodex.mcp.STOP").setPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE);
        nm.notify(1, new Notification.Builder(this, "mcp").setSmallIcon(R.drawable.icon)
                .setContentTitle("KODEX MCP is active").setContentText("AI can see and control this device")
                .setOngoing(true).addAction(new Notification.Action.Builder(null, "STOP", pi).build()).build());
        return "Server started";
    }

    synchronized void stopServer() {
        if (server != null) server.close();
        server = null;
        getSystemService(NotificationManager.class).cancel(1);
    }

    float scale() {
        Rect r = getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
        return Math.max(1f, Math.min(r.width(), r.height()) / 720f);
    }

    String screenshot() throws Exception {
        CompletableFuture<String> out = new CompletableFuture<>();
        takeScreenshot(Display.DEFAULT_DISPLAY, shots, new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult r) {
                Bitmap hw = Bitmap.wrapHardwareBuffer(r.getHardwareBuffer(), r.getColorSpace());
                Bitmap soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                r.getHardwareBuffer().close();
                float s = scale();
                Bitmap small = Bitmap.createScaledBitmap(soft, Math.round(soft.getWidth() / s), Math.round(soft.getHeight() / s), true);
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG, 70, b);
                out.complete(Base64.encodeToString(b.toByteArray(), Base64.NO_WRAP));
            }
            @Override public void onFailure(int code) {
                out.completeExceptionally(new Exception("Screenshot failed, code " + code + " (retry after 1s)"));
            }
        });
        return out.get(10, TimeUnit.SECONDS);
    }

    boolean gesture(float x1, float y1, float x2, float y2, long ms) throws Exception {
        float s = scale();
        Path path = new Path();
        path.moveTo(x1 * s, y1 * s);
        path.lineTo(x2 * s, y2 * s);
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(1, Math.min(ms, 10000)))).build();
        if (!dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { done.complete(true); }
            @Override public void onCancelled(GestureDescription d) { done.complete(false); }
        }, new Handler(Looper.getMainLooper()))) return false;
        return done.get(15, TimeUnit.SECONDS);
    }

    String uiTree() {
        StringBuilder b = new StringBuilder();
        walk(getRootInActiveWindow(), b, scale());
        return b.length() == 0 ? "No readable elements; use screenshot" : b.toString();
    }

    private void walk(AccessibilityNodeInfo n, StringBuilder b, float s) {
        if (n == null || b.length() > 20000) return;
        CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
        if (n.isVisibleToUser() && (t != null || n.isClickable() || n.isEditable())) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            b.append(n.isPassword() ? "[password]" : t == null ? "" : t)
             .append(" @(").append((int) (r.centerX() / s)).append(',').append((int) (r.centerY() / s)).append(')')
             .append(n.isClickable() ? " clickable" : "").append(n.isEditable() ? " editable" : "").append('\n');
        }
        for (int i = 0; i < n.getChildCount(); i++) walk(n.getChild(i), b, s);
    }

    boolean type(String text) {
        AccessibilityNodeInfo f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null || f.isPassword()) return false;
        Bundle a = new Bundle();
        a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, a);
    }
}
