// SPDX-License-Identifier: MIT
/* Improv Wi-Fi BLE (0x4677) + PDSH Companion Enrollment GATT (open-device.md §2.3) */
#include "pdsh_improv_ble.h"

#include <stdio.h>
#include <string.h>
#include "driver/gpio.h"
#include "esp_log.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

static const char *TAG = "pdsh_improv";

/* Improv Wi-Fi BLE Service & Characteristics (improv-wifi.com) */
static const ble_uuid128_t UUID_IMPROV_SVC     = BLE_UUID128_INIT(0xfb,0x34,0x9b,0x5f,0x80,0x00,0x00,0x80,0x00,0x10,0x00,0x00,0x77,0x46,0x00,0x00);
static const ble_uuid128_t UUID_IMPROV_STATE   = BLE_UUID128_INIT(0x01,0x77,0x46,0x00,0x00,0x00,0x10,0x00,0x80,0x00,0x00,0x80,0x5f,0x9b,0x34,0xfb);
static const ble_uuid128_t UUID_IMPROV_ERROR   = BLE_UUID128_INIT(0x02,0x77,0x46,0x00,0x00,0x00,0x10,0x00,0x80,0x00,0x00,0x80,0x5f,0x9b,0x34,0xfb);
static const ble_uuid128_t UUID_IMPROV_RPC_CMD = BLE_UUID128_INIT(0x03,0x77,0x46,0x00,0x00,0x00,0x10,0x00,0x80,0x00,0x00,0x80,0x5f,0x9b,0x34,0xfb);
static const ble_uuid128_t UUID_IMPROV_RPC_RES = BLE_UUID128_INIT(0x04,0x77,0x46,0x00,0x00,0x00,0x10,0x00,0x80,0x00,0x00,0x80,0x5f,0x9b,0x34,0xfb);

/* PDSH Companion Enrollment Service (provisional, open-device.md §2.3)
 * Service: 5DBD7000-9E78-42D4-854F-DE5EBBFFA363
 * Char:    5DBD7001-9E78-42D4-854F-DE5EBBFFA363 */
static const ble_uuid128_t UUID_PDSH_ENR_SVC   = BLE_UUID128_INIT(0x63,0xa3,0xff,0xbb,0x5e,0xde,0x4f,0x85,0xd4,0x42,0x78,0x9e,0x00,0x70,0xbd,0x5d);
static const ble_uuid128_t UUID_PDSH_ENR_CHAR  = BLE_UUID128_INIT(0x63,0xa3,0xff,0xbb,0x5e,0xde,0x4f,0x85,0xd4,0x42,0x78,0x9e,0x01,0x70,0xbd,0x5d);

enum {
    IMPROV_STATE_AUTH_REQUIRED = 0x01,
    IMPROV_STATE_AUTHORIZED    = 0x02,
    IMPROV_STATE_PROVISIONING  = 0x03,
    IMPROV_STATE_PROVISIONED   = 0x04,
};

enum {
    IMPROV_ERR_NONE            = 0x00,
    IMPROV_ERR_INVALID_RPC     = 0x01,
    IMPROV_ERR_UNKNOWN_RPC     = 0x02,
    IMPROV_ERR_UNABLE_CONNECT  = 0x03,
    IMPROV_ERR_NOT_AUTHORIZED  = 0x04,
};

static const pdsh_identity_t *s_id = NULL;
static pdsh_wifi_provision_cb_t s_prov_cb = NULL;
static uint8_t s_state = IMPROV_STATE_AUTH_REQUIRED;
static uint8_t s_error = IMPROV_ERR_NONE;
static uint16_t s_conn_handle = BLE_HS_CONN_HANDLE_NONE;
static uint16_t s_state_val_handle = 0;
static uint16_t s_error_val_handle = 0;
static uint16_t s_rpc_res_val_handle = 0;
static char s_rpc_result[128];
static size_t s_rpc_result_len = 0;
static bool s_enroll_open = false;
static bool s_enroll_consumed = false;
static int64_t s_enroll_deadline_us = 0;
static char s_enroll_buf[PDSH_ENROLL_JSON_MAX];
static size_t s_enroll_len = 0;
static uint8_t s_own_addr_type = 0;

