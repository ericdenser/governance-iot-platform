# Igual nas duas branches: main (mTLS) tem CryptoManager, alt/oauth2-jwt tem AuthManager
file(GLOB srcs
    "${CMAKE_CURRENT_LIST_DIR}/main.cpp"
    "${CMAKE_CURRENT_LIST_DIR}/src/*.cpp"
    "${CMAKE_CURRENT_LIST_DIR}/src/*.c")

# Reconfigura quando entra/sai arquivo do src/ (troca de branch)
if(NOT CMAKE_SCRIPT_MODE_FILE)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${CMAKE_CURRENT_LIST_DIR}/src")
endif()

# Identity copy (gov_id), the same code the operational core uses
set(identity_inc "")
set(portable "${CMAKE_CURRENT_LIST_DIR}/../../portable")
if(EXISTS "${portable}/governance_core/src/gov_identity.cpp")
    list(APPEND srcs
        "${portable}/governance_core/src/gov_identity.cpp"
        "${portable}/gov_port_esp32/src/gov_identity_nvs.cpp")
    set(identity_inc "${portable}/governance_core/include" "${portable}/gov_port_esp32/include")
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
    PRIV_INCLUDE_DIRS ${identity_inc}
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