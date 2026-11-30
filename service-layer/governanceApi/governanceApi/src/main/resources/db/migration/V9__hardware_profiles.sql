-- Hardware types become data: devices.chip and firmwares.target_chip keep their codes and point here
CREATE TABLE hardware_profiles (
    code                   varchar(32)  PRIMARY KEY,
    label                  varchar(64)  NOT NULL,
    family                 varchar(20)  NOT NULL,
    commands               varchar(128) NOT NULL,
    image_chip_id          integer,
    elf_machine            integer,
    bootloader_offset      integer,
    partition_table_offset integer,
    nvs_offset             integer,
    nvs_size               integer,
    otadata_offset         integer,
    app_offset             integer,
    fs_offset              integer,
    wifi_in_package        boolean      NOT NULL,
    temp_high_c            double precision NOT NULL DEFAULT 70,
    active                 boolean      NOT NULL DEFAULT true,
    created_at             timestamp(6) with time zone NOT NULL DEFAULT now(),
    created_by_actor_id    varchar(36),
    created_by_username    varchar(150)
);

-- The three types the code knew, with the values that were hardcoded
INSERT INTO hardware_profiles (code, label, family, commands, image_chip_id, elf_machine,
        bootloader_offset, partition_table_offset, nvs_offset, nvs_size, otadata_offset, app_offset, fs_offset,
        wifi_in_package) VALUES
    ('ESP32_S3', 'ESP32-S3', 'ESP_IDF', 'UPDATE,REBOOT,DEEP_SLEEP,FIRMWARE_ROLLBACK', 9, NULL,
        0, 32768, 36864, 20480, 57344, 65536, NULL, true),
    ('ESP8266', 'ESP8266', 'ESP8266', 'UPDATE', NULL, NULL,
        NULL, NULL, NULL, NULL, NULL, NULL, 2097152, true),
    ('LINUX_ARM64', 'Linux ARM64', 'LINUX', 'UPDATE,REBOOT,FIRMWARE_ROLLBACK', NULL, 183,
        NULL, NULL, NULL, NULL, NULL, NULL, NULL, false);

ALTER TABLE devices   ALTER COLUMN chip        TYPE varchar(32);
ALTER TABLE firmwares ALTER COLUMN target_chip TYPE varchar(32);

ALTER TABLE devices   ADD CONSTRAINT fk_devices_hardware_profile
    FOREIGN KEY (chip) REFERENCES hardware_profiles (code);
ALTER TABLE firmwares ADD CONSTRAINT fk_firmwares_hardware_profile
    FOREIGN KEY (target_chip) REFERENCES hardware_profiles (code);
