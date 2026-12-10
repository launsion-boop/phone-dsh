// SPDX-License-Identifier: MIT
/* Route 1 Verification Firmware for ESP32-C3 (8 MiB Flash, NO PSRAM):
 *   - Improv BLE (0x4677) + Companion Enrollment Service (5DBD7000-...) compiled in
 *   - Normal Wi-Fi boot: skips BLE init, calls esp_bt_mem_release(ESP_BT_MODE_BLE)
 *   - Starts mDNS _pdsh-mcp._tcp (profile=pdsh-mcp-1) + trimmed 4 KiB P-256 HTTPS /mcp + /ota/upload
 *   - Logs exact free/min heap at every milestone for Route 1 verification. */
#include <stdio.h>
#include <string.h>
#include "driver/gpio.h"
#include "esp_bt.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/task.h"
#include "mdns.h"
#include "nvs_flash.h"

#include "pdsh_https_mcp.h"
#include "pdsh_id.h"
#include "pdsh_improv_ble.h"

static const char *TAG = "route1_poc";
static const int BOOT_BUTTON_GPIO = 9; /* Standard ESP32-C3 BOOT button */

static EventGroupHandle_t s_wifi_ev = NULL;
static const EventBits_t WIFI_GOT_IP_BIT = BIT0;
static const EventBits_t WIFI_FAIL_BIT   = BIT1;
static int s_retry_count = 0;

static void log_heap(const char *stage) {
    ESP_LOGI(TAG, "[HEAP] %-28s free=%lu B  min_free=%lu B",
             stage,
             (unsigned long)esp_get_free_heap_size(),
             (unsigned long)esp_get_minimum_free_heap_size());
}

static void wifi_event_handler(void *arg, esp_event_base_t base, int32_t id, void *data) {
    (void)arg;
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        esp_wifi_connect();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        if (s_retry_count < 5) {
            s_retry_count++;
            esp_wifi_connect();
        } else if (s_wifi_ev) {
            xEventGroupSetBits(s_wifi_ev, WIFI_FAIL_BIT);
        }
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        ip_event_got_ip_t *ev = (ip_event_got_ip_t *)data;
        ESP_LOGI(TAG, "Wi-Fi online: " IPSTR, IP2STR(&ev->ip_info.ip));
        s_retry_count = 0;
        if (s_wifi_ev) xEventGroupSetBits(s_wifi_ev, WIFI_GOT_IP_BIT);
    }
}

static void init_wifi_stack_once(void) {
    static bool initialized = false;
    if (initialized) return;
    initialized = true;
    s_wifi_ev = xEventGroupCreate();
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    esp_netif_create_default_wifi_sta();

    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&cfg));
    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_FLASH));
    ESP_ERROR_CHECK(esp_event_handler_instance_register(WIFI_EVENT, ESP_EVENT_ANY_ID, &wifi_event_handler, NULL, NULL));
    ESP_ERROR_CHECK(esp_event_handler_instance_register(IP_EVENT, IP_EVENT_STA_GOT_IP, &wifi_event_handler, NULL, NULL));
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
}

static bool load_wifi_creds(wifi_config_t *out_cfg) {
    memset(out_cfg, 0, sizeof(*out_cfg));
    /* First check standard ESP-IDF nvs.net80211 */
    nvs_handle_t h;
    if (nvs_open("pdsh_wifi", NVS_READONLY, &h) == ESP_OK) {
        size_t slen = sizeof(out_cfg->sta.ssid);
        size_t plen = sizeof(out_cfg->sta.password);
        bool ok = (nvs_get_str(h, "sta_ssid", (char *)out_cfg->sta.ssid, &slen) == ESP_OK &&
                   out_cfg->sta.ssid[0] != '\0');
        if (ok) {
            nvs_get_str(h, "sta_pass", (char *)out_cfg->sta.password, &plen);
        }
        nvs_close(h);
        if (ok) return true;
    }
    init_wifi_stack_once();
    if (esp_wifi_get_config(WIFI_IF_STA, out_cfg) == ESP_OK && out_cfg->sta.ssid[0] != '\0') {
        return true;
    }
    return false;
}

static bool provision_wifi_cb(const char *ssid, const char *password) {
    init_wifi_stack_once();
    wifi_config_t wcfg = {0};
    strncpy((char *)wcfg.sta.ssid, ssid, sizeof(wcfg.sta.ssid) - 1);
    strncpy((char *)wcfg.sta.password, password, sizeof(wcfg.sta.password) - 1);
    s_retry_count = 0;
    xEventGroupClearBits(s_wifi_ev, WIFI_GOT_IP_BIT | WIFI_FAIL_BIT);
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_STA, &wcfg));
    esp_wifi_start();
    esp_wifi_connect();
    EventBits_t bits = xEventGroupWaitBits(s_wifi_ev, WIFI_GOT_IP_BIT | WIFI_FAIL_BIT,
                                           pdFALSE, pdFALSE, pdMS_TO_TICKS(15000));
    return (bits & WIFI_GOT_IP_BIT) != 0;
}

