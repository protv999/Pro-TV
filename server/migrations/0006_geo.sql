-- Откуда устройство последний раз заходило: IP-адрес, страна (код вроде MD) и город — по данным Cloudflare.
-- Видно только владельцу в админ-панели.
ALTER TABLE devices ADD COLUMN ip TEXT NOT NULL DEFAULT '';
ALTER TABLE devices ADD COLUMN country TEXT NOT NULL DEFAULT '';
ALTER TABLE devices ADD COLUMN city TEXT NOT NULL DEFAULT '';
