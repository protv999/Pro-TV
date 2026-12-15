// Страница админ-панели Pro-TV. Пароль хранится только в памяти вкладки (sessionStorage).
export const ADMIN_HTML = `<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex">
<title>Pro-TV · Админ-панель</title>
<style>
  :root { --bg:#0b1020; --card:#141b31; --line:#26304f; --text:#e8ecf6; --muted:#8e98b5; --accent:#3d7bff; --ok:#2fbf71; --bad:#e5484d; }
  * { box-sizing: border-box; }
  body { margin:0; font:15px/1.45 system-ui, -apple-system, Segoe UI, Roboto, sans-serif; background:var(--bg); color:var(--text); }
  header { display:flex; align-items:center; justify-content:space-between; padding:16px 24px; border-bottom:1px solid var(--line); }
  h1 { font-size:20px; margin:0; } h2 { font-size:17px; margin:0 0 12px; }
  main { max-width:1000px; margin:0 auto; padding:24px; display:grid; gap:20px; }
  .card { background:var(--card); border:1px solid var(--line); border-radius:12px; padding:20px; }
  label { display:block; font-size:13px; color:var(--muted); margin:12px 0 4px; }
  input[type=text], input[type=password], input[type=url] { width:100%; padding:10px 12px; border-radius:8px; border:1px solid var(--line); background:#0e1427; color:var(--text); font-size:15px; }
  input.code { font-size:26px; letter-spacing:8px; text-align:center; max-width:240px; font-variant-numeric:tabular-nums; }
  button { padding:10px 16px; border-radius:8px; border:0; background:var(--accent); color:#fff; font-size:15px; cursor:pointer; }
  button.ghost { background:transparent; border:1px solid var(--line); color:var(--text); }
  button.danger { background:transparent; border:1px solid var(--bad); color:var(--bad); }
  button:disabled { opacity:.5; cursor:default; }
  .row { display:flex; gap:10px; flex-wrap:wrap; align-items:center; margin-top:14px; }
  .tabs { display:flex; gap:6px; margin-top:12px; }
  .tabs button { background:transparent; border:1px solid var(--line); color:var(--muted); padding:6px 12px; font-size:14px; }
  .tabs button.on { background:var(--accent); border-color:var(--accent); color:#fff; }
  .msg { margin-top:12px; font-size:14px; min-height:20px; } .msg.ok { color:var(--ok); } .msg.bad { color:var(--bad); }
  table { width:100%; border-collapse:collapse; font-size:14px; }
  th, td { text-align:left; padding:10px 8px; border-bottom:1px solid var(--line); vertical-align:top; }
  th { color:var(--muted); font-weight:500; }
  td.c { font-variant-numeric:tabular-nums; font-weight:600; letter-spacing:2px; }
  .pl { color:var(--muted); word-break:break-all; max-width:340px; }
  .badge { display:inline-block; padding:2px 8px; border-radius:99px; font-size:12px; }
  .badge.on { background:rgba(47,191,113,.15); color:var(--ok); } .badge.off { background:rgba(142,152,181,.15); color:var(--muted); }
  .hidden { display:none; }
  #login { max-width:380px; margin:80px auto; }
</style>
</head>
<body>
<section id="login" class="card">
  <h2>Вход в админ-панель</h2>
  <label for="pw">Пароль</label>
  <input id="pw" type="password" autocomplete="current-password">
  <div class="row"><button id="enter">Войти</button></div>
  <div id="loginMsg" class="msg bad"></div>
</section>

<div id="app" class="hidden">
  <header><h1>Pro-TV · Админ-панель</h1><button class="ghost" id="logout">Выйти</button></header>
  <main>
    <section class="card">
      <h2>Подключить плейлист к устройству</h2>
      <label for="code">Код с экрана телевизора (6 цифр)</label>
      <input id="code" class="code" type="text" inputmode="numeric" maxlength="7" placeholder="000000">
      <label for="name">Название устройства (необязательно)</label>
      <input id="name" type="text" maxlength="80" placeholder="Например: ТВ в зале">
      <div class="tabs"><button id="tUrl" class="on">Ссылка на M3U / M3U8</button><button id="tFile">Файл M3U / M3U8</button></div>
      <div id="pUrl"><label for="url">Ссылка на плейлист</label><input id="url" type="url" placeholder="https://..."></div>
      <div id="pFile" class="hidden"><label for="file">Файл плейлиста</label><input id="file" type="file" accept=".m3u,.m3u8,audio/x-mpegurl,application/vnd.apple.mpegurl,text/plain"></div>
      <div class="row"><button id="send">Отправить на устройство</button></div>
      <div id="sendMsg" class="msg"></div>
    </section>

    <section class="card">
      <div class="row" style="justify-content:space-between;margin-top:0"><h2 style="margin:0">Устройства</h2><button class="ghost" id="reload">Обновить</button></div>
      <div style="overflow-x:auto;margin-top:12px">
        <table>
          <thead><tr><th>Код</th><th>Название</th><th>Плейлист</th><th>В сети</th><th></th></tr></thead>
          <tbody id="list"><tr><td colspan="5">Загрузка…</td></tr></tbody>
        </table>
      </div>
    </section>
  </main>
</div>

<script>
const $ = (id) => document.getElementById(id);
let pw = sessionStorage.getItem("ptv_pw") || "";
let mode = "url";

async function api(path, body) {
  const r = await fetch(path, {
    method: body ? "POST" : "GET",
    headers: { "authorization": "Bearer " + pw, ...(body ? { "content-type": "application/json" } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  const d = await r.json().catch(() => ({}));
  if (r.status === 401) { logout(); throw new Error(d.error || "Неверный пароль"); }
  if (!r.ok) throw new Error(d.error || ("Ошибка " + r.status));
  return d;
}

function when(t) {
  if (!t) return "—";
  const s = (Date.now() - t) / 1000;
  if (s < 900) return "сейчас";
  if (s < 3600) return Math.round(s / 60) + " мин назад";
  if (s < 86400) return Math.round(s / 3600) + " ч назад";
  return new Date(t).toLocaleDateString("ru-RU");
}
function esc(s) { return String(s).replace(/[&<>"']/g, (c) => ({ "&":"&amp;", "<":"&lt;", ">":"&gt;", '"':"&quot;", "'":"&#39;" }[c])); }

async function load() {
  try {
    const d = await api("/api/admin/devices");
    const rows = d.devices.map((x) => {
      const pl = x.hasM3u ? "Файл загружен" : (x.url || "");
      const st = (x.hasM3u || x.url) ? '<span class="badge on">подключён</span>' : '<span class="badge off">ждёт плейлист</span>';
      return '<tr><td class="c">' + esc(x.code) + '</td><td>' + esc(x.name || "—") + '<br>' + st + '</td><td class="pl">' + esc(pl || "—") +
        '</td><td>' + when(x.seen) + '</td><td><div class="row" style="margin:0">' +
        '<button class="ghost" data-pick="' + esc(x.code) + '">Выбрать</button>' +
        '<button class="ghost" data-clear="' + esc(x.code) + '">Отключить</button>' +
        '<button class="danger" data-del="' + esc(x.code) + '">Удалить</button></div></td></tr>';
    });
    $("list").innerHTML = rows.join("") || '<tr><td colspan="5">Пока нет устройств. Запустите приложение на ТВ — появится код.</td></tr>';
  } catch (e) { $("list").innerHTML = '<tr><td colspan="5">' + esc(e.message) + '</td></tr>'; }
}

function show() { $("login").classList.add("hidden"); $("app").classList.remove("hidden"); load(); }
function logout() { pw = ""; sessionStorage.removeItem("ptv_pw"); $("app").classList.add("hidden"); $("login").classList.remove("hidden"); }

$("enter").onclick = async () => {
  pw = $("pw").value;
  sessionStorage.setItem("ptv_pw", pw);
  try { await api("/api/admin/devices"); $("loginMsg").textContent = ""; show(); }
  catch (e) { $("loginMsg").textContent = e.message; }
};
$("pw").onkeydown = (e) => { if (e.key === "Enter") $("enter").click(); };
$("logout").onclick = logout;
$("reload").onclick = load;
$("code").oninput = () => { $("code").value = $("code").value.replace(/\\D/g, "").slice(0, 6); };
$("tUrl").onclick = () => { mode = "url"; $("tUrl").classList.add("on"); $("tFile").classList.remove("on"); $("pUrl").classList.remove("hidden"); $("pFile").classList.add("hidden"); };
$("tFile").onclick = () => { mode = "file"; $("tFile").classList.add("on"); $("tUrl").classList.remove("on"); $("pFile").classList.remove("hidden"); $("pUrl").classList.add("hidden"); };

$("send").onclick = async () => {
  const msg = $("sendMsg");
  msg.className = "msg"; msg.textContent = "Отправляю…";
  const body = { code: $("code").value, name: $("name").value.trim() };
  try {
    if (body.code.length !== 6) throw new Error("Введите 6 цифр кода");
    if (mode === "url") {
      body.url = $("url").value.trim();
      if (!body.url) throw new Error("Вставьте ссылку на плейлист");
    } else {
      const f = $("file").files[0];
      if (!f) throw new Error("Выберите файл плейлиста");
      body.m3u = await f.text();
    }
    $("send").disabled = true;
    await api("/api/admin/assign", body);
    msg.className = "msg ok"; msg.textContent = "Готово! Плейлист появится на телевизоре через несколько секунд.";
    load();
  } catch (e) { msg.className = "msg bad"; msg.textContent = e.message; }
  finally { $("send").disabled = false; }
};

$("list").onclick = async (e) => {
  const b = e.target.closest("button"); if (!b) return;
  try {
    if (b.dataset.pick) { $("code").value = b.dataset.pick; $("code").focus(); window.scrollTo({ top: 0, behavior: "smooth" }); return; }
    if (b.dataset.clear) { if (!confirm("Отключить плейлист у устройства " + b.dataset.clear + "?")) return; await api("/api/admin/clear", { code: b.dataset.clear }); }
    if (b.dataset.del) { if (!confirm("Удалить устройство " + b.dataset.del + "? Приложение получит новый код.")) return; await api("/api/admin/delete", { code: b.dataset.del }); }
    load();
  } catch (err) { alert(err.message); }
};

if (pw) api("/api/admin/devices").then(show).catch(() => {});
</script>
</body>
</html>`;
