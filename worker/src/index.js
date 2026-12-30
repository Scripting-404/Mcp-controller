import { DurableObject } from "cloudflare:workers";

const bearer = (r) => (r.headers.get("Authorization") || "").replace(/^Bearer /, "");

const HOSTS = ["claude.ai", "claude.com", "chatgpt.com", "gemini.google.com", "vertexaisearch.cloud.google.com"];
const enc = (s) => new TextEncoder().encode(s);
const b64 = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const now = () => Math.floor(Date.now() / 1000);
const esc = (s) => s.replace(/[&<>"]/g, (c) => `&#${c.charCodeAt(0)};`);

async function mac(data, key) {
  const k = await crypto.subtle.importKey("raw", enc(key), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return b64(await crypto.subtle.sign("HMAC", k, enc(data)));
}
async function sign(obj, key) {
  const body = b64(enc(JSON.stringify(obj)));
  return `${body}.${await mac(body, key)}`;
}
async function verify(token, type, key) {
  const [body, sig] = (token || "").split(".");
  if (!sig || sig !== (await mac(body, key))) return null;
  const o = JSON.parse(atob(body.replace(/-/g, "+").replace(/_/g, "/")));
  return o.t === type && o.exp > now() ? o : null;
}
function allowed(uri, env) {
  try {
    const u = new URL(uri);
    if (u.hostname === "localhost" || u.hostname === "127.0.0.1") return true;
    if (u.protocol === "https:" && u.hostname === "oauth-redirect.googleusercontent.com" && u.pathname.startsWith("/r/user_bound_custom-mcp-")) return true;
    const extra = (env.EXTRA_HOSTS || "").split(",");
    return u.protocol === "https:" && [...HOSTS, ...extra].includes(u.hostname);
  } catch { return false; }
}

async function authorize(request, url, env) {
  const q = request.method === "POST" ? new URLSearchParams(await request.text()) : url.searchParams;
  const id = q.get("client_id"), redirect = q.get("redirect_uri"), challenge = q.get("code_challenge") || "";
  if (!["kodex", "kodex-public"].includes(id) || !allowed(redirect, env) || (id === "kodex-public" && !challenge))
    return new Response(`Rejected client or redirect: ${redirect}`, { status: 400 });
  if (request.method === "POST" && q.get("key") === env.MCP_KEY) {
    const code = await sign({ t: "code", id, r: redirect, c: challenge, exp: now() + 300 }, env.MCP_KEY);
    const to = new URL(redirect);
    to.searchParams.set("code", code);
    if (q.get("state")) to.searchParams.set("state", q.get("state"));
    return Response.redirect(to.toString(), 302);
  }
  const hidden = [...q].filter(([k]) => k !== "key").map(([k, v]) => `<input type="hidden" name="${esc(k)}" value="${esc(v)}">`).join("");
  const html = `<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><title>KODEX MCP</title><body style="background:#080808;color:#fff;font-family:sans-serif;padding:24px"><h2 style="color:#F04478">KODEX MCP</h2><p>Allow <b>${esc(new URL(redirect).host)}</b> to see and control your phone?</p><form method="post">${hidden}<input type="password" name="key" placeholder="MCP key" style="width:100%;padding:12px"><button style="width:100%;margin-top:12px;padding:12px;background:#D92F59;color:#fff;border:0">Allow</button></form>`;
  return new Response(html, { headers: { "Content-Type": "text/html;charset=utf-8", "X-Frame-Options": "DENY" } });
}

async function token(request, env) {
  const f = new URLSearchParams(await request.text());
  let id = f.get("client_id"), secret = f.get("client_secret");
  const basic = request.headers.get("Authorization") || "";
  if (basic.startsWith("Basic ")) [id, secret] = atob(basic.slice(6)).split(":").map(decodeURIComponent);
  const bad = (error) => Response.json({ error }, { status: 400 });
  if (id === "kodex" && secret !== env.CLIENT_SECRET) return bad("invalid_client");
  let grant;
  if (f.get("grant_type") === "authorization_code") {
    grant = await verify(f.get("code"), "code", env.MCP_KEY);
    if (!grant || grant.id !== id || grant.r !== f.get("redirect_uri")) return bad("invalid_grant");
    if (grant.c && grant.c !== b64(await crypto.subtle.digest("SHA-256", enc(f.get("code_verifier") || "")))) return bad("invalid_grant");
  } else if (f.get("grant_type") === "refresh_token") {
    grant = await verify(f.get("refresh_token"), "refresh", env.MCP_KEY);
    if (!grant || grant.id !== id) return bad("invalid_grant");
  } else return bad("unsupported_grant_type");
  return Response.json({
    access_token: await sign({ t: "access", id, exp: now() + 3600 }, env.MCP_KEY),
    refresh_token: await sign({ t: "refresh", id, exp: now() + 2592000 }, env.MCP_KEY),
    token_type: "Bearer", expires_in: 3600, scope: "mcp",
  }, { headers: { "Cache-Control": "no-store" } });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url), path = url.pathname, o = url.origin;
    const stub = env.RELAY.get(env.RELAY.idFromName("device"));
    if (!env.MCP_KEY || !env.DEVICE_KEY || !env.CLIENT_SECRET) return new Response("Secrets missing", { status: 500 });
    if (path === "/device") return bearer(request) === env.DEVICE_KEY ? stub.fetch(request) : new Response(null, { status: 401 });
    if (path.startsWith("/.well-known/oauth-protected-resource"))
      return Response.json({ resource: `${o}/mcp`, authorization_servers: [o], scopes_supported: ["mcp"] });
    if (path.startsWith("/.well-known/oauth-authorization-server") || path === "/.well-known/openid-configuration")
      return Response.json({
        issuer: o, authorization_endpoint: `${o}/authorize`, token_endpoint: `${o}/token`, registration_endpoint: `${o}/register`,
        response_types_supported: ["code"], grant_types_supported: ["authorization_code", "refresh_token"],
        code_challenge_methods_supported: ["S256"], scopes_supported: ["mcp"],
        token_endpoint_auth_methods_supported: ["none", "client_secret_post", "client_secret_basic"],
      });
    if (path === "/register" && request.method === "POST") {
      const body = await request.json().catch(() => ({}));
      return Response.json({ ...body, client_id: "kodex-public", token_endpoint_auth_method: "none" }, { status: 201 });
    }
    if (path === "/authorize") return authorize(request, url, env);
    if (path === "/token" && request.method === "POST") return token(request, env);
    if (path !== "/mcp" && path !== `/mcp/${env.MCP_KEY}`) return new Response(null, { status: 404 });
    const ok = path !== "/mcp" || bearer(request) === env.MCP_KEY || (await verify(bearer(request), "access", env.MCP_KEY));
    if (!ok) return new Response(null, { status: 401, headers: { "WWW-Authenticate": `Bearer resource_metadata="${o}/.well-known/oauth-protected-resource/mcp"` } });
    if (request.method !== "POST") return new Response(null, { status: 405 });
    return stub.fetch(request);
  },
};

export class Relay extends DurableObject {
  pending = new Map();

  async fetch(request) {
    if (new URL(request.url).pathname === "/device") {
      if (request.headers.get("Upgrade") !== "websocket") return new Response(null, { status: 426 });
      for (const old of this.ctx.getWebSockets()) old.close(1000, "replaced");
      const [client, server] = Object.values(new WebSocketPair());
      this.ctx.acceptWebSocket(server);
      return new Response(null, { status: 101, webSocket: client });
    }
    let msg;
    try { msg = await request.json(); } catch { return new Response(null, { status: 400 }); }
    if (msg.id === undefined) return new Response(null, { status: 202 });
    const ws = this.ctx.getWebSockets().at(-1);
    const fail = (text) => Response.json({ jsonrpc: "2.0", id: msg.id, error: { code: -32000, message: text } });
    if (!ws) return fail("Phone is offline. Press Start Server in KODEX MCP.");
    const rid = crypto.randomUUID();
    const reply = new Promise((resolve) => {
      const timer = setTimeout(() => { this.pending.delete(rid); resolve(null); }, 30000);
      this.pending.set(rid, (value) => { clearTimeout(timer); resolve(value); });
    });
    ws.send(JSON.stringify({ rid, msg }));
    const res = await reply;
    return res ? new Response(res, { headers: { "Content-Type": "application/json" } }) : fail("Phone timed out");
  }

  webSocketMessage(ws, data) {
    const { rid, res } = JSON.parse(data);
    this.pending.get(rid)?.(res);
    this.pending.delete(rid);
  }
}
