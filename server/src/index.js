// Сервер Pro-TV (Cloudflare Workers, бесплатный тариф).
//
// Приложение:
//   POST /api/register  {id}         -> {code}        — устройство получает свой 6-значный код
//   GET  /api/state?id=&v=&m=&w=&ch=  -> {code, ready, url, updated, hidden, epg}
//        v — версия приложения, m — модель, w=1 — сейчас смотрит, ch — какой канал
//   GET  /api/m3u?id=                -> текст плейлиста (если он загружен файлом)
//   POST /api/views  {id, now, views:[[канал, начало, секунд], ...]}  — история просмотров
//
// Админ-панель (/admin) — только с логином ADMIN_LOGIN и паролем ADMIN_PASSWORD (секреты Cloudflare):
//   GET  /api/admin/overview          сводка для главной страницы
//   GET  /api/admin/clients           все клиенты
//   GET  /api/admin/client?code=      один клиент полностью
//   GET  /api/admin/history?code=&days=  история просмотров клиента
//   POST /api/admin/upload?code=      файл плейлиста (тело запроса — сам файл)
//   POST /api/admin/assign            {code, note, kind:'url'|'file', url, fileName, channels, groups, epg, epgAuto, archive}
//   POST /api/admin/note|epg|hidden|summary|clear|delete|move
//   GET  /api/admin/m3u?code=         скачать файл плейлиста клиента
//   GET  /api/admin/fetch?url=        загрузить плейлист по ссылке (чтобы панель посчитала каналы)
//   GET  /api/admin/status            статус сервиса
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
      if (p === "/api/state" && req.method === "GET") return await state(url, env);
      if (p === "/api/m3u" && req.method === "GET") return await m3u(url, env);
      if (p === "/api/views" && req.method === "POST") return await views(req, env);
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
  if (!dev) {
    // новые устройства — не больше 10 в минуту с одного адреса
    if (!(await allowed(env.REG_LIMITER, ip(req)))) return json({ error: "Слишком много запросов. Подождите минуту." }, 429);
    await migrateKv(env); // чтобы новый код не совпал со старым, ещё не перенесённым
    const now = Date.now();
    for (let i = 0; i < 20 && !dev; i++) {
      const code = String((crypto.getRandomValues(new Uint32Array(1))[0] % 900000) + 100000);
      const r = await env.SQL.prepare("INSERT OR IGNORE INTO devices (id, code, created, seen) VALUES (?, ?, ?, ?)")
        .bind(id, code, now, now).run();
      if (r.meta.changes) dev = { code };
      else dev = await getDevice(env, id); // код занят — пробуем другой (или устройство уже создано параллельно)
    }
    if (!dev) throw new Error("не удалось выдать код");
  }
  return json({ code: dev.code });
}

async function state(url, env) {
  const q = url.searchParams;
  const id = q.get("id") || "";
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  const dev = await getDevice(env, id);
  if (!dev) return json({ error: "unknown device" }, 404);

  const now = Date.now();
  const w = q.get("w") === "1" ? 1 : 0;
  const ch = w ? (q.get("ch") || "").slice(0, 120) : "";
  const app = (q.get("v") || "").slice(0, 20);
  const model = (q.get("m") || "").slice(0, 60);
  // записываем не чаще раза в 4 минуты, но сразу — если начал/перестал смотреть или сменил канал
  if (now - dev.seen > 4 * MIN || w !== dev.watching || ch !== dev.channel ||
      (app && app !== dev.app) || (model && model !== dev.model)) {
    await env.SQL.prepare("UPDATE devices SET seen=?, watching=?, channel=?, app=?, model=? WHERE id=?")
      .bind(now, w, ch, app || dev.app, model || dev.model, id).run();
  }
  const ready = dev.kind !== "";
  const playlist = dev.kind === "file" ? new URL("/api/m3u?id=" + id, url.origin).toString() : dev.url;
  return json({ code: dev.code, ready, name: "", url: ready ? playlist : "", updated: dev.updated, hidden: ready ? parse(dev.hidden, []) : [],
    epg: ready ? dev.epg || "" : "" });
}

async function m3u(url, env) {
  const id = url.searchParams.get("id") || "";
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  const body = await env.DB.get("m3u:" + id, "stream");
  if (body == null) return json({ error: "no playlist" }, 404);
  return new Response(body, { headers: { "content-type": "audio/x-mpegurl; charset=utf-8", ...cors() } });
}

// История просмотров. Приложение присылает законченные просмотры и тот, что идёт сейчас
// (его длительность растёт). Ключ — устройство + начало, поэтому повторная отправка не создаёт дублей.
async function views(req, env) {
  const b = await req.json().catch(() => ({}));
  const id = String(b.id || "");
  if (!ID_RE.test(id)) return json({ error: "bad id" }, 400);
  const dev = await env.SQL.prepare("SELECT id FROM devices WHERE id = ?").bind(id).first();
  if (!dev) return json({ error: "unknown device" }, 404);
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
  json_array_length(hidden) AS hiddenGroups, created, assigned, updated, seen, watching, channel, app, model`;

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
        hidden = '[]', epg = ?, epg_auto = ?, archive = ?, assigned = ?, updated = ? WHERE id = ?`)
      .bind(String(b.note ?? dev.note).slice(0, 500), kind, kind === "url" ? link : "", kind === "file" ? String(b.fileName || "").slice(0, 200) : "",
        num(b.channels), groupsJson(b.groups), epg.slice(0, 1000), String(b.epgAuto || "").slice(0, 1000), num(b.archive), now, now, dev.id).run();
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
  return { "access-control-allow-origin": "*", "access-control-allow-headers": "content-type, authorization, x-admin-login", "access-control-allow-methods": "GET, POST, OPTIONS" };
}
function json(o, status = 200) {
  return new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", ...cors() } });
}
function html(s) {
  return new Response(s, { headers: { "content-type": "text/html; charset=utf-8", "x-robots-tag": "noindex", "cache-control": "no-store" } });
}
