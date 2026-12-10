idf_component_register(
    SRCS "main.c" "pdsh_id.c" "pdsh_improv_ble.c" "pdsh_https_mcp.c"
    INCLUDE_DIRS "."
    REQUIRES nvs_flash esp_wifi esp_netif esp_event esp_https_server bt app_update mbedtls esp_timer driver esp_driver_gpio espressif__cjson espressif__mcp-c-sdk espressif__mdns
)
