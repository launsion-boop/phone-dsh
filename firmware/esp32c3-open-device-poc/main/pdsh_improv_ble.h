// SPDX-License-Identifier: MIT
#pragma once

#include <stdbool.h>
#include "esp_err.h"
#include "pdsh_id.h"

/* Callback invoked when Improv receives SSID + password over BLE.
 * Should attempt Wi-Fi STA connection, save credentials to NVS on success,
 * and return true if online. */
typedef bool (*pdsh_wifi_provision_cb_t)(const char *ssid, const char *password);

/* Runs Improv Wi-Fi (0x4677) + PDSH Companion Enrollment Service (5DBD7000-...)
 * until Wi-Fi is provisioned and enrollment bundle is consumed (or 60s window expires).
 * Calls esp_restart() once provisioning completes. */
esp_err_t pdsh_improv_ble_run(const pdsh_identity_t *id, int auth_button_gpio,
                              pdsh_wifi_provision_cb_t provision_cb);
