-- OTA_PENDING left DeviceStatus; free any device still stuck in it like an abandoned update.
UPDATE devices
SET status = 'ACTIVE', attempted_firmware_version_id = NULL
WHERE status = 'OTA_PENDING';
