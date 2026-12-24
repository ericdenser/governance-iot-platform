-- The portable core on ESP-IDF boards can move to another platform address by command
UPDATE hardware_profiles SET commands = commands || ',PLATFORM_SET' WHERE code = 'ESP32_S3';
