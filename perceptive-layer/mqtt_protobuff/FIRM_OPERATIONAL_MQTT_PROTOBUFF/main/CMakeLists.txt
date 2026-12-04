set(srcs "main.cpp")

if(CONFIG_GOV_LCD_ENABLED)
    list(APPEND srcs
        "src/lcd.cpp"
        "src/ui_common.cpp"
        "src/ui_boot.cpp"
        "src/ui_log.cpp"
        "src/ui_dashboard.cpp"
        "src/ui_status.cpp"
        "src/LogCapture.cpp"
        "src/Button.cpp"
    )
endif()

idf_component_register(
    SRCS ${srcs}
    INCLUDE_DIRS
        "."
        "src"
    REQUIRES
        governance_core
        gov_sensor_bmp280
        gov_sensor_mq135
        gov_sensor_gps
        gov_sensor_ds3231
        gov_sensor_battery
        gov_sensor_chip_temp
        gov_sensor_flow
        gov_sensor_aht25
        gov_sensor_env
        driver
        esp_wifi
        esp_lcd
        nvs_flash
        esp_netif
        esp_timer
)
