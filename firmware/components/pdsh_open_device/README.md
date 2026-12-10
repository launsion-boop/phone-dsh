<!-- SPDX-License-Identifier: MIT -->
# `pdsh_open_device` — Reusable PhoneDSH `open-device-v1` ESP-IDF Component

A board-agnostic ESP-IDF v5.5+ / v6.x C/C++ component implementing the PhoneDSH
[`open-device-v1`](../../../spec/device/v1/open-device.md) and
[`lan-mcp-v1`](../../../spec/device/v1/lan-mcp.md) LAN HTTPS + Streamable HTTP MCP stack for
both **no-PSRAM** targets (such as ESP32-C3) and **PSRAM** targets (such as ESP32-S3 / ESP32-S31).

## Responsibilities

- **Isolated Identity Persistence (`pdsh_open_device_identity.{h,cc}`)**:
  - Persists `device_id` (UUID v4), `boot_id`, 48-char URL-safe Bearer token (288 bits from hardware
    RNG `esp_fill_random`), and ECDSA P-256 private key + X.509 v3 leaf certificate in NVS
    namespace **`pdsh_id`** (strictly isolated from `nvs.net80211` Wi-Fi credentials).
  - Self-signed leaf certificate conforms to `open-device.md §2.4`: X.509 v3, ECDSA P-256
    (`secp256r1`) + `ecdsa-with-SHA256`, `notBefore = 2025-01-01T00:00:00Z`,
    `notAfter = 2049-12-31T23:59:59Z`, critical `BasicConstraints: CA:FALSE`,
    `KeyUsage: digitalSignature`, `ExtendedKeyUsage: id-kp-serverAuth`, and exact
    `SubjectAltName: dNSName = H` (validated against `lan-names-v2`).
  - Computes RFC 7469 `sha256/<44-char padded Base64>` SPKI pin and compact `pdsh-enroll-v1` JSON
    (<= 512 UTF-8 bytes) without ever logging the Bearer token or private key.
  - Supports both ESP-IDF v6.x (Mbed TLS 4.x / TF-PSA-Crypto) and ESP-IDF v5.5 (Mbed TLS 3.x).
- **Fail-Closed Pinned HTTPS + mDNS + MCP (`pdsh_open_device_server.cc`)**:
  - Advertises `_pdsh-mcp._tcp.local.` with TXT `profile=pdsh-mcp-1` and canonical hostname `H`.
  - Enforces TLS 1.2+, `Origin` rejection (`403`), exact `Host` header check (`403`),
    constant-time `Authorization: Bearer <token>` (`401`), and `Cache-Control: no-store` on
    **both** `POST /mcp` and every registered custom HTTPS route.
  - Dispatches Streamable HTTP JSON-RPC 2.0 on `POST /mcp` (`initialize`,
    `notifications/initialized` → `202`, `ping`, `tools/list`, `tools/call`, built-in
    `device.meta`).
  - Exposes clean C/C++ extension APIs:
    - `pdsh_open_device_register_tool()` — register up to 63 custom MCP tools (total <= 64
      including `device.meta`).
    - `pdsh_open_device_register_route()` — mount custom authenticated HTTPS routes (e.g.
      `/metalio/apps/upload`, `/ota/upload`, `/audio/stream`) that automatically inherit Host,
      Origin, and constant-time Bearer middleware and survive identity factory-reset restarts.
      `skip_bearer_auth = true` is reserved for the two `pdsh-lan-pair-v1` routes
      (`POST /pair/request`, `POST /pair/poll`); they still enforce TLS 1.2+, Origin-absent and
      exact `Host`, and the component never opens a second, unauthenticated cleartext listener.

## Quick Start

