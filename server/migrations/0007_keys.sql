-- Ключи подключения: 6 цифр, в которых уже есть плейлист. Клиент вводит ключ в приложении — каналы появляются сразу.
-- Файл плейлиста ключа (kind = 'file') лежит в KV: k3u:<fid>, сам удаляется через 8 дней.
CREATE TABLE IF NOT EXISTS access_keys (
  key         TEXT PRIMARY KEY,           -- 6 цифр
  note        TEXT NOT NULL DEFAULT '',   -- примечание, перейдёт клиенту
  kind        TEXT NOT NULL,              -- 'url' | 'file'
  url         TEXT NOT NULL DEFAULT '',
  fid         TEXT NOT NULL DEFAULT '',
  file_name   TEXT NOT NULL DEFAULT '',
  channels    INTEGER NOT NULL DEFAULT 0,
  group_list  TEXT NOT NULL DEFAULT '[]',
  epg         TEXT NOT NULL DEFAULT '',
  epg_auto    TEXT NOT NULL DEFAULT '',
  archive     INTEGER NOT NULL DEFAULT 0,
  created     INTEGER NOT NULL,
  expires     INTEGER NOT NULL,           -- до какого времени действует
  max_uses    INTEGER NOT NULL DEFAULT 1, -- сколько раз можно ввести, 0 — без ограничения (пока не истёк)
  uses        INTEGER NOT NULL DEFAULT 0,
  used_by     TEXT NOT NULL DEFAULT '[]'  -- [{id, code, ts}, ...] — кто подключился
);

-- Неудачные попытки ввода ключа (защита от подбора), хранятся сутки
CREATE TABLE IF NOT EXISTS key_tries (
  ts     INTEGER NOT NULL,
  ip     TEXT NOT NULL,
  device TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS key_tries_ts ON key_tries(ts);
