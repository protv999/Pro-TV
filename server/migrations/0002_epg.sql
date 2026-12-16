-- Телепрограмма (EPG) и архив. Для базы, созданной до версии 0.4.0, выполнить один раз:
--   node node_modules\wrangler\bin\wrangler.js d1 execute pro-tv --remote --file migrations/0002_epg.sql
ALTER TABLE devices ADD COLUMN epg TEXT NOT NULL DEFAULT '';
ALTER TABLE devices ADD COLUMN epg_auto TEXT NOT NULL DEFAULT '';
ALTER TABLE devices ADD COLUMN archive INTEGER NOT NULL DEFAULT 0;
