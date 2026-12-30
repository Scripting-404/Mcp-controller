package com.kodex.mcp;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.*;
import org.json.*;

class McpServer {
    static volatile String state = "";
    private final ControlService svc;
    private final String token;
    private ServerSocket socket;
    private okhttp3.OkHttpClient client;
    private volatile okhttp3.WebSocket ws;
    private volatile boolean closed;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    McpServer(ControlService svc, String token, boolean lan) throws IOException {
        this.svc = svc;
        this.token = token;
        String url = svc.getSharedPreferences("kodex", 0).getString("url", "https://kodex-mcp.kafanalovable.workers.dev").trim();
        if (!url.isEmpty()) {
            if (!url.startsWith("https://")) throw new IOException("Worker URL must start with https://");
            client = new okhttp3.OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build();
            connect(url.replaceAll("/+$", "") + "/device");
            return;
        }
        socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(lan ? "0.0.0.0" : "127.0.0.1", 8765));
        new Thread(() -> {
            while (!socket.isClosed()) {
                try { Socket c = socket.accept(); pool.execute(() -> handle(c)); }
                catch (Exception ignored) { }
            }
        }).start();
    }

    void close() {
        closed = true;
        if (ws != null) ws.cancel();
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        pool.shutdownNow();
    }

    private synchronized void connect(String url) {
        if (closed) return;
        state = "Connecting";
        okhttp3.Request r = new okhttp3.Request.Builder().url(url).header("Authorization", "Bearer " + token).build();
        ws = client.newWebSocket(r, new okhttp3.WebSocketListener() {
            @Override public void onOpen(okhttp3.WebSocket w, okhttp3.Response res) { state = "Connected"; }
            @Override public void onMessage(okhttp3.WebSocket w, String text) {
                if (closed) return;
                pool.execute(() -> {
                    try {
                        JSONObject in = new JSONObject(text);
                        String res = process(in.getJSONObject("msg"));
                        if (!closed) w.send(new JSONObject().put("rid", in.getString("rid")).put("res", res).toString());
                    } catch (Exception ignored) { }
                });
            }
            @Override public void onClosing(okhttp3.WebSocket w, int code, String reason) {
                w.close(1000, null);
                if (code != 1000) retry(url); else state = "Replaced by another device";
            }
            @Override public void onFailure(okhttp3.WebSocket w, Throwable t, okhttp3.Response res) { state = res == null ? "Network error: " + t.getMessage() : "Rejected, HTTP " + res.code(); retry(url); }
        });
    }

    private void retry(String url) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> connect(url), 5000);
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != -1 && c != '\n'; ) {
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) throw new IOException("Header too long");
        }
        return b.toString();
    }

    private void handle(Socket c) {
        try (Socket s = c) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String first = line(in), h, auth = "";
            boolean origin = false;
            int length = 0;
            while (!(h = line(in)).isEmpty()) {
                String low = h.toLowerCase();
                if (low.startsWith("authorization:")) auth = h.substring(14).trim();
                if (low.startsWith("content-length:")) length = Integer.parseInt(h.substring(15).trim());
                if (low.startsWith("origin:")) origin = true;
            }
            if (origin || !MessageDigest.isEqual(auth.getBytes(), ("Bearer " + token).getBytes())) { reply(s, "401 Unauthorized", ""); return; }
            if (!first.startsWith("POST /mcp")) { reply(s, "405 Method Not Allowed", ""); return; }
            if (length <= 0 || length > 1000000) { reply(s, "400 Bad Request", ""); return; }
            byte[] body = new byte[length];
            new DataInputStream(in).readFully(body);
            JSONObject q = new JSONObject(new String(body, StandardCharsets.UTF_8));
            if (!q.has("id")) { reply(s, "202 Accepted", ""); return; }
            reply(s, "200 OK", process(q));
        } catch (Exception ignored) { }
    }

    private String process(JSONObject q) throws JSONException {
            JSONObject res = new JSONObject().put("jsonrpc", "2.0").put("id", q.get("id"));
            String m = q.optString("method");
            JSONObject p = q.optJSONObject("params");
            if (p == null) p = new JSONObject();
            if (m.equals("initialize")) res.put("result", new JSONObject()
                    .put("protocolVersion", p.optString("protocolVersion", "2025-03-26"))
                    .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                    .put("serverInfo", new JSONObject().put("name", "kodex-mcp").put("version", "1.0")));
            else if (m.equals("ping")) res.put("result", new JSONObject());
            else if (m.equals("tools/list")) res.put("result", new JSONObject().put("tools", tools()));
            else if (m.equals("tools/call")) res.put("result", call(p));
            else res.put("error", new JSONObject().put("code", -32601).put("message", "Unknown method"));
            return res.toString();
    }

    private void reply(Socket s, String status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        OutputStream o = s.getOutputStream();
        o.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes());
        o.write(b);
    }

    private JSONObject tool(String name, String desc, String... params) throws JSONException {
        JSONObject props = new JSONObject();
        for (String x : params) {
            String[] kv = x.split(":");
            props.put(kv[0], new JSONObject().put("type", kv[1]));
        }
        return new JSONObject().put("name", name).put("description", desc)
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", props));
    }

    private JSONArray tools() throws JSONException {
        return new JSONArray()
                .put(tool("screenshot", "See the screen. All coordinates use this image's pixels."))
                .put(tool("get_ui", "List visible elements with coordinates"))
                .put(tool("tap", "Tap; set ms=800 for long press", "x:number", "y:number", "ms:integer"))
                .put(tool("swipe", "Swipe or drag", "x1:number", "y1:number", "x2:number", "y2:number", "ms:integer"))
                .put(tool("type_text", "Replace text in the focused field", "text:string"))
                .put(tool("press", "key: back, home, recents, notifications", "key:string"))
                .put(tool("list_apps", "List installed launchable apps"))
                .put(tool("open_app", "Open an app by package name", "package:string"))
                .put(tool("wait_for_change", "Wait until the screen changes, max 10000 ms", "ms:integer"));
    }

    private JSONObject call(JSONObject p) throws JSONException {
        JSONObject a = p.optJSONObject("arguments");
        if (a == null) a = new JSONObject();
        boolean error = false;
        JSONObject c = new JSONObject().put("type", "text");
        try {
            String out = "OK";
            boolean ok = true;
            switch (p.getString("name")) {
                case "screenshot":
                    c = new JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", svc.screenshot());
                    break;
                case "get_ui": out = svc.uiTree(); break;
                case "tap": {
                    float x = (float) a.getDouble("x"), y = (float) a.getDouble("y");
                    ok = svc.gesture(x, y, x, y, a.optInt("ms", 60));
                    break;
                }
                case "swipe":
                    ok = svc.gesture((float) a.getDouble("x1"), (float) a.getDouble("y1"), (float) a.getDouble("x2"), (float) a.getDouble("y2"), a.optInt("ms", 300));
                    break;
                case "type_text": ok = svc.type(a.getString("text")); break;
                case "press": {
                    String k = a.getString("key");
                    int id = k.equals("back") ? 1 : k.equals("home") ? 2 : k.equals("recents") ? 3 : k.equals("notifications") ? 4 : 0;
                    ok = id != 0 && svc.performGlobalAction(id);
                    break;
                }
                case "list_apps": {
                    StringBuilder b = new StringBuilder();
                    Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                    for (ResolveInfo r : svc.getPackageManager().queryIntentActivities(i, 0))
                        b.append(r.loadLabel(svc.getPackageManager())).append(" = ").append(r.activityInfo.packageName).append('\n');
                    out = b.toString();
                    break;
                }
                case "open_app": {
                    Intent i = svc.getPackageManager().getLaunchIntentForPackage(a.getString("package"));
                    ok = i != null;
                    if (ok) svc.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    break;
                }
                case "wait_for_change": {
                    long start = svc.changes.get();
                    long end = System.currentTimeMillis() + Math.min(a.optInt("ms", 5000), 10000);
                    while (svc.changes.get() == start && System.currentTimeMillis() < end) Thread.sleep(100);
                    out = svc.changes.get() == start ? "No change" : "Screen changed";
                    break;
                }
                default: ok = false;
            }
            if (!ok) throw new Exception("Action failed");
            if (c.getString("type").equals("text")) c.put("text", out);
        } catch (Exception e) {
            error = true;
            c = new JSONObject().put("type", "text").put("text", String.valueOf(e.getMessage()));
        }
        JSONArray all = new JSONArray().put(c); if (c.optString("type").equals("image")) all.put(new JSONObject().put("type", "text").put("text", "Visible elements:\n" + svc.uiTree())); return new JSONObject().put("content", all).put("isError", error);
    }
}
