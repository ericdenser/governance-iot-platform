-- Install packages used to leave the Wi-Fi passwords in the audit log: mask the ones already stored
UPDATE audit_log
SET details = regexp_replace(details, '("wifiPass2?":)"([^"\\]|\\.)*"', '\1"***"', 'g')
WHERE details LIKE '%"wifiPass%';