static void start_mdns(const pdsh_identity_t *id) {
    /* Strip trailing ".local" for mdns_hostname_set */
    char short_host[PDSH_HOST_MAX];
    strncpy(short_host, id->host, sizeof(short_host) - 1);
    short_host[sizeof(short_host) - 1] = '\0';
    char *dot = strstr(short_host, ".local");
    if (dot) *dot = '\0';

    ESP_ERROR_CHECK(mdns_init());
    ESP_ERROR_CHECK(mdns_hostname_set(short_host));
    ESP_ERROR_CHECK(mdns_instance_name_set("Open-Device ESP32-C3 PoC"));
    mdns_txt_item_t txt[] = {
        { "profile", "pdsh-mcp-1" },
    };
    ESP_ERROR_CHECK(mdns_service_add("Open-Device ESP32-C3 PoC", "_pdsh-mcp", "_tcp", PDSH_HTTPS_PORT, txt, 1));
    ESP_LOGI(TAG, "mDNS advertising _pdsh-mcp._tcp on %s:%u (profile=pdsh-mcp-1)", id->host, (unsigned)PDSH_HTTPS_PORT);
}

static void init_boot_button(void) {
    gpio_config_t io = {
        .pin_bit_mask = (1ULL << BOOT_BUTTON_GPIO),
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_ENABLE,
    };
    gpio_config(&io);
}

void app_main(void) {
    log_heap("0. boot start");
    init_boot_button();

    esp_err_t ret = nvs_flash_init();
    if (ret == ESP_ERR_NVS_NO_FREE_PAGES || ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        ESP_ERROR_CHECK(nvs_flash_init());
    }

    /* Check BOOT button hold at startup: >=10s factory reset, >=3s clear Wi-Fi only */
    int held_ms = 0;
    while (gpio_get_level(BOOT_BUTTON_GPIO) == 0 && held_ms < 10500) {
        vTaskDelay(pdMS_TO_TICKS(100));
        held_ms += 100;
    }
    if (held_ms >= 10000) {
        ESP_LOGW(TAG, "BOOT held >=10s: factory reset (clearing pdsh_id + Wi-Fi)");
        pdsh_id_factory_reset();
        init_wifi_stack_once();
        esp_wifi_restore();
    } else if (held_ms >= 3000) {
        ESP_LOGW(TAG, "BOOT held >=3s: clearing Wi-Fi only (preserving pdsh_id)");
        init_wifi_stack_once();
        esp_wifi_restore();
    }

    static pdsh_identity_t id;
    ESP_ERROR_CHECK(pdsh_id_load_or_create(&id));
    log_heap("1. after pdsh_id + cert");
    ESP_LOGI(TAG, "Host: %s | DeviceID: %s | BootID: %lu", id.host, id.device_id, (unsigned long)id.boot_id);
    ESP_LOGI(TAG, "Enrollment JSON: %s", id.enroll_json);

    wifi_config_t wcfg;
    if (!load_wifi_creds(&wcfg)) {
        ESP_LOGI(TAG, "No Wi-Fi credentials -> entering Improv BLE provisioning branch");
        esp_ota_mark_app_valid_cancel_rollback();
        pdsh_improv_ble_run(&id, BOOT_BUTTON_GPIO, provision_wifi_cb);
        return;
    }

    /* Normal Wi-Fi branch: NEVER init BLE; immediately release BLE controller SRAM! */
    log_heap("2a. before esp_bt_mem_release");
    ESP_ERROR_CHECK(esp_bt_mem_release(ESP_BT_MODE_BLE));
    log_heap("2b. after esp_bt_mem_release");

    init_wifi_stack_once();
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_STA, &wcfg));
    ESP_ERROR_CHECK(esp_wifi_start());
    EventBits_t bits = xEventGroupWaitBits(s_wifi_ev, WIFI_GOT_IP_BIT | WIFI_FAIL_BIT,
                                           pdFALSE, pdFALSE, pdMS_TO_TICKS(20000));
    log_heap("3. after Wi-Fi connect");

    if (bits & WIFI_GOT_IP_BIT) {
        start_mdns(&id);
        log_heap("4. after mDNS");
        ESP_ERROR_CHECK(pdsh_https_mcp_start(&id));
        log_heap("5. after HTTPS+MCP+OTA");
        esp_ota_mark_app_valid_cancel_rollback();
        ESP_LOGI(TAG, "Route 1 PoC READY! Waiting for Pinned HTTPS MCP requests...");
    } else {
        ESP_LOGW(TAG, "Wi-Fi connect timed out; hold BOOT 3s on reset to re-provision");
    }

    while (true) {
        vTaskDelay(pdMS_TO_TICKS(30000));
        log_heap("6. steady state");
    }
}
