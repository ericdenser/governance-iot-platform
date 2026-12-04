# ESP-IDF build of the portable core. The sources use only gov_port.h;
# the port component supplies the hardware side and governance_core_init().
file(GLOB srcs "${CMAKE_CURRENT_LIST_DIR}/src/*.cpp")

idf_component_register(
    SRCS ${srcs}
    INCLUDE_DIRS "include"
    PRIV_INCLUDE_DIRS "src"
    REQUIRES
        json
        nanopb
        device_status
        device_error
        device_telemetry
    PRIV_REQUIRES gov_port_esp32
)
