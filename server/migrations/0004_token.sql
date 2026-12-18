-- Секретный ключ устройства (версия 0.8.0). Для базы, созданной раньше, выполнить один раз:
--   node node_modules\wrangler\bin\wrangler.js d1 execute pro-tv --remote --file migrations/0004_token.sql
-- Хранится не сам ключ, а его хеш SHA-256. Пусто — устройство старой версии, ещё без ключа.
ALTER TABLE devices ADD COLUMN token TEXT NOT NULL DEFAULT '';
