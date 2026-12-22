// Сервер Pro-TV (Cloudflare Workers, бесплатный тариф).
//
// Приложение (с версии 0.8.0 каждый запрос несёт секретный ключ устройства в заголовке X-Device-Token):
//   POST /api/register  {id, tk:1}   -> {code, token}  — устройство получает свой 6-значный код и ключ
//   GET  /api/state?id=&v=&vc=&m=&w=&ch=&tk=1  -> {code, ready, url, updated, hidden, epg, update, token?}
//        v/vc — версия приложения, m — модель, w=1 — сейчас смотрит, ch — какой канал
//   GET  /api/m3u?id=                -> плейлист. Ссылку на плейлист поставщика приложение НЕ получает:
//                                       сервер сам скачивает его и отдаёт только устройству с верным ключом
//   POST /api/views  {id, now, views:[[канал, начало, секунд], ...]}  — история просмотров
//   POST /api/redeem {id, key}      -> {ok, token?} — ввести ключ подключения (6 цифр от владельца)
//   GET  /api/apk?id=                -> файл обновления приложения (если владелец выпустил новую версию)
//   ...&part=N&ver=  у /api/m3u и /api/apk -> то же по кусочкам по 8 КБ (для сетей, где Cloudflare «душат»)
//
// Устройства старых версий (до 0.8.0) работают без ключа, пока в админ-панели не включено
// «Пускать только защищённые версии». Ключ хранится в базе в виде хеша SHA-256.
//
// Админ-панель (/admin) — только с логином ADMIN_LOGIN и паролем ADMIN_PASSWORD (секреты Cloudflare):
//   GET  /api/admin/overview          сводка для главной страницы
//   GET  /api/admin/clients           все клиенты
//   GET  /api/admin/client?code=      один клиент полностью
//   GET  /api/admin/history?code=&days=  история просмотров клиента
//   POST /api/admin/upload?code=      файл плейлиста (тело запроса — сам файл)
//   POST /api/admin/assign            {code, note, kind:'url'|'file', url, fileName, channels, groups, epg, epgAuto, archive}
//   POST /api/admin/note|epg|hidden|summary|clear|delete|move
//   GET  /api/admin/keys              ключи подключения
//   POST /api/admin/key-upload        файл плейлиста для нового ключа (тело запроса — файл) -> {fid}
//   POST /api/admin/key-create        {note, kind, url, fid, fileName, channels, groups, epg, epgAuto, archive, minutes, uses}
//   POST /api/admin/key-delete {key}  удалить ключ (кто уже подключился — остаётся)
//   GET  /api/admin/m3u?code=         скачать файл плейлиста клиента
//   GET  /api/admin/fetch?url=        загрузить плейлист по ссылке (чтобы панель посчитала каналы)
//   GET  /api/admin/status            статус сервиса
//   GET  /api/admin/update            выпущенное обновление и режим «только защищённые версии»
//   POST /api/admin/update?force=     выпустить обновление (тело — файл APK)
//   POST /api/admin/update-cancel     отозвать обновление
//   POST /api/admin/update-note       {note} — «что нового» (одно предложение, видно клиентам в окне обновления)
//   POST /api/admin/strict {on}       пускать только версии с ключом (0.8.0+)
//   POST /api/admin/resetkey {code}   выдать новый ключ (устройство получит его при следующей проверке);
//                                     устройства без своего ключа (переустановка) отмечены в keyfail
//
// Хранилища:
//   D1  (SQL)  — клиенты, проверки здоровья, итоги по дням (см. schema.sql)
//   KV  (DB)   — m3u:<id> -> файл плейлиста. Старые записи dev:/code: переносятся в D1 автоматически.
// Счётчики Cloudflare ADMIN_LIMITER и REG_LIMITER ограничивают подбор пароля и спам регистраций,
// не тратя бесплатный лимит записей.

import ADMIN_HTML from "./admin.html"; // страница админ-панели (wrangler подключает .html как текст)

const ID_RE = /^[a-f0-9]{32}$/;
const CODE_RE = /^\d{6}$/;
const MAX_M3U = 20 * 1024 * 1024; // KV хранит до 25 МБ на запись
const MAX_APK = 24 * 1024 * 1024;
const PACKAGE = "com.mytv.player";
const MIN = 60 * 1000;
const DAY = 24 * 60 * MIN;
const ONLINE = 7 * MIN; // приложение отмечается раз в 5 минут -> «в сети», если было меньше 7 минут назад

export default {
  async fetch(req, env, ctx) {
    const url = new URL(req.url);
    const p = url.pathname;
    try {
      if (req.method === "OPTIONS") return new Response(null, { headers: cors() });
      if (p === "/" || p === "/admin") return html(ADMIN_HTML);
      if (p === "/api/register" && req.method === "POST") return await register(req, env);
      if (p === "/api/state" && req.method === "GET") return await state(req, url, env);
      if (p === "/api/m3u" && req.method === "GET") return await m3u(req, url, env);
      if (p === "/api/views" && req.method === "POST") return await views(req, env);
      if (p === "/api/redeem" && req.method === "POST") return await redeem(req, env);
      if (p === "/api/apk" && req.method === "GET") return await apk(req, url, env);
      if (p.startsWith("/api/admin/")) {
        const denied = await checkAdmin(req, env);
        if (denied) return denied;
        const r = ADMIN[req.method + " " + p.slice(11)];
        if (r) return await r(req, env, url);
      }
      return json({ error: "not found" }, 404);
    } catch (e) {
      return json({ error: String((e && e.message) || e) }, 500);
    }
  },

  // раз в 5 минут (см. [triggers] в wrangler.toml): проверка здоровья
  async scheduled(event, env, ctx) {
    ctx.waitUntil(healthCheck(env, event.scheduledTime || Date.now()));
  },
};

// ---------- устройство ----------

async function register(req, env) {
  const body = await req.json().catch(() => ({}));
  const id = String(body.id || "");
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  let dev = await getDevice(env, id);
  let token = "";
  if (!dev) {
    // новые устройства — не больше 10 в минуту с одного адреса
    if (!(await allowed(env.REG_LIMITER, ip(req)))) return json({ error: "Слишком много запросов. Подождите минуту." }, 429);
    await migrateKv(env); // чтобы новый код не совпал со старым, ещё не перенесённым
    const now = Date.now();
    // ключ выдаём только новым версиям приложения (они присылают tk=1 и умеют его хранить)
    if (body.tk) token = newToken();
    const hash = token ? await sha256(token) : "";
    for (let i = 0; i < 20 && !dev; i++) {
      const code = randomCode();
      const r = await env.SQL.prepare("INSERT OR IGNORE INTO devices (id, code, created, seen, token) VALUES (?, ?, ?, ?, ?)")
        .bind(id, code, now, now, hash).run();
      if (r.meta.changes) dev = { code };
      else { dev = await getDevice(env, id); if (dev) token = ""; } // код занят — пробуем другой (или устройство уже создано параллельно)
    }
    if (!dev) throw new Error("не удалось выдать код");
  }
  // уже существующему устройству ключ здесь не выдаётся (его получают только через /api/state, см. ниже)
  return json(token ? { code: dev.code, token } : { code: dev.code });
}

