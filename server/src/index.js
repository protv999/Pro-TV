// Сервер Pro-TV.
//
// Приложение:
//   POST /api/register  {id}  -> {code}            — устройство получает свой 6-значный код
//   GET  /api/state?id=...    -> {code, ready, name, url, updated}
//   GET  /api/m3u?id=...      -> текст плейлиста (если плейлист загружен файлом)
//
// Админ-панель (/admin) — только с паролем ADMIN_PASSWORD (секрет Cloudflare):
//   GET  /api/admin/devices
//   POST /api/admin/assign  {code, name, url? | m3u?}
//   POST /api/admin/clear   {code}
//   POST /api/admin/delete  {code}
//
// Хранилище KV:
//   dev:<id>   -> {code, name, url, hasM3u, created, seen, updated}
//   code:<код> -> <id>
//   m3u:<id>   -> текст плейлиста

import { ADMIN_HTML } from "./admin.js";

const ID_RE = /^[a-f0-9]{32}$/;
const CODE_RE = /^\d{6}$/;
const MAX_M3U = 20 * 1024 * 1024; // KV хранит до 25 МБ на запись

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const p = url.pathname;
    try {
      if (req.method === "OPTIONS") return new Response(null, { headers: cors() });
      if (p === "/" || p === "/admin") return html(ADMIN_HTML);
      if (p === "/api/register" && req.method === "POST") return register(req, env);
      if (p === "/api/state" && req.method === "GET") return state(url, env);
      if (p === "/api/m3u" && req.method === "GET") return m3u(url, env);
      if (p.startsWith("/api/admin/")) {
        const denied = await checkAdmin(req, env);
        if (denied) return denied;
        if (p === "/api/admin/devices" && req.method === "GET") return devices(env);
        if (p === "/api/admin/assign" && req.method === "POST") return assign(req, env);
        if (p === "/api/admin/clear" && req.method === "POST") return clearDev(req, env);
        if (p === "/api/admin/delete" && req.method === "POST") return deleteDev(req, env);
      }
      return json({ error: "not found" }, 404);
    } catch (e) {
      return json({ error: String(e && e.message || e) }, 500);
    }
  },
};

// ---------- устройство ----------

async function register(req, env) {
  const body = await req.json().catch(() => ({}));
  const id = String(body.id || "");
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  let dev = await getDev(env, id);
  if (!dev) {
    const code = await newCode(env);
    const now = Date.now();
    dev = { code, name: "", url: "", hasM3u: false, created: now, seen: now, updated: 0 };
    await env.DB.put("code:" + code, id);
    await putDev(env, id, dev);
  }
  return json({ code: dev.code });
}

async function state(url, env) {
  const id = url.searchParams.get("id") || "";
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  const dev = await getDev(env, id);
  if (!dev) return json({ error: "unknown device" }, 404);
  // «последний раз в сети» обновляем не чаще раза в 6 часов — бесплатный KV даёт 1000 записей в сутки
  if (Date.now() - (dev.seen || 0) > 6 * 60 * 60 * 1000) {
    dev.seen = Date.now();
    await putDev(env, id, dev);
  }
  const ready = !!(dev.url || dev.hasM3u);
  const playlist = dev.hasM3u ? new URL("/api/m3u?id=" + id, url.origin).toString() : dev.url;
  return json({ code: dev.code, ready, name: dev.name || "", url: ready ? playlist : "", updated: dev.updated || 0 });
}

async function m3u(url, env) {
  const id = url.searchParams.get("id") || "";
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  const text = await env.DB.get("m3u:" + id);
  if (text == null) return json({ error: "no playlist" }, 404);
  return new Response(text, { headers: { "content-type": "audio/x-mpegurl; charset=utf-8", ...cors() } });
}

// ---------- админ ----------

async function checkAdmin(req, env) {
  const ip = req.headers.get("cf-connecting-ip") || "local";
  const failKey = "fail:" + ip;
  const fails = parseInt((await env.DB.get(failKey)) || "0", 10);
  if (fails >= 10) return json({ error: "Слишком много попыток. Подождите 15 минут." }, 429);
  const auth = req.headers.get("authorization") || "";
  const given = auth.startsWith("Bearer ") ? auth.slice(7) : "";
  const secret = env.ADMIN_PASSWORD || "";
  if (!secret) return json({ error: "Пароль админ-панели не задан на сервере (ADMIN_PASSWORD)." }, 500);
  if (!(await sameText(given, secret))) {
    await env.DB.put(failKey, String(fails + 1), { expirationTtl: 900 });
    return json({ error: "Неверный пароль" }, 401);
  }
  return null;
}

