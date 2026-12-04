# The following five lines of boilerplate have to be in your project's
# CMakeLists in this exact order for cmake to work correctly
cmake_minimum_required(VERSION 3.16)

include($ENV{IDF_PATH}/tools/cmake/project.cmake)

# Portable core when its folder exists; -DGOV_LEGACY_CORE=1 (or no portable/) builds on the old governance_core
if(GOV_LEGACY_CORE OR NOT EXISTS "${CMAKE_CURRENT_LIST_DIR}/../portable/governance_core")
    set(EXTRA_COMPONENT_DIRS "../governance_core" "../gov_plugins")
else()
    set(EXTRA_COMPONENT_DIRS "../portable/governance_core" "../portable/gov_port_esp32" "../gov_plugins")
endif()

# "Trim" the build. Include the minimal set of components, main, and anything it depends on.
idf_build_set_property(MINIMAL_BUILD ON)
project(GOVERNANCE_FIRMWARE)