```cpp
#include "pdsh_open_device.h"

static esp_err_t handle_led_set(const cJSON *args,
                                void *user_ctx,
                                cJSON **out_result,
                                char *err_code,
                                size_t err_code_cap,
                                char *err_msg,
                                size_t err_msg_cap) {
    (void)user_ctx;
    const cJSON *on = cJSON_GetObjectItemCaseSensitive(args, "on");
    if (!cJSON_IsBool(on)) {
        snprintf(err_code, err_code_cap, "bad_request");
        snprintf(err_msg, err_msg_cap, "missing boolean 'on'");
        return ESP_ERR_INVALID_ARG;
    }
    bool state = cJSON_IsTrue(on);
    cJSON *res = cJSON_CreateObject();
    cJSON_AddBoolToObject(res, "on", state);
    *out_result = res;
    return ESP_OK;
}

void start_open_device_after_wifi(void) {
    pdsh_open_device_config_t cfg = PDSH_OPEN_DEVICE_CONFIG_DEFAULT();
    cfg.chip          = "esp32c3";
    cfg.display_title = "My Open Device";
    cfg.fw_version    = "1.0.0";

    pdsh_open_device_handle_t dev = nullptr;
    ESP_ERROR_CHECK(pdsh_open_device_create(&cfg, &dev));

    pdsh_open_device_tool_t led_tool = {
        .name              = "led.set",
        .description       = "Toggle the onboard status LED.",
        .input_schema_json = "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"}},\"required\":[\"on\"],\"additionalProperties\":false}",
        .handler           = handle_led_set,
        .user_ctx          = nullptr,
    };
    ESP_ERROR_CHECK(pdsh_open_device_register_tool(dev, &led_tool));
    ESP_ERROR_CHECK(pdsh_open_device_start(dev));
}
```

## Recommended `sdkconfig.defaults`

- **All targets**:
  - `CONFIG_MBEDTLS_TLS_SERVER_AND_CLIENT=y`
  - `CONFIG_ESP_HTTPS_SERVER_ENABLE=y`
  - `CONFIG_MBEDTLS_X509_CREATE_C=y`
  - `CONFIG_MBEDTLS_X509_CRT_WRITE_C=y`
  - `CONFIG_ESP_MAIN_TASK_STACK_SIZE=8192` (required for first-boot ECDSA P-256 certificate generation)
  - `CONFIG_MBEDTLS_SSL_IN_CONTENT_LEN=4096`
  - `CONFIG_MBEDTLS_SSL_OUT_CONTENT_LEN=4096`
- **No-PSRAM targets (e.g. ESP32-C3)**:
  - Keep `max_mcp_body_bytes` at its default (`64 KiB`), `max_open_sockets = 2`,
    `httpd_stack_size = 8192`, enable `CONFIG_MBEDTLS_DYNAMIC_BUFFER=y`, and release BLE SRAM on
    normal Wi-Fi boots via `esp_bt_mem_release(ESP_BT_MODE_BLE)`.
- **PSRAM targets (e.g. ESP32-S3 / ESP32-S31)**:
  - Raise `max_mcp_body_bytes` (e.g. `6 MiB`) and `httpd_stack_size` (`12288`) if custom MCP tools
    accept large base64 payloads; `pdsh_open_device_alloc_buffer()` automatically prefers PSRAM.

## Alignment with `firmware/esp32c3-open-device-poc` and `examples/metalio-open-device`

- **`examples/metalio-open-device/`** (`pdsh_metalio_open_device`) is a thin Metalio E-Ink 4 Plus
  extension built directly on `pdsh_open_device`: it registers the four `metalio.*` MCP tools and
  the streaming `POST /metalio/apps/upload` binary route, delegating all NVS identity, TLS/SPKI
  pin, mDNS, auth middleware, and `/mcp` JSON-RPC framing to `pdsh_open_device`.
- **`firmware/esp32c3-open-device-poc/`** was the original ESP32-C3 Route 1 hardware PoC (with
  Improv BLE provisioning, `esp_bt_mem_release(ESP_BT_MODE_BLE)`, and `/ota/upload`). Both share
  the same NVS `"pdsh_id"` namespace, `boot_id` counter, `2025..2049` ECDSA P-256 self-signed X.509
  v3 certificate template, RFC 7469 SPKI SHA-256 pin, `_pdsh-mcp._tcp` (`profile=pdsh-mcp-1`) mDNS
  record, and `pdsh-enroll-v1` bundle format. Note that `pdsh_open_device` uses `esp_fill_random()`
  (safe while Wi-Fi is active; do not call `bootloader_random_enable()` after Wi-Fi starts), emits a
  strictly closed `device.meta` object per `open-device.md §4.2`, and enforces `Origin` rejection
  (`403`), exact `Host` (`403`), and `Cache-Control: no-store` uniformly across `/mcp` and all
  custom routes.