async function devices(env) {
  const out = [];
  let cursor;
  do {
    const page = await env.DB.list({ prefix: "dev:", cursor });
    for (const k of page.keys) {
      const d = await env.DB.get(k.name, "json");
      if (d) out.push({ code: d.code, name: d.name || "", url: d.url || "", hasM3u: !!d.hasM3u, created: d.created, seen: d.seen, updated: d.updated || 0 });
    }
    cursor = page.list_complete ? undefined : page.cursor;
  } while (cursor);
  out.sort((a, b) => (b.seen || 0) - (a.seen || 0));
  return json({ devices: out });
}

async function assign(req, env) {
  const b = await req.json().catch(() => ({}));
  const found = await devByCode(env, b.code);
  if (!found) return json({ error: "Устройство с таким кодом не найдено" }, 404);
  const { id, dev } = found;
  const link = String(b.url || "").trim();
  const text = typeof b.m3u === "string" ? b.m3u : "";
  if (!link && !text) return json({ error: "Укажите ссылку на плейлист или загрузите файл" }, 400);
  if (link && !/^https?:\/\//i.test(link)) return json({ error: "Ссылка должна начинаться с http:// или https://" }, 400);
  if (text) {
    if (text.length > MAX_M3U) return json({ error: "Файл слишком большой (больше 20 МБ)" }, 400);
    if (!text.includes("#EXTINF")) return json({ error: "Это не похоже на плейлист M3U (нет строк #EXTINF)" }, 400);
    await env.DB.put("m3u:" + id, text);
    dev.hasM3u = true;
    dev.url = "";
  } else {
    await env.DB.delete("m3u:" + id);
    dev.hasM3u = false;
    dev.url = link;
  }
  if (typeof b.name === "string") dev.name = b.name.slice(0, 80);
  dev.updated = Date.now();
  await putDev(env, id, dev);
  return json({ ok: true });
}

async function clearDev(req, env) {
  const b = await req.json().catch(() => ({}));
  const found = await devByCode(env, b.code);
  if (!found) return json({ error: "Устройство не найдено" }, 404);
  const { id, dev } = found;
  await env.DB.delete("m3u:" + id);
  dev.hasM3u = false;
  dev.url = "";
  dev.updated = Date.now();
  await putDev(env, id, dev);
  return json({ ok: true });
}

async function deleteDev(req, env) {
  const b = await req.json().catch(() => ({}));
  const found = await devByCode(env, b.code);
  if (!found) return json({ error: "Устройство не найдено" }, 404);
  await env.DB.delete("m3u:" + found.id);
  await env.DB.delete("dev:" + found.id);
  await env.DB.delete("code:" + found.dev.code);
  return json({ ok: true });
}

// ---------- помощники ----------

async function newCode(env) {
  for (let i = 0; i < 20; i++) {
    const n = crypto.getRandomValues(new Uint32Array(1))[0] % 900000 + 100000;
    const code = String(n);
    if (!(await env.DB.get("code:" + code))) return code;
  }
  throw new Error("не удалось выдать код");
}

async function devByCode(env, code) {
  code = String(code || "").replace(/\D/g, "");
  if (!CODE_RE.test(code)) return null;
  const id = await env.DB.get("code:" + code);
  if (!id) return null;
  const dev = await getDev(env, id);
  return dev ? { id, dev } : null;
}

const getDev = (env, id) => env.DB.get("dev:" + id, "json");
const putDev = (env, id, d) => env.DB.put("dev:" + id, JSON.stringify(d));

async function sameText(a, b) {
  // сравнение без утечки по времени: сравниваем хеши
  const enc = new TextEncoder();
  const [x, y] = await Promise.all([
    crypto.subtle.digest("SHA-256", enc.encode(a)),
    crypto.subtle.digest("SHA-256", enc.encode(b)),
  ]);
  const u = new Uint8Array(x), v = new Uint8Array(y);
  let diff = 0;
  for (let i = 0; i < u.length; i++) diff |= u[i] ^ v[i];
  return diff === 0 && a.length > 0;
}

function cors() {
  return { "access-control-allow-origin": "*", "access-control-allow-headers": "content-type, authorization", "access-control-allow-methods": "GET, POST, OPTIONS" };
}
function json(o, status = 200) {
  return new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json; charset=utf-8", ...cors() } });
}
function html(s) {
  return new Response(s, { headers: { "content-type": "text/html; charset=utf-8", "x-robots-tag": "noindex", "cache-control": "no-store" } });
}