/**
 * Проверить устройство: известно ли оно и верный ли ключ.
 * Возвращает [dev, null] или [null, ответ-ошибку]. Устройство без ключа (старая версия) пускаем,
 * если не включён строгий режим.
 */
async function device(req, env, id, canTakeKey = false) {
  if (!ID_RE.test(id)) return [null, json({ error: "bad id" }, 400)];
  const dev = await getDevice(env, id);
  if (!dev) return [null, json({ error: "unknown device" }, 404)];
  const given = req.headers.get("x-device-token") || "";
  if (dev.token) {
    if (!given || !(await sameText(await sha256(given), dev.token))) {
      // Обычно это переустановка приложения: старый ключ стёрся вместе с данными.
      // Отмечаем (не чаще раза в 10 минут), чтобы владелец увидел это в админ-панели,
      // и отдаём код устройства, чтобы его показать на экране.
      const now = Date.now();
      if (now - (dev.keyfail || 0) > 600000) await env.SQL.prepare("UPDATE devices SET keyfail = ? WHERE id = ?").bind(now, dev.id).run();
      return [null, json({ error: "Попросите администратора активировать ваш код " + dev.code + ".", needKey: true, code: dev.code }, 403)];
    }
  } else if (!given && !canTakeKey && (await strictMode(env))) {
    // Строгий режим не пускает только старые версии. Новая версия (tk=1) без ключа —
    // это после «Выдать новый ключ»: её пропускаем, она сейчас получит ключ.
    return [null, json({ error: "Устаревшая версия приложения. Установите новую версию «Мой ТВ»." }, 426)];
  }
  return [dev, null];
}

async function state(req, url, env) {
  const q = url.searchParams;
  const id = q.get("id") || "";
  const [dev, denied] = await device(req, env, id, q.get("tk") === "1");
  if (denied) return denied;

  const now = Date.now();
  // устройство новой версии ещё без ключа (обновилось со старой или ключ сброшен владельцем) — выдаём
  let token = "";
  if (!dev.token && q.get("tk") === "1") {
    token = newToken();
    const r = await env.SQL.prepare("UPDATE devices SET token = ? WHERE id = ? AND token = ''").bind(await sha256(token), id).run();
    if (!r.meta.changes) token = ""; // ключ уже выдан параллельным запросом
  }
  const w = q.get("w") === "1" ? 1 : 0;
  const ch = w ? (q.get("ch") || "").slice(0, 120) : "";
  const app = (q.get("v") || "").slice(0, 20);
  const model = (q.get("m") || "").slice(0, 60);
  // откуда зашло устройство — для админ-панели (Cloudflare сам определяет страну и город по IP)
  const ip = (req.headers.get("CF-Connecting-IP") || "").slice(0, 45);
  const country = String(req.cf?.country || "").slice(0, 2).toUpperCase();
  const city = String(req.cf?.city || "").slice(0, 60);
  // записываем не чаще раза в 4 минуты, но сразу — если начал/перестал смотреть, сменил канал или сеть
  if (now - dev.seen > 4 * MIN || w !== dev.watching || ch !== dev.channel ||
      (app && app !== dev.app) || (model && model !== dev.model) || (ip && ip !== dev.ip)) {
    await env.SQL.prepare("UPDATE devices SET seen=?, watching=?, channel=?, app=?, model=?, ip=?, country=?, city=? WHERE id=?")
      .bind(now, w, ch, app || dev.app, model || dev.model, ip || dev.ip, ip ? country : dev.country, ip ? city : dev.city, id).run();
  }
  const ready = dev.kind !== "";
  // Новым версиям (с ключом) ссылку поставщика не показываем вовсе — плейлист отдаёт сам сервер.
  // Старым (без ключа) — как раньше, иначе они перестанут работать до обновления.
  const secure = q.get("tk") === "1" || dev.token;
  const playlist = dev.kind === "file" || secure ? new URL("/api/m3u?id=" + id, url.origin).toString() : dev.url;
  const out = { code: dev.code, ready, name: "", url: ready ? playlist : "", updated: dev.updated, hidden: ready ? parse(dev.hidden, []) : [],
    epg: ready ? dev.epg || "" : "" };
  // обновление приложения, если владелец выпустил версию новее
  const upd = await published(env);
  const vc = Number(q.get("vc")) || 0;
  if (upd && vc && vc < upd.code) out.update = { code: upd.code, name: upd.name, size: upd.size, force: !!upd.force, note: upd.note || "" };
  if (token) out.token = token;
  return json(out);
}

// ---- Ключ подключения ----
// Владелец создаёт ключ из 6 цифр, в котором уже есть плейлист; клиент вводит его в приложении.
// Цифр мало, поэтому подбор ограничен: 5 ошибок с устройства и 10 с адреса за 15 минут, 200 в час со всего мира.
// Почему ключ не подошёл (нет такого, истёк, использован), не уточняем — чтобы не помогать подбору.
const KEY_RETRY = 10 * MIN; // ответ мог потеряться по дороге: то же устройство может повторить ввод, не тратя использование

