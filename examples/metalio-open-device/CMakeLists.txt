# SPDX-License-Identifier: MIT
# ESP-IDF v5.5+ / v6.x Metalio E-Ink 4 Plus (ESP32-S31) open-device-v1 extension component.
# Delegates identity, TLS/SPKI pinning, mDNS, auth middleware, and MCP JSON-RPC framing
# to the reusable `pdsh_open_device` component (`firmware/components/pdsh_open_device/`).

idf_component_register(
    SRCS
        "src/pdsh_metalio_server.cc"
    INCLUDE_DIRS
        "include"
    REQUIRES
        pdsh_open_device
    PRIV_REQUIRES
        esp_http_server
        esp_hw_support
        esp_timer
        mbedtls
        fatfs
        vfs
)
