# SPDX-License-Identifier: MIT
# Reusable PhoneDSH open-device-v1 ESP-IDF component (ESP-IDF v5.5+ and v6.x).
# Board-agnostic: supports both no-PSRAM targets (e.g. ESP32-C3) and PSRAM targets (e.g. ESP32-S3/S31).

if(IDF_VERSION_MAJOR LESS 6)
    set(_pdsh_json_req json)
else()
    set(_pdsh_json_req espressif__cjson)
endif()

idf_component_register(
    SRCS
        "src/pdsh_open_device_identity.cc"
        "src/pdsh_open_device_server.cc"
    INCLUDE_DIRS
        "include"
    REQUIRES
        esp_http_server
        esp_https_server
        mbedtls
        nvs_flash
        ${_pdsh_json_req}
    PRIV_REQUIRES
        esp_hw_support
        esp_netif
        espressif__mdns
)