async function redeem(req, env) {
  const b = await req.json().catch(() => ({}));
  const id = String(b.id || ""), key = cleanCode(b.key);
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  const dev = await getDevice(env, id);
  if (!dev) return json({ error: "unknown device" }, 404);
  const now = Date.now(), addr = ip(req);
  const wait = () => json({ error: "Слишком много попыток. Подождите 15 минут.", reason: "wait" }, 429);
  const bad = () => json({ error: "Ключ не подходит", reason: "bad" }, 400);
  if (!CODE_RE.test(key)) return bad();
  if (!(await allowed(env.REG_LIMITER, "key:" + addr))) return wait();
  // попытку записываем заранее и одной командой с проверкой: параллельные запросы не обойдут ограничение
  const tr = await env.SQL.prepare(`INSERT INTO key_tries (ts, ip, device) SELECT ?1, ?2, ?3
      WHERE (SELECT count(*) FROM key_tries WHERE ts > ?4 AND device = ?3) < 5
        AND (SELECT count(*) FROM key_tries WHERE ts > ?4 AND ip = ?2) < 10
        AND (SELECT count(*) FROM key_tries WHERE ts > ?5) < 200`)
    .bind(now, addr, id, now - 15 * MIN, now - 60 * MIN).run();
  if (!tr.meta.changes) return wait();

  const k = await env.SQL.prepare("SELECT * FROM access_keys WHERE key = ? AND expires > ?").bind(key, now).first();
  if (!k) return bad();
  const repeat = parse(k.used_by, []).some((u) => u.id === id && now - u.ts < KEY_RETRY);
  let file = null;
  if (k.kind === "file") {
    file = await env.DB.get("k3u:" + k.fid, "arrayBuffer");
    if (!file) return json({ error: "Плейлист ключа ещё загружается, попробуйте через минуту", reason: "later" }, 503);
  }
  if (!repeat) {
    const r = await env.SQL.prepare(`UPDATE access_keys SET uses = uses + 1, used_by = json_insert(used_by, '$[#]', json(?))
        WHERE key = ? AND expires > ? AND (max_uses = 0 OR uses < max_uses)`)
      .bind(JSON.stringify({ id, code: dev.code, ts: now }), key, now).run();
    if (!r.meta.changes) return bad();
  }
  try {
    if (file) await env.DB.put("m3u:" + id, file); else await env.DB.delete("m3u:" + id);
    // у переустановленного приложения свой секретный ключ стёрся — верный ключ подключения заменяет активацию
    const given = req.headers.get("x-device-token") || "";
    const known = dev.token && given && (await sameText(await sha256(given), dev.token));
    const token = known ? "" : newToken();
    await env.SQL.batch([
      env.SQL.prepare(`UPDATE devices SET note = ?, kind = ?, url = ?, file_name = ?, channels = ?, group_list = ?, hidden = '[]',
          epg = ?, epg_auto = ?, archive = ?, assigned = ?, updated = ?, seen = ?, keyfail = 0, token = ? WHERE id = ?`)
        .bind(k.note || dev.note, k.kind, k.url, k.file_name, k.channels, k.group_list, k.epg, k.epg_auto, k.archive, now, now, now,
          known ? dev.token : await sha256(token), id),
      env.SQL.prepare("DELETE FROM key_tries WHERE device = ?").bind(id),
    ]);
    return json(token ? { ok: true, code: dev.code, token } : { ok: true, code: dev.code });
  } catch (e) {
    // не вышло подключить — использование не тратим
    if (!repeat) await env.SQL.prepare("UPDATE access_keys SET uses = uses - 1 WHERE key = ? AND uses > 0").bind(key).run().catch(() => {});
    throw e;
  }
}

// ---- Выдача по частям ----
// У части провайдеров (сейчас — многие российские) соединение с серверами Cloudflare «зависает»,
// пропустив первые ~16 КБ. Короткие ответы проходят, а плейлист и файл обновления — нет.
// Поэтому приложение умеет скачивать их кусками по PART байт, каждый — отдельным коротким соединением:
//   ...&part=N[&ver=V]  ->  кусок N; в заголовках X-Parts (сколько всего кусков), X-Size, X-Ver.
// Плейлист по ссылке поставщика на время скачивания кусками лежит в KV (pc:<id>, 10 минут),
// чтобы не скачивать его у поставщика заново для каждого куска.
const PART = 8000;
function partResponse(bytes, n, ver) {
  const parts = Math.max(1, Math.ceil(bytes.byteLength / PART));
  if (!(n >= 0 && n < parts)) return json({ error: "нет такой части" }, 416);
  return new Response(bytes.slice(n * PART, Math.min(bytes.byteLength, (n + 1) * PART)), { headers: {
    "content-type": "application/octet-stream", "cache-control": "no-store, no-transform",
    "x-parts": String(parts), "x-size": String(bytes.byteLength), "x-ver": String(ver), ...cors(),
  } });
}
async function m3uParts(dev, url, env, n) {
  if (dev.kind === "file") {
    const buf = await env.DB.get("m3u:" + dev.id, "arrayBuffer");
    if (buf == null) return json({ error: "no playlist" }, 404);
    return partResponse(buf, n, dev.updated);
  }
  if (dev.kind !== "url") return json({ error: "no playlist" }, 404);
  const key = "pc:" + dev.id;
  if (n === 0) {
    // первая часть — свежий плейлист у поставщика, запоминаем на время скачивания
    let r;
    try { r = await fetch(dev.url, { redirect: "follow", headers: { "user-agent": "Mozilla/5.0 (Pro-TV)" } }); }
    catch (e) { return json({ error: "Не удалось скачать плейлист у поставщика: " + ((e && e.message) || e) }, 502); }
    if (!r.ok) return json({ error: "Поставщик плейлиста ответил ошибкой " + r.status }, 502);
    const buf = await r.arrayBuffer();
    if (buf.byteLength > MAX_M3U) return json({ error: "плейлист слишком большой" }, 413);
    const ver = Date.now().toString(36);
    await env.DB.put(key, buf, { expirationTtl: 600, metadata: { ver } });
    return partResponse(buf, 0, ver);
  }
  const { value, metadata } = await env.DB.getWithMetadata(key, "arrayBuffer");
  // запись истекла или плейлист за это время обновился — приложение начнёт заново
  if (value == null || !metadata || metadata.ver !== url.searchParams.get("ver")) return json({ error: "начните сначала", restart: true }, 409);
  return partResponse(value, n, metadata.ver);
}

async function m3u(req, url, env) {
  const [dev, denied] = await device(req, env, url.searchParams.get("id") || "");
  if (denied) return denied;
  if (url.searchParams.has("part")) return await m3uParts(dev, url, env, Number(url.searchParams.get("part")));
  const head ={ "content-type": "audio/x-mpegurl; charset=utf-8", "cache-control": "no-store", ...cors() };
  if (dev.kind === "file") {
    const body = await env.DB.get("m3u:" + dev.id, "stream");
    if (body == null) return json({ error: "no playlist" }, 404);
    return new Response(body, { headers: head });
  }
  if (dev.kind !== "url") return json({ error: "no playlist" }, 404);
  // плейлист по ссылке: скачиваем сами, чтобы ссылка поставщика не попала на устройство
  let r;
  try {
    r = await fetch(dev.url, { redirect: "follow", headers: { "user-agent": "Mozilla/5.0 (Pro-TV)" } });
  } catch (e) {
    return json({ error: "Не удалось скачать плейлист у поставщика: " + ((e && e.message) || e) }, 502);
  }
  if (!r.ok) return json({ error: "Поставщик плейлиста ответил ошибкой " + r.status }, 502);
  return new Response(r.body, { headers: head });
}

// Файл обновления приложения — только своим устройствам
async function apk(req, url, env) {
  const [, denied] = await device(req, env, url.searchParams.get("id") || "");
  if (denied) return denied;
  const upd = await published(env);
  if (!upd) return json({ error: "no update" }, 404);
  if (url.searchParams.has("part")) {
    const buf = await env.DB.get("apk:" + upd.code, "arrayBuffer");
    if (buf == null) return json({ error: "Файл обновления ещё загружается, попробуйте через минуту" }, 404);
    const ver = url.searchParams.get("ver");
    if (ver && ver !== String(upd.code)) return json({ error: "вышла другая версия, начните сначала", restart: true }, 409);
    return partResponse(buf, Number(url.searchParams.get("part")), upd.code);
  }
  const body = await env.DB.get("apk:" + upd.code, "stream");
  if (body == null) return json({ error: "Файл обновления ещё загружается, попробуйте через минуту" }, 404);
  return new Response(body, { headers: { "content-type": "application/vnd.android.package-archive",
    "content-length": String(upd.size), "cache-control": "no-store" } });
}

