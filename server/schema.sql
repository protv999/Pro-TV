-- База данных Pro-TV (Cloudflare D1). Применяется командой:
--   npx wrangler d1 execute pro-tv --remote --file schema.sql
-- Сами плейлисты-файлы лежат в KV (m3u:<id>), здесь — только сведения о клиентах.

CREATE TABLE IF NOT EXISTS devices (
  id          TEXT PRIMARY KEY,           -- постоянный номер устройства (32 hex)
  code        TEXT NOT NULL UNIQUE,       -- 6-значный код
  note        TEXT NOT NULL DEFAULT '',   -- примечание владельца
  kind        TEXT NOT NULL DEFAULT '',   -- '' (нет плейлиста) | 'url' | 'file'
  url         TEXT NOT NULL DEFAULT '',
  file_name   TEXT NOT NULL DEFAULT '',
  channels    INTEGER NOT NULL DEFAULT 0, -- сколько каналов в плейлисте
  group_list  TEXT NOT NULL DEFAULT '[]', -- [[группа, каналов], ...]
  hidden      TEXT NOT NULL DEFAULT '[]', -- скрытые у клиента группы
  created     INTEGER NOT NULL,           -- когда устройство впервые появилось
  assigned    INTEGER NOT NULL DEFAULT 0, -- когда добавлен плейлист
  updated     INTEGER NOT NULL DEFAULT 0, -- когда менялся плейлист/группы (приложение перекачивает)
  seen        INTEGER NOT NULL DEFAULT 0, -- последний раз в сети
  watching    INTEGER NOT NULL DEFAULT 0, -- 1 = смотрит канал
  channel     TEXT NOT NULL DEFAULT '',   -- что смотрит
  app         TEXT NOT NULL DEFAULT '',   -- версия приложения
  model       TEXT NOT NULL DEFAULT '',   -- модель устройства
  epg         TEXT NOT NULL DEFAULT '',   -- своя ссылка на телепрограмму (EPG) от владельца
  epg_auto    TEXT NOT NULL DEFAULT '',   -- ссылка на EPG, вшитая в плейлист (url-tvg)
  archive     INTEGER NOT NULL DEFAULT 0, -- сколько каналов с архивом (catchup)
  token       TEXT NOT NULL DEFAULT '',   -- хеш секретного ключа устройства ('' — старая версия без ключа)
  keyfail     INTEGER NOT NULL DEFAULT 0, -- когда устройство пришло без своего ключа (переустановка), 0 — нет
  ip          TEXT NOT NULL DEFAULT '',   -- откуда последний раз заходило (по данным Cloudflare)
  country     TEXT NOT NULL DEFAULT '',   -- код страны, например MD
  city        TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS devices_seen ON devices(seen);

-- Проверки здоровья сервера (раз в 5 минут), хранятся 90 дней
CREATE TABLE IF NOT EXISTS checks (
  ts     INTEGER PRIMARY KEY,
  ok     INTEGER NOT NULL,
  d1     INTEGER NOT NULL,
  kv     INTEGER NOT NULL,
  d1_ms  INTEGER NOT NULL,
  kv_ms  INTEGER NOT NULL
);

-- Итоги проверок по дням (UTC) — для полосок «аптайм за 90 дней»
CREATE TABLE IF NOT EXISTS days (
  day    TEXT PRIMARY KEY,                -- 2026-12-16
  total  INTEGER NOT NULL DEFAULT 0,
  ok     INTEGER NOT NULL DEFAULT 0,
  d1_ok  INTEGER NOT NULL DEFAULT 0,
  kv_ok  INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL);

-- История просмотров: какой канал, когда и сколько смотрели. Хранится 90 дней
CREATE TABLE IF NOT EXISTS views (
  device  TEXT NOT NULL,              -- id устройства
  start   INTEGER NOT NULL,           -- начало просмотра по часам устройства
  dur     INTEGER NOT NULL,           -- сколько смотрел, секунд
  channel TEXT NOT NULL,
  skew    INTEGER NOT NULL DEFAULT 0, -- поправка часов устройства (мс): настоящее время = start + skew
  PRIMARY KEY (device, start)
);
CREATE INDEX IF NOT EXISTS views_start ON views(start);
