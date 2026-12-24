idf_component_register(
    SRCS "src/gov_port_esp32.cpp" "src/WifiManager.cpp" "src/gov_identity_nvs.cpp"
    INCLUDE_DIRS "include"
    PRIV_INCLUDE_DIRS "src"
    REQUIRES governance_core
    PRIV_REQUIRES
        mqtt
        nvs_flash
        esp_wifi
        esp_event
        esp_netif
        esp_http_client
        esp_https_ota
        esp_timer
        app_update
        esp_partition
        mbedtls
        driver
)