/** «Что нового»: одна строка, без лишних пробелов, не длиннее 200 знаков. */
function cleanNote(s) {
  return String(s || "").replace(/\s+/g, " ").trim().slice(0, 200);
}

async function published(env) {
  const r = await env.SQL.prepare("SELECT v FROM meta WHERE k = 'update'").first();
  return r ? parse(r.v, null) : null;
}
async function strictMode(env) {
  const r = await env.SQL.prepare("SELECT v FROM meta WHERE k = 'strict'").first();
  return !!(r && r.v === "1");
}

// История просмотров. Приложение присылает законченные просмотры и тот, что идёт сейчас
// (его длительность растёт). Ключ — устройство + начало, поэтому повторная отправка не создаёт дублей.
async function views(req, env) {
  const b = await req.json().catch(() => ({}));
  const id = String(b.id || "");
  const [, denied] = await device(req, env, id);
  if (denied) return denied;
  const now = Date.now();
  const sent = Number(b.now) || now;
  const skew = Math.abs(now - sent) < 60 * 1000 ? 0 : Math.round((now - sent) / 1000) * 1000; // часы устройства спешат/отстают
  const rows = (Array.isArray(b.views) ? b.views : []).slice(0, 200).map((v) => Array.isArray(v) ? v : [])
    .map(([ch, start, dur]) => [String(ch || "").slice(0, 160), Math.floor(Number(start) || 0), Math.floor(Number(dur) || 0)])
    .filter(([ch, start, dur]) => ch && start > 0 && dur > 0 && dur < DAY / 1000 && start + skew > now - 90 * DAY && start + skew < now + 10 * MIN);
  if (rows.length) {
    await env.SQL.batch(rows.map(([ch, start, dur]) =>
      env.SQL.prepare(`INSERT INTO views (device, start, dur, channel, skew) VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(device, start) DO UPDATE SET dur = excluded.dur, channel = excluded.channel, skew = excluded.skew`)
        .bind(id, start, dur, ch, skew)));
  }
  return json({ ok: true, saved: rows.length });
}

// ---------- админ ----------

async function checkAdmin(req, env) {
  // Не больше 60 запросов к админке в минуту с одного адреса. Проверяется ДО пароля,
  // поэтому при подборе даже верный пароль не пройдёт, пока адрес заблокирован.
  if (!(await allowed(env.ADMIN_LIMITER, ip(req)))) return json({ error: "Слишком много попыток. Подождите минуту." }, 429);
  if (!env.ADMIN_LOGIN || !env.ADMIN_PASSWORD) {
    return json({ error: "Логин или пароль админ-панели не задан на сервере (ADMIN_LOGIN / ADMIN_PASSWORD)." }, 500);
  }
  const auth = req.headers.get("authorization") || "";
  const givenPw = decode(auth.startsWith("Bearer ") ? auth.slice(7) : "");
  const givenLogin = decode(req.headers.get("x-admin-login") || "");
  // обе проверки выполняются всегда, чтобы по времени ответа нельзя было понять, что угадан логин
  const okLogin = await sameText(givenLogin, env.ADMIN_LOGIN);
  const okPw = await sameText(givenPw, env.ADMIN_PASSWORD);
  if (!(okLogin && okPw)) return json({ error: "Неверный логин или пароль" }, 401);
  return null;
}

const CLIENT_COLS = `code, note, kind, url, file_name AS fileName, channels, json_array_length(group_list) AS groups,
  epg, epg_auto AS epgAuto, archive,
  json_array_length(hidden) AS hiddenGroups, created, assigned, updated, seen, watching, channel, app, model,
  token != '' AS secured, keyfail, ip, country, city`;

