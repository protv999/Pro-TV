-- История просмотров (версия 0.7.0). Для базы, созданной раньше, выполнить один раз:
--   node node_modules\wrangler\bin\wrangler.js d1 execute pro-tv --remote --file migrations/0003_views.sql
CREATE TABLE IF NOT EXISTS views (
  device  TEXT NOT NULL,              -- id устройства
  start   INTEGER NOT NULL,           -- начало просмотра по часам устройства
  dur     INTEGER NOT NULL,           -- сколько смотрел, секунд
  channel TEXT NOT NULL,
  skew    INTEGER NOT NULL DEFAULT 0, -- поправка часов устройства (мс): настоящее время = start + skew
  PRIMARY KEY (device, start)
);
CREATE INDEX IF NOT EXISTS views_start ON views(start);
