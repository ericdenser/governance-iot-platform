# Igual nas duas branches: main (mTLS) tem CryptoManager, alt/oauth2-jwt tem AuthManager
file(GLOB srcs
    "${CMAKE_CURRENT_LIST_DIR}/main.cpp"
    "${CMAKE_CURRENT_LIST_DIR}/src/*.cpp"
    "${CMAKE_CURRENT_LIST_DIR}/src/*.c")

# Reconfigura quando entra/sai arquivo do src/ (troca de branch)
if(NOT CMAKE_SCRIPT_MODE_FILE)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${CMAKE_CURRENT_LIST_DIR}/src")
endif()

set(embed "")
if(EXISTS "${CMAKE_CURRENT_LIST_DIR}/src/CryptoManager.cpp")
    set(embed "rootCA.crt")
endif()

idf_component_register(
    SRCS ${srcs}
    EMBED_TXTFILES ${embed}
    INCLUDE_DIRS
        "."
        "src"
    REQUIRES
        mqtt
        driver
        mdns
        nvs_flash
        esp_wifi
        esp_event
        esp_http_client
        esp_timer
        mbedtls
        app_update
        json
        esp_partition
        esp_http_server
        esp_https_ota
        nanopb
        device_status
        device_error
)