const ADMIN = {
  async "GET overview"(req, env) {
    await migrateKv(env);
    const now = Date.now();
    const t = await env.SQL.prepare(`SELECT count(*) AS total,
        coalesce(sum(kind != ''), 0) AS withPlaylist, coalesce(sum(kind = ''), 0) AS waiting,
        coalesce(sum(seen > ?1), 0) AS online, coalesce(sum(watching = 1 AND seen > ?1), 0) AS watching,
        coalesce(sum(seen > ?2), 0) AS today, coalesce(sum(created > ?3), 0) AS new7, coalesce(sum(created > ?2), 0) AS new1,
        coalesce(sum(CASE WHEN kind != '' THEN channels ELSE 0 END), 0) AS channels,
        coalesce(sum(kind = 'url'), 0) AS urls, coalesce(sum(kind = 'file'), 0) AS files
      FROM devices`).bind(now - ONLINE, now - DAY, now - 7 * DAY).first();
    const [top, created, versions, up] = await env.SQL.batch([
      env.SQL.prepare(`SELECT channel, count(*) AS n FROM devices WHERE watching = 1 AND seen > ? AND channel != ''
        GROUP BY channel ORDER BY n DESC LIMIT 8`).bind(now - ONLINE),
      env.SQL.prepare("SELECT created FROM devices WHERE created > ?").bind(now - 15 * DAY),
      env.SQL.prepare("SELECT app, count(*) AS n FROM devices WHERE app != '' GROUP BY app ORDER BY n DESC LIMIT 6"),
      env.SQL.prepare("SELECT count(*) AS n, coalesce(sum(ok), 0) AS ok FROM checks WHERE ts > ?").bind(now - DAY),
    ]);
    const u = up.results[0];
    return json({
      now, totals: t, top: top.results, created: created.results.map((r) => r.created),
      versions: versions.results, uptime24: u.n ? u.ok / u.n : null,
    });
  },

  async "GET clients"(req, env) {
    await migrateKv(env);
    const r = await env.SQL.prepare(`SELECT ${CLIENT_COLS} FROM devices ORDER BY created DESC`).all();
    return json({ now: Date.now(), online: ONLINE, clients: r.results });
  },

  async "GET client"(req, env, url) {
    const row = await env.SQL.prepare(`SELECT ${CLIENT_COLS}, group_list AS groupList, hidden FROM devices WHERE code = ?`)
      .bind(cleanCode(url.searchParams.get("code"))).first();
    if (!row) return json({ error: "Клиент не найден" }, 404);
    row.groupList = parse(row.groupList, []);
    row.hidden = parse(row.hidden, []);
    return json({ now: Date.now(), online: ONLINE, client: row });
  },

  // история просмотров за [days] дней (1..90): список и итоги по каналам
  async "GET history"(req, env, url) {
    const dev = await byCode(env, url.searchParams.get("code"));
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    const days = Math.max(1, Math.min(90, Number(url.searchParams.get("days")) || 7));
    const now = Date.now();
    const from = now - days * DAY;
    const [list, top, sum] = await env.SQL.batch([
      env.SQL.prepare(`SELECT channel, start + skew AS start, dur FROM views WHERE device = ?1 AND start + skew > ?2
        ORDER BY start DESC LIMIT 1000`).bind(dev.id, from),
      env.SQL.prepare(`SELECT channel, sum(dur) AS dur, count(*) AS n FROM views WHERE device = ?1 AND start + skew > ?2
        GROUP BY channel ORDER BY dur DESC LIMIT 10`).bind(dev.id, from),
      env.SQL.prepare(`SELECT coalesce(sum(dur), 0) AS dur, count(*) AS n, count(DISTINCT channel) AS channels
        FROM views WHERE device = ?1 AND start + skew > ?2`).bind(dev.id, from),
    ]);
    return json({ now, days, views: list.results, top: top.results, total: sum.results[0] });
  },

  // ---------- обновление приложения ----------
  async "GET update"(req, env) {
    const [devs] = await env.SQL.batch([
      env.SQL.prepare("SELECT count(*) AS total, coalesce(sum(token != ''), 0) AS secured, coalesce(sum(token != '' AND keyfail > 0), 0) AS needKey FROM devices"),
    ]);
    return json({ now: Date.now(), update: await published(env), strict: await strictMode(env), devices: devs.results[0] });
  },

  // выпустить обновление: тело запроса — APK. Версию и пакет сервер читает из самого файла.
  async "POST update"(req, env, url) {
    const data = await req.arrayBuffer();
    if (!data.byteLength) return json({ error: "Файл пустой" }, 400);
    if (data.byteLength > MAX_APK) return json({ error: "Файл больше 24 МБ" }, 400);
    let info;
    try { info = await apkInfo(data); } catch (e) { return json({ error: "Это не похоже на APK: " + ((e && e.message) || e) }, 400); }
    if (info.package !== PACKAGE) return json({ error: `Это другое приложение (${info.package}), а не «Мой ТВ»` }, 400);
    if (!info.code) return json({ error: "В файле не найден номер версии" }, 400);
    const prev = await published(env);
    await env.DB.put("apk:" + info.code, data);
    const upd = { code: info.code, name: info.name, size: data.byteLength, force: url.searchParams.get("force") === "1", at: Date.now(),
      note: cleanNote(url.searchParams.get("note")) };
    await env.SQL.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('update', ?)").bind(JSON.stringify(upd)).run();
    if (prev && prev.code !== info.code) await env.DB.delete("apk:" + prev.code);
    return json({ ok: true, update: upd });
  },

  // поменять «что нового» у уже выпущенного обновления
  async "POST update-note"(req, env) {
    const b = await req.json().catch(() => ({}));
    const upd = await published(env);
    if (!upd) return json({ error: "Обновление не выпущено" }, 400);
    upd.note = cleanNote(b.note);
    await env.SQL.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('update', ?)").bind(JSON.stringify(upd)).run();
    return json({ ok: true, update: upd });
  },

  async "POST update-cancel"(req, env) {
    const prev = await published(env);
    await env.SQL.prepare("DELETE FROM meta WHERE k = 'update'").run();
    if (prev) await env.DB.delete("apk:" + prev.code);
    return json({ ok: true });
  },

  // пускать только версии с ключом устройства (0.8.0+)
  async "POST strict"(req, env) {
    const b = await req.json().catch(() => ({}));
    await env.SQL.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('strict', ?)").bind(b.on ? "1" : "0").run();
    return json({ ok: true });
  },

  // сбросить ключ устройства: например, если клиент переустановил приложение со сбросом данных
  async "POST resetkey"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    await env.SQL.prepare("UPDATE devices SET token = '', keyfail = 0 WHERE id = ?").bind(dev.id).run();
    return json({ ok: true });
  },

  async "POST upload"(req, env, url) {
    const dev = await byCode(env, url.searchParams.get("code"));
    if (!dev) return json({ error: "Устройство с таким кодом не найдено. Проверьте код на экране телевизора." }, 404);
    const len = Number(req.headers.get("content-length") || 0);
    if (len > MAX_M3U) return json({ error: "Файл слишком большой (больше 20 МБ)" }, 400);
    const data = await req.arrayBuffer();
    if (!data.byteLength) return json({ error: "Файл пустой" }, 400);
    if (data.byteLength > MAX_M3U) return json({ error: "Файл слишком большой (больше 20 МБ)" }, 400);
    await env.DB.put("m3u:" + dev.id, data);
    return json({ ok: true });
  },

  async "POST assign"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Устройство с таким кодом не найдено. Проверьте код на экране телевизора." }, 404);
    const kind = b.kind === "file" ? "file" : "url";
    const link = String(b.url || "").trim();
    if (kind === "url") {
      if (!/^https?:\/\//i.test(link)) return json({ error: "Ссылка должна начинаться с http:// или https://" }, 400);
      await env.DB.delete("m3u:" + dev.id);
    } else if (!(await env.DB.get("m3u:" + dev.id, "stream"))) {
      return json({ error: "Файл не загрузился, попробуйте ещё раз" }, 400);
    }
    const epg = String(b.epg || "").trim();
    if (epg && !/^https?:\/\//i.test(epg)) return json({ error: "Ссылка на EPG должна начинаться с http:// или https://" }, 400);
    const now = Date.now();
    await env.SQL.prepare(`UPDATE devices SET note = ?, kind = ?, url = ?, file_name = ?, channels = ?, group_list = ?,
        hidden = '[]', epg = ?, epg_auto = ?, archive = ?, assigned = ?, updated = ?,
        token = CASE WHEN keyfail > 0 THEN '' ELSE token END, keyfail = 0 WHERE id = ?`)
      .bind(String(b.note ?? dev.note).slice(0, 500), kind, kind === "url" ? link : "", kind === "file" ? String(b.fileName || "").slice(0, 200) : "",
        num(b.channels), groupsJson(b.groups), epg.slice(0, 1000), String(b.epgAuto || "").slice(0, 1000), num(b.archive), now, now, dev.id).run();
    return json({ ok: true });
  },

  // ---------- ключи подключения ----------
  async "GET keys"(req, env) {
    const r = await env.SQL.prepare(`SELECT key, note, kind, url, file_name AS fileName, channels, json_array_length(group_list) AS groups,
        epg, created, expires, max_uses AS maxUses, uses, used_by AS usedBy FROM access_keys ORDER BY created DESC LIMIT 100`).all();
    return json({ now: Date.now(), keys: r.results.map((k) => ({ ...k, usedBy: parse(k.usedBy, []).map((u) => ({ code: u.code, ts: u.ts })) })) });
  },

  async "POST key-upload"(req, env) {
    const data = await req.arrayBuffer();
    if (!data.byteLength) return json({ error: "Файл пустой" }, 400);
    if (data.byteLength > MAX_M3U) return json({ error: "Файл слишком большой (больше 20 МБ)" }, 400);
    const fid = newToken().slice(0, 32);
    await env.DB.put("k3u:" + fid, data, { expirationTtl: 8 * DAY / 1000 }); // дольше любого ключа
    return json({ ok: true, fid });
  },

  async "POST key-create"(req, env) {
    const b = await req.json().catch(() => ({}));
    const kind = b.kind === "file" ? "file" : "url";
    const link = String(b.url || "").trim(), epg = String(b.epg || "").trim(), fid = String(b.fid || "");
    if (kind === "url" && !/^https?:\/\//i.test(link)) return json({ error: "Ссылка должна начинаться с http:// или https://" }, 400);
    if (kind === "file" && !ID_RE.test(fid)) return json({ error: "Файл не загрузился, попробуйте ещё раз" }, 400);
    if (epg && !/^https?:\/\//i.test(epg)) return json({ error: "Ссылка на EPG должна начинаться с http:// или https://" }, 400);
    const minutes = Math.floor(Number(b.minutes)), uses = Math.floor(Number(b.uses));
    if (!(minutes >= 1 && minutes <= 7 * 24 * 60)) return json({ error: "Срок ключа — от 1 минуты до 7 дней" }, 400);
    if (!(uses >= 0 && uses <= 100)) return json({ error: "Использований — от 1 до 100 или без ограничения" }, 400);
    const now = Date.now(), expires = now + minutes * MIN;
    for (let i = 0; i < 20; i++) {
      const key = randomCode();
      // не совпадает ни с другим ключом, ни с кодом устройства — чтобы их нельзя было перепутать
      const r = await env.SQL.prepare(`INSERT OR IGNORE INTO access_keys
          (key, note, kind, url, fid, file_name, channels, group_list, epg, epg_auto, archive, created, expires, max_uses)
          SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14 WHERE NOT EXISTS (SELECT 1 FROM devices WHERE code = ?1)`)
        .bind(key, String(b.note || "").slice(0, 500), kind, kind === "url" ? link : "", kind === "file" ? fid : "",
          kind === "file" ? String(b.fileName || "").slice(0, 200) : "", num(b.channels), groupsJson(b.groups), epg.slice(0, 1000),
          String(b.epgAuto || "").slice(0, 1000), num(b.archive), now, expires, uses).run();
      if (r.meta.changes) return json({ ok: true, key, expires, maxUses: uses });
    }
    throw new Error("не удалось создать ключ");
  },

  async "POST key-delete"(req, env) {
    const b = await req.json().catch(() => ({}));
    const k = await env.SQL.prepare("DELETE FROM access_keys WHERE key = ? RETURNING fid").bind(cleanCode(b.key)).first();
    if (!k) return json({ error: "Ключ не найден" }, 404);
    if (k.fid) await env.DB.delete("k3u:" + k.fid);
    return json({ ok: true });
  },

  async "POST note"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    await env.SQL.prepare("UPDATE devices SET note = ? WHERE id = ?").bind(String(b.note || "").slice(0, 500), dev.id).run();
    return json({ ok: true });
  },

  // своя ссылка на телепрограмму (EPG). Приложение подхватит её при следующей проверке (до 5 минут)
  async "POST epg"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    const epg = String(b.epg || "").trim();
    if (epg && !/^https?:\/\//i.test(epg)) return json({ error: "Ссылка на EPG должна начинаться с http:// или https://" }, 400);
    await env.SQL.prepare("UPDATE devices SET epg = ? WHERE id = ?").bind(epg.slice(0, 1000), dev.id).run();
    return json({ ok: true });
  },

  // конструктор: какие группы скрыть у клиента (приложение перекачает плейлист и уберёт их)
  async "POST hidden"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    const hidden = Array.isArray(b.hidden) ? b.hidden.map((g) => String(g).slice(0, 200)).slice(0, 5000) : [];
    await env.SQL.prepare("UPDATE devices SET hidden = ?, updated = ? WHERE id = ?").bind(JSON.stringify(hidden), Date.now(), dev.id).run();
    return json({ ok: true });
  },

  // панель пересчитала каналы у клиента, у которого их число ещё не известно (перенесённые старые записи)
  async "POST summary"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    await env.SQL.prepare("UPDATE devices SET channels = ?, group_list = ?, epg_auto = ?, archive = ? WHERE id = ?")
      .bind(num(b.channels), groupsJson(b.groups), String(b.epgAuto || "").slice(0, 1000), num(b.archive), dev.id).run();
    return json({ ok: true });
  },

  async "POST clear"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    await env.DB.delete("m3u:" + dev.id);
    await env.SQL.prepare(`UPDATE devices SET kind = '', url = '', file_name = '', channels = 0, group_list = '[]', hidden = '[]',
        epg = '', epg_auto = '', archive = 0, updated = ? WHERE id = ?`).bind(Date.now(), dev.id).run();
    return json({ ok: true });
  },

  async "POST delete"(req, env) {
    const b = await req.json().catch(() => ({}));
    const dev = await byCode(env, b.code);
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    await env.DB.delete("m3u:" + dev.id);
    await env.SQL.batch([
      env.SQL.prepare("DELETE FROM devices WHERE id = ?").bind(dev.id),
      env.SQL.prepare("DELETE FROM views WHERE device = ?").bind(dev.id),
    ]);
    return json({ ok: true });
  },

  // перенести плейлист, примечание и скрытые группы на новый код (например, после сброса телевизора)
  async "POST move"(req, env) {
    const b = await req.json().catch(() => ({}));
    const from = await byCode(env, b.code);
    const to = await byCode(env, b.to);
    if (!from) return json({ error: "Клиент не найден" }, 404);
    if (!to) return json({ error: "Новый код не найден. Откройте приложение на новом устройстве и введите код с его экрана." }, 404);
    if (to.id === from.id) return json({ error: "Это тот же самый код" }, 400);
    if (from.kind === "file") {
      const data = await env.DB.get("m3u:" + from.id, "arrayBuffer");
      if (data) await env.DB.put("m3u:" + to.id, data);
    }
    await env.SQL.batch([
      env.SQL.prepare(`UPDATE devices SET note = ?, kind = ?, url = ?, file_name = ?, channels = ?, group_list = ?, hidden = ?,
          epg = ?, epg_auto = ?, archive = ?, assigned = ?, updated = ? WHERE id = ?`)
        .bind(from.note, from.kind, from.url, from.file_name, from.channels, from.group_list, from.hidden,
          from.epg || "", from.epg_auto || "", from.archive || 0, from.assigned || Date.now(), Date.now(), to.id),
      env.SQL.prepare("DELETE FROM devices WHERE id = ?").bind(from.id),
      // история просмотров переходит вместе с клиентом
      env.SQL.prepare("UPDATE OR IGNORE views SET device = ? WHERE device = ?").bind(to.id, from.id),
      env.SQL.prepare("DELETE FROM views WHERE device = ?").bind(from.id),
    ]);
    await env.DB.delete("m3u:" + from.id);
    return json({ ok: true });
  },

  async "GET m3u"(req, env, url) {
    const dev = await byCode(env, url.searchParams.get("code"));
    if (!dev) return json({ error: "Клиент не найден" }, 404);
    const body = await env.DB.get("m3u:" + dev.id, "stream");
    if (!body) return json({ error: "У клиента нет файла плейлиста" }, 404);
    const name = dev.file_name || "playlist-" + dev.code + ".m3u";
    return new Response(body, { headers: { "content-type": "audio/x-mpegurl; charset=utf-8",
      "content-disposition": "attachment; filename*=UTF-8''" + encodeURIComponent(name), "cache-control": "no-store" } });
  },

  async "GET fetch"(req, env, url) {
    const link = url.searchParams.get("url") || "";
    if (!/^https?:\/\//i.test(link)) return json({ error: "Ссылка должна начинаться с http:// или https://" }, 400);
    let r;
    try {
      r = await fetch(link, { redirect: "follow", headers: { "user-agent": "Mozilla/5.0 (Pro-TV admin)" } });
    } catch (e) {
      return json({ error: "Не удалось открыть ссылку: " + ((e && e.message) || e) }, 502);
    }
    if (!r.ok) return json({ error: "Сайт с плейлистом ответил ошибкой " + r.status }, 502);
    const len = Number(r.headers.get("content-length") || 0);
    if (len > MAX_M3U) return json({ error: "Плейлист по ссылке больше 20 МБ" }, 400);
    return new Response(r.body, { headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" } });
  },

  async "GET status"(req, env) {
    const now = Date.now();
    // проверка «прямо сейчас»
    const live = await probe(env);
    const [days, last, recent, incidents, since] = await env.SQL.batch([
      env.SQL.prepare("SELECT day, total, ok, d1_ok AS d1, kv_ok AS kv FROM days WHERE day >= ? ORDER BY day").bind(dayKey(now - 89 * DAY)),
      env.SQL.prepare("SELECT ts, ok, d1, kv, d1_ms, kv_ms FROM checks ORDER BY ts DESC LIMIT 1"),
      env.SQL.prepare("SELECT count(*) AS n, coalesce(sum(ok), 0) AS ok, avg(d1_ms) AS d1ms, avg(kv_ms) AS kvms FROM checks WHERE ts > ?").bind(now - DAY),
      env.SQL.prepare("SELECT ts, d1, kv FROM checks WHERE ok = 0 AND ts > ? ORDER BY ts DESC LIMIT 20").bind(now - 30 * DAY),
      env.SQL.prepare("SELECT v FROM meta WHERE k = 'first_check'"),
    ]);
    return json({
      now, live, days: days.results, last: last.results[0] || null, day: recent.results[0],
      incidents: incidents.results, since: since.results[0] ? Number(since.results[0].v) : null,
      interval: 5 * MIN,
    });
  },
};

// ---------- проверка здоровья (раз в 5 минут) ----------

async function probe(env) {
  let d1 = 0, kv = 0, d1ms = 0, kvms = 0;
  let t = Date.now();
  try { await env.SQL.prepare("SELECT count(*) FROM devices").first(); d1 = 1; } catch {}
  d1ms = Date.now() - t;
  t = Date.now();
  try { await env.DB.get("health"); kv = 1; } catch {}
  kvms = Date.now() - t;
  return { ok: d1 && kv ? 1 : 0, d1, kv, d1ms, kvms };
}

async function healthCheck(env, when) {
  const ts = Math.floor(when / MIN) * MIN;
  const p = await probe(env);
  const day = dayKey(ts);
  await env.SQL.batch([
    env.SQL.prepare("INSERT OR REPLACE INTO checks (ts, ok, d1, kv, d1_ms, kv_ms) VALUES (?, ?, ?, ?, ?, ?)").bind(ts, p.ok, p.d1, p.kv, p.d1ms, p.kvms),
    env.SQL.prepare(`INSERT INTO days (day, total, ok, d1_ok, kv_ok) VALUES (?, 1, ?, ?, ?)
      ON CONFLICT(day) DO UPDATE SET total = total + 1, ok = ok + excluded.ok, d1_ok = d1_ok + excluded.d1_ok, kv_ok = kv_ok + excluded.kv_ok`)
      .bind(day, p.ok, p.d1, p.kv),
    env.SQL.prepare("INSERT OR IGNORE INTO meta (k, v) VALUES ('first_check', ?)").bind(String(ts)),
  ]);
  // раз в сутки (первая проверка после полуночи UTC) — убрать данные старше 90 дней
  if (ts % DAY < 5 * MIN) {
    await env.SQL.batch([
      env.SQL.prepare("DELETE FROM checks WHERE ts < ?").bind(ts - 90 * DAY),
      env.SQL.prepare("DELETE FROM days WHERE day < ?").bind(dayKey(ts - 90 * DAY)),
      env.SQL.prepare("DELETE FROM views WHERE start < ?").bind(ts - 91 * DAY),
      env.SQL.prepare("DELETE FROM key_tries WHERE ts < ?").bind(ts - DAY),
      env.SQL.prepare("DELETE FROM access_keys WHERE expires < ?").bind(ts - 30 * DAY), // месяц видно, кто подключился
    ]);
  }
  await migrateKv(env);
}

// ---------- перенос старых записей из KV (версия 0.2) ----------

async function migrateKv(env) {
  const done = await env.SQL.prepare("SELECT v FROM meta WHERE k = 'kv_migrated'").first();
  if (done) return;
  let cursor;
  do {
    const page = await env.DB.list({ prefix: "dev:", cursor });
    for (const k of page.keys) await importKv(env, k.name.slice(4));
    cursor = page.list_complete ? undefined : page.cursor;
  } while (cursor);
  await env.SQL.prepare("INSERT OR REPLACE INTO meta (k, v) VALUES ('kv_migrated', ?)").bind(String(Date.now())).run();
}

async function importKv(env, id) {
  const d = await env.DB.get("dev:" + id, "json");
  if (!d || !CODE_RE.test(String(d.code))) return null;
  const kind = d.hasM3u ? "file" : d.url ? "url" : "";
  await env.SQL.prepare(`INSERT OR IGNORE INTO devices (id, code, note, kind, url, created, assigned, updated, seen)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`)
    .bind(id, String(d.code), String(d.name || ""), kind, kind === "url" ? d.url : "", d.created || Date.now(),
      kind ? d.updated || 0 : 0, d.updated || 0, d.seen || 0).run();
  return env.SQL.prepare("SELECT * FROM devices WHERE id = ?").bind(id).first();
}

// ---------- помощники ----------

async function getDevice(env, id) {
  const row = await env.SQL.prepare("SELECT * FROM devices WHERE id = ?").bind(id).first();
  if (row) return row;
  // устройство из старой версии сервера, ещё не перенесённое в D1
  const done = await env.SQL.prepare("SELECT v FROM meta WHERE k = 'kv_migrated'").first();
  return done ? null : importKv(env, id);
}

async function byCode(env, code) {
  code = cleanCode(code);
  if (!CODE_RE.test(code)) return null;
  return env.SQL.prepare("SELECT * FROM devices WHERE code = ?").bind(code).first();
}

const cleanCode = (c) => String(c || "").replace(/\D/g, "");
const num = (n) => Math.max(0, Math.min(1e7, Math.floor(Number(n) || 0)));
const dayKey = (t) => new Date(t).toISOString().slice(0, 10);
function parse(s, def) { try { return JSON.parse(s); } catch { return def; } }
function groupsJson(g) {
  if (!Array.isArray(g)) return "[]";
  return JSON.stringify(g.slice(0, 5000).map((x) => [String((x && x[0]) || "").slice(0, 200), num(x && x[1])]));
}

// случайные 6 цифр (первая — не ноль)
function randomCode() { return String((crypto.getRandomValues(new Uint32Array(1))[0] % 900000) + 100000); }

// секретный ключ устройства: 32 случайных байта
function newToken() {
  return [...crypto.getRandomValues(new Uint8Array(32))].map((b) => b.toString(16).padStart(2, "0")).join("");
}
async function sha256(s) {
  const h = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(h)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * Пакет и версия из APK: APK — это zip, в нём двоичный AndroidManifest.xml.
 * Читаем атрибуты package, versionCode, versionName корневого тега <manifest>.
 */
async function apkInfo(buf) {
  const u8 = new Uint8Array(buf), dv = new DataView(buf);
  // конец zip: запись «конец центрального каталога» (сигнатура 0x06054b50)
  let eocd = -1;
  for (let i = u8.length - 22; i >= Math.max(0, u8.length - 65557); i--) if (dv.getUint32(i, true) === 0x06054b50) { eocd = i; break; }
  if (eocd < 0) throw new Error("не zip-архив");
  const count = dv.getUint16(eocd + 10, true);
  let p = dv.getUint32(eocd + 16, true);
  let entry = null;
  for (let i = 0; i < count; i++) {
    if (dv.getUint32(p, true) !== 0x02014b50) throw new Error("повреждён каталог архива");
    const method = dv.getUint16(p + 10, true), csize = dv.getUint32(p + 20, true);
    const nlen = dv.getUint16(p + 28, true), xlen = dv.getUint16(p + 30, true), clen = dv.getUint16(p + 32, true);
    const local = dv.getUint32(p + 42, true);
    const name = new TextDecoder().decode(u8.subarray(p + 46, p + 46 + nlen));
    if (name === "AndroidManifest.xml") { entry = { method, csize, local }; break; }
    p += 46 + nlen + xlen + clen;
  }
  if (!entry) throw new Error("нет AndroidManifest.xml");
  const lh = entry.local;
  const start = lh + 30 + dv.getUint16(lh + 26, true) + dv.getUint16(lh + 28, true);
  let xml = u8.subarray(start, start + entry.csize);
  if (entry.method === 8) {
    const ds = new Blob([xml]).stream().pipeThrough(new DecompressionStream("deflate-raw"));
    xml = new Uint8Array(await new Response(ds).arrayBuffer());
  } else if (entry.method !== 0) throw new Error("неизвестное сжатие");
  return axmlManifest(xml);
}

function axmlManifest(x) {
  const dv = new DataView(x.buffer, x.byteOffset, x.byteLength);
  let strings = [];
  let p = 8; // после заголовка файла
  while (p + 8 <= x.length) {
    const type = dv.getUint16(p, true), hsize = dv.getUint16(p + 2, true), size = dv.getUint32(p + 4, true);
    if (!size) break;
    if (type === 0x0001) { // таблица строк
      const n = dv.getUint32(p + 8, true), utf8 = (dv.getUint32(p + 16, true) & 0x100) !== 0, sstart = dv.getUint32(p + 20, true);
      strings = [];
      for (let i = 0; i < n; i++) {
        let o = p + sstart + dv.getUint32(p + hsize + i * 4, true);
        if (utf8) {
          o += x[o] & 0x80 ? 2 : 1; // длина в символах
          let len = x[o]; if (len & 0x80) { len = ((len & 0x7f) << 8) | x[o + 1]; o += 2; } else o += 1;
          strings.push(new TextDecoder().decode(x.subarray(o, o + len)));
        } else {
          let len = dv.getUint16(o, true); if (len & 0x8000) { len = ((len & 0x7fff) << 16) | dv.getUint16(o + 2, true); o += 4; } else o += 2;
          let s = ""; for (let k = 0; k < len; k++) s += String.fromCharCode(dv.getUint16(o + k * 2, true));
          strings.push(s);
        }
      }
    } else if (type === 0x0102) { // начало тега
      const ext = p + hsize;
      if (strings[dv.getUint32(ext + 4, true)] === "manifest") {
        const astart = dv.getUint16(ext + 8, true), asize = dv.getUint16(ext + 10, true), acount = dv.getUint16(ext + 12, true);
        const out = { package: "", code: 0, name: "" };
        for (let i = 0; i < acount; i++) {
          const a = ext + astart + i * asize;
          const name = strings[dv.getUint32(a + 4, true)];
          const raw = dv.getUint32(a + 8, true), vtype = x[a + 15], data = dv.getUint32(a + 16, true);
          const str = raw !== 0xffffffff ? strings[raw] : vtype === 0x03 ? strings[data] : String(data);
          if (name === "package") out.package = str;
          else if (name === "versionCode") out.code = vtype >= 0x10 && vtype <= 0x1f ? data : Number(str) || 0;
          else if (name === "versionName") out.name = str;
        }
        return out;
      }
    }
    p += size;
  }
  throw new Error("тег manifest не найден");
}

function ip(req) { return req.headers.get("cf-connecting-ip") || "local"; }
function decode(s) { try { return decodeURIComponent(s); } catch { return ""; } }
async function allowed(limiter, key) {
  if (!limiter) return true; // счётчик не подключён — не блокируем
  const { success } = await limiter.limit({ key });
  return success;
}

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
  return { "access-control-allow-origin": "*", "access-control-allow-headers": "content-type, authorization, x-admin-login, x-device-token", "access-control-allow-methods": "GET, POST, OPTIONS" };
}
function json(o, status = 200) {
  return new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", ...cors() } });
}
function html(s) {
  return new Response(s, { headers: { "content-type": "text/html; charset=utf-8", "x-robots-tag": "noindex", "cache-control": "no-store" } });
}
