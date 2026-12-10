// SPDX-License-Identifier: MIT
// PhoneDSH open-device-v1 Metalio E-Ink 4 Plus (ESP32-S31, ESP-IDF v5.5+/v6.x) extension API.
//
// Thin board/application adapter built on top of `pdsh_open_device`:
//   - Delegates NVS "pdsh_id" identity, ECDSA P-256 self-signed X.509 v3 cert + SPKI pin,
//     mDNS `_pdsh-mcp._tcp`, fail-closed TLS 1.2+ auth middleware, and `/mcp` JSON-RPC 2.0
//     framing (`device.meta`, `initialize`, `ping`, `tools/list`, `tools/call`) to
//     `firmware/components/pdsh_open_device/`.
//   - Registers Metalio ELF-app MCP tools (`metalio.storage`, `metalio.list_apps`,
//     `metalio.install_app`, `metalio.remove_app`) and authenticated streaming binary route
//     `POST /metalio/apps/upload`.

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "esp_err.h"
#include "pdsh_open_device.h"

#ifdef __cplusplus
extern "C" {
#endif

#define PDSH_METALIO_DEFAULT_PORT        8443
#define PDSH_METALIO_DEFAULT_APPS_ROOT   "/sdcard/metalio/e-ink/apps"
#define PDSH_METALIO_DEFAULT_SD_MOUNT    "/sdcard"
#define PDSH_METALIO_DEFAULT_TITLE       "Metalio E-Ink 4 Plus"
#define PDSH_METALIO_DEFAULT_FW_VERSION  "2.0.89"
#define PDSH_METALIO_ENROLL_JSON_MAX     PDSH_OPEN_DEVICE_ENROLL_JSON_MAX
#define PDSH_METALIO_MAX_ELF_BYTES       (4U * 1024U * 1024U)
#define PDSH_METALIO_PAIR_TTL_SEC        60U

/**
 * On-screen confirmation prompt payload for `pdsh-lan-pair-v1` (Direct LAN Pairing).
 * Passed to `pdsh_metalio_config_t::on_pair_request`. The wire protocol has no verification
 * code: the screen shows the phone name and request source IP with `[拒绝] [允许]`.
 */
typedef struct pdsh_metalio_pair_prompt {
    char     request_id[17];  /**< Device-internal 16 lowercase hex handle (never sent on the wire). */
    char     client_name[48]; /**< Sanitized UTF-8 client display name (1..32 bytes) + NUL. */
    char     source_ip[46];   /**< Request source IP literal for display (IPv4/IPv6) + NUL. */
    uint32_t expires_sec;     /**< Session TTL in seconds (60). */
} pdsh_metalio_pair_prompt_t;

/**
 * Runtime configuration for the Metalio open-device-v1 HTTPS + MCP service.
 * Any NULL / 0 field falls back to the corresponding PDSH_METALIO_DEFAULT_* value.
 */
typedef struct pdsh_metalio_config {
    uint16_t    port;              /**< HTTPS listening port (default: 8443). */
    const char *apps_root;         /**< SD card apps directory (default: "/sdcard/metalio/e-ink/apps"). */
    const char *sd_mount_point;    /**< SD card VFS mount point for storage stats (default: "/sdcard"). */
    const char *fw_version;        /**< Firmware version string, ASCII ^[0-9A-Za-z._+-]{1,32}$ (default: "2.0.89"). */
    const char *display_title;     /**< Device display title, 1..40 UTF-8 chars (default: "Metalio E-Ink 4 Plus"). */
    void (*on_apps_changed)(void); /**< Optional callback invoked after an app is installed or removed. */
    /** Optional callback invoked from the HTTPS task when a phone initiates `POST /pair/request`. */
    void (*on_pair_request)(const pdsh_metalio_pair_prompt_t *prompt);
    /** Optional callback invoked when a pending pairing session expires or is cancelled. */
    void (*on_pair_dismiss)(void);
} pdsh_metalio_config_t;

#define PDSH_METALIO_CONFIG_DEFAULT()                                \
    {                                                                \
        .port            = PDSH_METALIO_DEFAULT_PORT,                \
        .apps_root       = PDSH_METALIO_DEFAULT_APPS_ROOT,           \
        .sd_mount_point  = PDSH_METALIO_DEFAULT_SD_MOUNT,            \
        .fw_version      = PDSH_METALIO_DEFAULT_FW_VERSION,          \
        .display_title   = PDSH_METALIO_DEFAULT_TITLE,               \
        .on_apps_changed = NULL,                                     \
        .on_pair_request = NULL,                                     \
        .on_pair_dismiss = NULL,                                     \
    }

/**
 * Create (if needed) the underlying `pdsh_open_device` server, register the Metalio
 * MCP tools and `/metalio/apps/upload` route, advertise `_pdsh-mcp._tcp` over mDNS,
 * and start the pinned TLS 1.2+ HTTPS server.
 *
 * Preconditions:
 *   - `nvs_flash_init()` and Wi-Fi / netif must already be initialized.
 *   - Calling task stack should be >= 8192 bytes for first-boot ECDSA P-256 cert generation.
 */
esp_err_t pdsh_metalio_start(const pdsh_metalio_config_t *cfg);

/**
 * Stop the HTTPS server and withdraw the `_pdsh-mcp._tcp` mDNS service.
 * Identity stored in NVS namespace "pdsh_id" is preserved.
 */
esp_err_t pdsh_metalio_stop(void);

/**
 * Write the compact `pdsh-enroll-v1` enrollment JSON (UTF-8, <= 512 B) into `out_buf`:
 *   {"v":1,"url":"https://H[:port]/mcp","pins":["sha256/<44-char-b64>"],"token":"<48-char>"}
 *
 * Suitable for direct Byte-mode QR code rendering on the E-Ink screen.
 * SECURITY: NEVER log the returned string over UART/console (contains the Bearer token).
 */
esp_err_t pdsh_metalio_get_enrollment_json(char *out_buf, size_t out_len);

/**
 * Factory-reset device identity:
 *   - Erases NVS namespace "pdsh_id" (leaving Wi-Fi credentials untouched).
 *   - Generates a fresh UUID v4 `device_id`, ECDSA P-256 keypair + X.509 v3 cert,
 *     RFC 7469 SPKI SHA-256 pin, and 48-char Bearer token.
 *   - If the HTTPS server is currently running, restarts it cleanly with all routes.
 */
esp_err_t pdsh_metalio_factory_reset_identity(void);

/**
 * Copy the canonical mDNS hostname `H` (e.g. "metalio-a1b2c3.local") into `out_buf`.
 * Safe to log or display on screen.
 */
esp_err_t pdsh_metalio_get_hostname(char *out_buf, size_t out_len);

/**
 * Copy the RFC 7469 SPKI SHA-256 pin ("sha256/<44-char-padded-b64>") into `out_buf`.
 * Safe to log or display on screen.
 */
esp_err_t pdsh_metalio_get_spki_pin(char *out_buf, size_t out_len);

/**
 * Record the user's on-device pairing decision (thread-safe; safe to call from the LVGL UI thread).
 *
 * @param request_id Device-internal 16 lowercase hex handle from `pdsh_metalio_pair_prompt_t`.
 * @param approved   true to approve (the next `/pair/poll` with the same pairSecret delivers the
 *                   enrollment once and wipes the session), false to deny (that poll returns
 *                   `"denied"` and wipes the session).
 * @return ESP_OK on success, ESP_ERR_NOT_FOUND if unknown/expired, ESP_ERR_INVALID_STATE if already decided.
 */
esp_err_t pdsh_metalio_pair_decide(const char *request_id, bool approved);

/**
 * Return the underlying `pdsh_open_device_handle_t` (NULL if not yet initialized),
 * allowing board code to register additional custom MCP tools or authenticated HTTPS routes.
 */
pdsh_open_device_handle_t pdsh_metalio_get_open_device_handle(void);

#ifdef __cplusplus
}
#endif
