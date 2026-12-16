-- Primary and backup Wi-Fi of each device (names only, never passwords)
ALTER TABLE devices ADD COLUMN wifi_ssid   varchar(32);
ALTER TABLE devices ADD COLUMN backup_ssid varchar(32);

-- ESP-IDF boards run the portable core, which handles the backup network
UPDATE hardware_profiles SET commands = commands || ',WIFI_SET,WIFI_SWITCH' WHERE code = 'ESP32_S3';