static void notify_u8(uint16_t val_handle, uint8_t v) {
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE) return;
    struct os_mbuf *om = ble_hs_mbuf_from_flat(&v, 1);
    if (om) ble_gatts_notify_custom(s_conn_handle, val_handle, om);
}

static void set_state(uint8_t st) {
    s_state = st;
    notify_u8(s_state_val_handle, st);
}

static void set_error(uint8_t err) {
    s_error = err;
    notify_u8(s_error_val_handle, err);
}

static void lock_enrollment_bundle(void) {
    s_enroll_open = false;
    memset(s_enroll_buf, 0, sizeof(s_enroll_buf));
    s_enroll_len = 0;
}

static int gatt_improv_access(uint16_t conn_handle, uint16_t attr_handle,
                              struct ble_gatt_access_ctxt *ctxt, void *arg) {
    const ble_uuid_t *uuid = ctxt->chr->uuid;

    if (ble_uuid_cmp(uuid, &UUID_IMPROV_STATE.u) == 0) {
        return os_mbuf_append(ctxt->om, &s_state, 1) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    if (ble_uuid_cmp(uuid, &UUID_IMPROV_ERROR.u) == 0) {
        return os_mbuf_append(ctxt->om, &s_error, 1) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    if (ble_uuid_cmp(uuid, &UUID_IMPROV_RPC_RES.u) == 0) {
        return os_mbuf_append(ctxt->om, s_rpc_result, s_rpc_result_len) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    if (ble_uuid_cmp(uuid, &UUID_IMPROV_RPC_CMD.u) == 0 && ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
        uint8_t buf[160];
        uint16_t len = 0;
        if (ble_hs_mbuf_to_flat(ctxt->om, buf, sizeof(buf), &len) != 0 || len < 3) {
            set_error(IMPROV_ERR_INVALID_RPC);
            return 0;
        }
        uint8_t cmd = buf[0];
        uint8_t data_len = buf[1];
        if (len < (uint16_t)(2 + data_len + 1)) {
            set_error(IMPROV_ERR_INVALID_RPC);
            return 0;
        }
        if (s_state != IMPROV_STATE_AUTHORIZED) {
            set_error(IMPROV_ERR_NOT_AUTHORIZED);
            return 0;
        }
        if (cmd != 0x01 /* Send Wi-Fi Settings */) {
            set_error(IMPROV_ERR_UNKNOWN_RPC);
            return 0;
        }
        /* Payload: [ssid_len][ssid...][pass_len][pass...] */
        if (data_len < 2) {
            set_error(IMPROV_ERR_INVALID_RPC);
            return 0;
        }
        uint8_t slen = buf[2];
        if (3 + slen >= 2 + data_len) {
            set_error(IMPROV_ERR_INVALID_RPC);
            return 0;
        }
        uint8_t plen = buf[3 + slen];
        if (3 + slen + 1 + plen > 2 + data_len || slen > 32 || plen > 64) {
            set_error(IMPROV_ERR_INVALID_RPC);
            return 0;
        }
        char ssid[33] = {0}, pass[65] = {0};
        memcpy(ssid, buf + 3, slen);
        memcpy(pass, buf + 4 + slen, plen);

        set_error(IMPROV_ERR_NONE);
        set_state(IMPROV_STATE_PROVISIONING);
        ESP_LOGD(TAG, "Provisioning Wi-Fi SSID='%s'", ssid);

        if (s_prov_cb && s_prov_cb(ssid, pass)) {
            /* Open one-shot 60s enrollment bundle window */
            memcpy(s_enroll_buf, s_id->enroll_json, s_id->enroll_json_len);
            s_enroll_len = s_id->enroll_json_len;
            s_enroll_open = true;
            s_enroll_deadline_us = esp_timer_get_time() + 60LL * 1000000LL;

            int ulen = snprintf(s_rpc_result, sizeof(s_rpc_result), "https://%s:%u/mcp",
                                s_id->host, (unsigned)PDSH_HTTPS_PORT);
            s_rpc_result_len = (ulen > 0) ? (size_t)ulen : 0;
            set_state(IMPROV_STATE_PROVISIONED);
            struct os_mbuf *om = ble_hs_mbuf_from_flat(s_rpc_result, s_rpc_result_len);
            if (om) ble_gatts_notify_custom(conn_handle, s_rpc_res_val_handle, om);
        } else {
            set_error(IMPROV_ERR_UNABLE_CONNECT);
            set_state(IMPROV_STATE_AUTHORIZED);
        }
        return 0;
    }
    return BLE_ATT_ERR_UNLIKELY;
}

static int gatt_enroll_access(uint16_t conn_handle, uint16_t attr_handle,
                              struct ble_gatt_access_ctxt *ctxt, void *arg) {
    if (ctxt->op != BLE_GATT_ACCESS_OP_READ_CHR) {
        return BLE_ATT_ERR_WRITE_NOT_PERMITTED;
    }
    if (!s_enroll_open || s_enroll_len == 0 || esp_timer_get_time() > s_enroll_deadline_us) {
        lock_enrollment_bundle();
        return BLE_ATT_ERR_READ_NOT_PERMITTED;
    }
    int rc = os_mbuf_append(ctxt->om, s_enroll_buf, s_enroll_len);
    if (rc != 0) return BLE_ATT_ERR_INSUFFICIENT_RES;
    /* Note: NimBLE handles ATT Read Blob automatically over this full value;
     * mark consumed so main loop locks and reboots shortly after transfer finishes. */
    s_enroll_consumed = true;
    return 0;
}

static const struct ble_gatt_svc_def s_gatt_svcs[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &UUID_IMPROV_SVC.u,
        .characteristics = (struct ble_gatt_chr_def[]) {
            {
                .uuid = &UUID_IMPROV_STATE.u,
                .access_cb = gatt_improv_access,
                .val_handle = &s_state_val_handle,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
            },
            {
                .uuid = &UUID_IMPROV_ERROR.u,
                .access_cb = gatt_improv_access,
                .val_handle = &s_error_val_handle,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
            },
            {
                .uuid = &UUID_IMPROV_RPC_CMD.u,
                .access_cb = gatt_improv_access,
                .flags = BLE_GATT_CHR_F_WRITE,
            },
            {
                .uuid = &UUID_IMPROV_RPC_RES.u,
                .access_cb = gatt_improv_access,
                .val_handle = &s_rpc_res_val_handle,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
            },
            {0},
        },
    },
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &UUID_PDSH_ENR_SVC.u,
        .characteristics = (struct ble_gatt_chr_def[]) {
            {
                .uuid = &UUID_PDSH_ENR_CHAR.u,
                .access_cb = gatt_enroll_access,
                /* open-device.md §2.3: encrypted link required */
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC,
            },
            {0},
        },
    },
    {0},
};

static void start_advertising(void);

static int gap_event_cb(struct ble_gap_event *event, void *arg) {
    switch (event->type) {
    case BLE_GAP_EVENT_CONNECT:
        if (event->connect.status == 0) {
            s_conn_handle = event->connect.conn_handle;
            ESP_LOGI(TAG, "BLE client connected (handle=%u)", s_conn_handle);
        } else {
            start_advertising();
        }
        return 0;
    case BLE_GAP_EVENT_DISCONNECT:
        ESP_LOGI(TAG, "BLE client disconnected");
        s_conn_handle = BLE_HS_CONN_HANDLE_NONE;
        if (s_enroll_open) {
            lock_enrollment_bundle();
            if (s_enroll_consumed) {
                ESP_LOGI(TAG, "Enrollment delivered; rebooting into Wi-Fi mode");
                esp_restart();
            }
        }
        start_advertising();
        return 0;
    case BLE_GAP_EVENT_ADV_COMPLETE:
        start_advertising();
        return 0;
    default:
        return 0;
    }
}

static void start_advertising(void) {
    struct ble_hs_adv_fields fields = {0};
    fields.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    fields.uuids16 = (ble_uuid16_t[]) { BLE_UUID16_INIT(0x4677) };
    fields.num_uuids16 = 1;
    fields.uuids16_is_complete = 1;
    const char *name = ble_svc_gap_device_name();
    fields.name = (uint8_t *)name;
    fields.name_len = strlen(name);
    fields.name_is_complete = 1;
    ble_gap_adv_set_fields(&fields);

    struct ble_gap_adv_params params = {0};
    params.conn_mode = BLE_GAP_CONN_MODE_UND;
    params.disc_mode = BLE_GAP_DISC_MODE_GEN;
    ble_gap_adv_start(s_own_addr_type, NULL, BLE_HS_FOREVER, &params, gap_event_cb, NULL);
}

static void on_sync(void) {
    ble_hs_id_infer_auto(0, &s_own_addr_type);
    start_advertising();
    ESP_LOGI(TAG, "Improv BLE (0x4677) + PDSH Enrollment GATT advertising (free heap=%lu)",
             (unsigned long)esp_get_free_heap_size());
}

static void nimble_host_task(void *param) {
    nimble_port_run();
    nimble_port_freertos_deinit();
}

esp_err_t pdsh_improv_ble_run(const pdsh_identity_t *id, int auth_button_gpio,
                              pdsh_wifi_provision_cb_t provision_cb) {
    s_id = id;
    s_prov_cb = provision_cb;
    s_state = IMPROV_STATE_AUTH_REQUIRED;
    s_error = IMPROV_ERR_NONE;

    ESP_ERROR_CHECK(nimble_port_init());
    ble_svc_gap_init();
    ble_svc_gatt_init();
    ble_svc_gap_device_name_set(id->host);
    ESP_ERROR_CHECK(ble_gatts_count_cfg(s_gatt_svcs));
    ESP_ERROR_CHECK(ble_gatts_add_svcs(s_gatt_svcs));

    ble_hs_cfg.sm_bonding = 1;
    ble_hs_cfg.sm_sc = 1;
    ble_hs_cfg.sync_cb = on_sync;
    nimble_port_freertos_init(nimble_host_task);

    ESP_LOGI(TAG, "Press GPIO %d to authorize Improv Wi-Fi provisioning...", auth_button_gpio);
    int64_t consumed_at = 0;
    while (true) {
        if (s_state == IMPROV_STATE_AUTH_REQUIRED && gpio_get_level(auth_button_gpio) == 0) {
            vTaskDelay(pdMS_TO_TICKS(50));
            if (gpio_get_level(auth_button_gpio) == 0) {
                ESP_LOGI(TAG, "Physical button pressed -> Improv AUTHORIZED (0x02)");
                set_state(IMPROV_STATE_AUTHORIZED);
            }
        }
        if (s_enroll_open && esp_timer_get_time() > s_enroll_deadline_us) {
            ESP_LOGW(TAG, "Enrollment bundle 60s window expired; locking & rebooting");
            lock_enrollment_bundle();
            esp_restart();
        }
        if (s_enroll_consumed) {
            if (consumed_at == 0) consumed_at = esp_timer_get_time();
            if (esp_timer_get_time() - consumed_at > 2000000LL) {
                lock_enrollment_bundle();
                ESP_LOGI(TAG, "Enrollment consumed; rebooting into Wi-Fi mode");
                esp_restart();
            }
        }
        vTaskDelay(pdMS_TO_TICKS(100));
    }
    return ESP_OK;
}
