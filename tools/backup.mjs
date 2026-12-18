// Резервная копия «Мой ТВ»: база клиентов, файлы плейлистов, ключ подписи приложения и инструкция.
// Запуск: двойной щелчок по backup.cmd (или: node tools/backup.mjs).
// Копия кладётся в Документы\Pro-TV-backups\<дата>. В ней ПАРОЛИ ключа подписи — не выкладывайте её в открытый доступ.
import { execFileSync } from "node:child_process";
import { mkdirSync, writeFileSync, copyFileSync, existsSync, readFileSync, statSync, readdirSync } from "node:fs";
import { join, dirname } from "node:path";
import { homedir } from "node:os";
import { fileURLToPath } from "node:url";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const SERVER = join(ROOT, "server");
const WRANGLER = join(SERVER, "node_modules", "wrangler", "bin", "wrangler.js");
const HOME = homedir();
const KEYSTORE = join(HOME, "tools", "pro-tv-signing", "pro-tv.keystore");
const GRADLE_PROPS = join(HOME, ".gradle", "gradle.properties");

const d = new Date(), p2 = (n) => String(n).padStart(2, "0");
const stamp = `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}_${p2(d.getHours())}-${p2(d.getMinutes())}`; // местное время
const OUT = join(HOME, "Documents", "Pro-TV-backups", stamp);
mkdirSync(OUT, { recursive: true });

const report = [];
const ok = (t) => { report.push("OK    " + t); console.log("  ✔ " + t); };
const bad = (t) => { report.push("ОШИБКА " + t); console.log("  ✖ " + t); };
const wr = (args, opts = {}) => execFileSync(process.execPath, [WRANGLER, ...args], { cwd: SERVER, maxBuffer: 256 * 1024 * 1024, stdio: ["ignore", "pipe", "pipe"], ...opts });

console.log("\nРезервная копия «Мой ТВ» → " + OUT + "\n");

// 1. База клиентов (Cloudflare D1): коды, примечания, плейлисты-ссылки, группы, история просмотров
try {
  wr(["d1", "export", "pro-tv", "--remote", "--output", join(OUT, "database.sql")]);
  const size = statSync(join(OUT, "database.sql")).size;
  if (size < 100) throw new Error("файл получился пустым");
  const clients = (readFileSync(join(OUT, "database.sql"), "utf8").match(/INSERT INTO "?devices"?/g) || []).length;
  ok(`База клиентов: database.sql (${Math.round(size / 1024)} КБ, клиентов: ${clients})`);
} catch (e) { bad("База клиентов: " + String(e.stderr || e.message).trim().split("\n").pop()); }

// 2. Хранилище KV: плейлисты, загруженные файлом (m3u:<устройство>), и старые записи
try {
  const keys = JSON.parse(wr(["kv", "key", "list", "--binding", "DB", "--remote"]).toString("utf8"));
  const dir = join(OUT, "kv");
  mkdirSync(dir, { recursive: true });
  const index = [];
  for (const k of keys) {
    const data = wr(["kv", "key", "get", k.name, "--binding", "DB", "--remote"]);
    const file = k.name.replace(/[^a-zA-Z0-9_.-]/g, "_") + (k.name.startsWith("m3u:") ? ".m3u" : ".txt");
    writeFileSync(join(dir, file), data);
    index.push({ key: k.name, file });
  }
  writeFileSync(join(dir, "index.json"), JSON.stringify(index, null, 2));
  ok(`Файлы плейлистов и записи KV: папка kv (${keys.length} шт.)`);
} catch (e) { bad("Хранилище KV: " + String(e.stderr || e.message).trim().split("\n").pop()); }

// 3. Ключ подписи приложения и пароли к нему (без них обновления не встанут поверх старой версии)
try {
  const dir = join(OUT, "signing");
  mkdirSync(dir, { recursive: true });
  if (!existsSync(KEYSTORE)) throw new Error("не найден " + KEYSTORE);
  copyFileSync(KEYSTORE, join(dir, "pro-tv.keystore"));
  const props = existsSync(GRADLE_PROPS)
    ? readFileSync(GRADLE_PROPS, "utf8").split(/\r?\n/).filter((l) => /^\s*proTvKey/.test(l)).join("\n") : "";
  if (!props) throw new Error("пароли ключа не найдены в " + GRADLE_PROPS);
  writeFileSync(join(dir, "gradle.properties"), "# Добавить эти строки в " + GRADLE_PROPS + "\n# (путь proTvKeystore поправить, если ключ лежит в другом месте)\n" + props + "\n");
  ok("Ключ подписи и пароли к нему: папка signing");
} catch (e) { bad("Ключ подписи: " + e.message); }

// 4. Настройки сервера (адреса базы и хранилища в Cloudflare)
try {
  copyFileSync(join(SERVER, "wrangler.toml"), join(OUT, "wrangler.toml"));
  ok("Настройки сервера: wrangler.toml");
} catch (e) { bad("wrangler.toml: " + e.message); }

// 5. Инструкция
copyFileSync(join(ROOT, "tools", "ВОССТАНОВЛЕНИЕ.txt"), join(OUT, "ВОССТАНОВЛЕНИЕ.txt"));
writeFileSync(join(OUT, "отчёт.txt"), "Резервная копия от " + new Date().toLocaleString("ru-RU") + "\n\n" + report.join("\n") + "\n");

const all = readdirSync(join(HOME, "Documents", "Pro-TV-backups"));
console.log(`\n${report.some((r) => r.startsWith("ОШИБКА")) ? "Готово С ОШИБКАМИ (см. выше)." : "Готово, всё сохранено."}`);
console.log("Папка: " + OUT);
console.log(`Всего копий: ${all.length}. Скопируйте папку на флешку и в облако (Google Диск / Яндекс Диск).`);
console.log("В ней пароли ключа подписи — никому не отправляйте и не выкладывайте в открытый доступ.\n");
