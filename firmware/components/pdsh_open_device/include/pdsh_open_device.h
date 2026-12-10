// SPDX-License-Identifier: MIT
// Reusable PhoneDSH open-device-v1 LAN HTTPS + Streamable HTTP MCP server component API.
//
// Board-agnostic core implementing `spec/device/v1/open-device.md` and `spec/device/v1/lan-mcp.md`:
//   - Persistent NVS "pdsh_id" identity & ECDSA P-256 self-signed X.509 v3 cert + SPKI pin
//   - mDNS `_pdsh-mcp._tcp` discovery advertisement (`profile=pdsh-mcp-1`)
//   - Fail-closed `esp_https_server` (TLS 1.2+, exact Host check, Origin reject 403,
//     constant-time Authorization: Bearer check 401, Cache-Control: no-store)
//   - Streamable HTTP JSON-RPC 2.0 `POST /mcp` dispatcher (`initialize`,
//     `notifications/initialized`, `ping`, `tools/list`, `tools/call`, built-in `device.meta`)
//   - Clean extension hooks for custom MCP tools and custom authenticated HTTPS binary routes
//     (e.g. `/metalio/apps/upload`, `/ota/upload`, `/audio/stream`).

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "cJSON.h"
#include "esp_err.h"
#include "esp_http_server.h"
#include "pdsh_open_device_identity.h"

#ifdef __cplusplus
extern "C" {
#endif

#define PDSH_OPEN_DEVICE_DEFAULT_PORT               8443
#define PDSH_OPEN_DEVICE_DEFAULT_SERVER_NAME        "pdsh-open-device"
#define PDSH_OPEN_DEVICE_DEFAULT_TITLE              "PhoneDSH Open Device"
#define PDSH_OPEN_DEVICE_DEFAULT_CHIP               "generic"
#define PDSH_OPEN_DEVICE_DEFAULT_FW_VERSION         "1.0.0"
#define PDSH_OPEN_DEVICE_DEFAULT_MAX_MCP_BODY_BYTES (64U * 1024U)
#define PDSH_OPEN_DEVICE_DEFAULT_HTTPD_STACK_SIZE   8192U
#define PDSH_OPEN_DEVICE_DEFAULT_MAX_OPEN_SOCKETS   2U
#define PDSH_OPEN_DEVICE_DEFAULT_MAX_URI_HANDLERS   8U
#define PDSH_OPEN_DEVICE_DEFAULT_RECV_TIMEOUT_S     5U   /* open-device.md §3: <= 5 s */
#define PDSH_OPEN_DEVICE_DEFAULT_SEND_TIMEOUT_S     10U
#define PDSH_OPEN_DEVICE_DEFAULT_MAX_REQ_HDR_LEN    1024U

#define PDSH_OPEN_DEVICE_MAX_TOOLS                  64U  /* open-device.md §3: <= 64 incl. device.meta */
#define PDSH_OPEN_DEVICE_MAX_ROUTES                 16U
#define PDSH_OPEN_DEVICE_MAX_CAPS                   8U
#define PDSH_OPEN_DEVICE_MAX_LOGO_JSON_BYTES        2048U /* open-device.md §4.3 */

typedef struct pdsh_open_device_server *pdsh_open_device_handle_t;

/**
 * Callback for a custom MCP tool invoked via `POST /mcp` `tools/call`.
 *
 * @param args         Non-NULL cJSON object containing tool arguments (read-only; do NOT free).
 * @param user_ctx     Opaque context pointer passed during registration.
 * @param out_result   On ESP_OK: handler assigns a newly allocated cJSON object representing
 *                     the tool result payload. Ownership transfers to `pdsh_open_device`, which
 *                     emits it as compact JSON in `result.content[0].text` and `structuredContent`
 *                     and frees it automatically.
 * @param out_err_code Optional machine-readable error code buffer when returning non-ESP_OK.
 * @param err_code_cap Capacity of `out_err_code` (at least 64 bytes).
 * @param out_err_msg  Optional short non-secret error message buffer when returning non-ESP_OK.
 * @param err_msg_cap  Capacity of `out_err_msg` (at least 192 bytes).
 * @return ESP_OK with `*out_result != NULL` on success; any other esp_err_t returns an MCP
 *         tool error (`isError: true`) using `out_err_code` and `out_err_msg`.
 */
typedef esp_err_t (*pdsh_open_device_tool_handler_t)(
    const cJSON *args,
    void *user_ctx,
    cJSON **out_result,
    char *out_err_code,
    size_t err_code_cap,
    char *out_err_msg,
    size_t err_msg_cap);

/**
 * Descriptor for registering a custom MCP tool on `pdsh_open_device`.
 */
typedef struct pdsh_open_device_tool {
    const char *name;              /**< Unique tool name (1..64 ASCII chars; "device.meta" is built-in). */
    const char *description;       /**< Concise tool description shown in `tools/list`. */
    const char *input_schema_json; /**< JSON Schema object string; NULL defaults to empty closed object schema. */
    pdsh_open_device_tool_handler_t handler; /**< Required execution callback. */
    void *user_ctx;                /**< Optional opaque pointer forwarded to `handler`. */
} pdsh_open_device_tool_t;

/**
 * Callback for a custom HTTPS route (e.g. `/metalio/apps/upload`, `/ota/upload`, `/pair/request`).
 *
 * Security middleware is ALREADY enforced by `pdsh_open_device` before this handler runs:
 *   - TLS 1.2+ transport
 *   - `Origin` header absent (otherwise `403 Forbidden`)
 *   - `Host` header equals canonical `H` or `H:port` (otherwise `403 Forbidden`)
 *   - `Authorization: Bearer <token>` verified in constant time (otherwise `401 Unauthorized`),
 *     unless `skip_bearer_auth` was explicitly set to `true` for unauthenticated pairing routes.
 */
typedef esp_err_t (*pdsh_open_device_route_handler_t)(httpd_req_t *req, void *user_ctx);

/**
 * Descriptor for registering a custom HTTPS route on `pdsh_open_device`.
 */
typedef struct pdsh_open_device_route {
    const char *uri;               /**< Exact URI path starting with '/' ("/mcp" is reserved). */
    httpd_method_t method;         /**< HTTP method (e.g. HTTP_POST, HTTP_GET). */
    pdsh_open_device_route_handler_t handler; /**< Required route handler. */
    void *user_ctx;                /**< Optional opaque pointer forwarded to `handler`. */
    /**
     * When false (default via zero-init), security middleware enforces TLS 1.2+, Origin-absent,
     * exact `Host == H[:port]`, and constant-time `Authorization: Bearer <token>`.
     * When true, TLS 1.2+, Origin-absent, and exact `Host == H[:port]` are STILL strictly
     * enforced, skipping ONLY Bearer auth. Exclusively for unauthenticated pairing routes such
     * as `POST /pair/request` and `POST /pair/poll`.
     */
    bool skip_bearer_auth;
} pdsh_open_device_route_t;

/**
 * Runtime configuration for a `pdsh_open_device` server instance.
 * Any NULL / 0 field falls back to its `PDSH_OPEN_DEVICE_DEFAULT_*` value.
 */
typedef struct pdsh_open_device_config {
    uint16_t          port;               /**< HTTPS listening port (default: 8443). */
    const char       *hostname_prefix;    /**< mDNS host prefix (default: "pdsh"). */
    const char       *cert_org;           /**< X.509 Subject O= value (default: "PhoneDSH"). */
    const char       *server_name;        /**< MCP serverInfo.name (default: "pdsh-open-device"). */
    const char       *display_title;      /**< device.meta.title & mDNS instance, 1..40 UTF-8 chars. */
    const char       *chip;               /**< device.meta.chip enum (open-device.md §4.2). */
    const char       *fw_version;         /**< device.meta.fw_version, ASCII ^[0-9A-Za-z._+-]{1,32}$. */
    const char *const *caps;              /**< Optional extra capabilities ("mcp" is always included). */
    size_t            caps_count;         /**< Number of elements in `caps` (max PDSH_OPEN_DEVICE_MAX_CAPS). */
    const char       *logo_json;          /**< Optional compact JSON object for device.meta.logo (<= 2048 B). */
    size_t            max_mcp_body_bytes; /**< Max POST /mcp body size (default: 64 KiB; raise on PSRAM boards if needed). */
    uint32_t          httpd_stack_size;   /**< esp_https_server task stack bytes (default: 8192). */
    uint16_t          max_open_sockets;   /**< Max concurrent TLS sockets (default: 2). */
    uint16_t          max_uri_handlers;   /**< Max HTTPS URI handlers (default: 8). */
    uint16_t          recv_wait_timeout_s;/**< Socket recv timeout in seconds (default: 5). */
    uint16_t          send_wait_timeout_s;/**< Socket send timeout in seconds (default: 10). */
    uint16_t          max_req_hdr_len;    /**< Max HTTP request header bytes (default: 1024; raise for large custom headers). */
} pdsh_open_device_config_t;

#define PDSH_OPEN_DEVICE_CONFIG_DEFAULT()                                       \
    {                                                                           \
        .port                = PDSH_OPEN_DEVICE_DEFAULT_PORT,                   \
        .hostname_prefix     = PDSH_OPEN_DEVICE_DEFAULT_HOST_PREFIX,            \
        .cert_org            = PDSH_OPEN_DEVICE_DEFAULT_CERT_ORG,               \
        .server_name         = PDSH_OPEN_DEVICE_DEFAULT_SERVER_NAME,            \
        .display_title       = PDSH_OPEN_DEVICE_DEFAULT_TITLE,                  \
        .chip                = PDSH_OPEN_DEVICE_DEFAULT_CHIP,                   \
        .fw_version          = PDSH_OPEN_DEVICE_DEFAULT_FW_VERSION,             \
        .caps                = NULL,                                            \
        .caps_count          = 0,                                               \
        .logo_json           = NULL,                                            \
        .max_mcp_body_bytes  = PDSH_OPEN_DEVICE_DEFAULT_MAX_MCP_BODY_BYTES,     \
        .httpd_stack_size    = PDSH_OPEN_DEVICE_DEFAULT_HTTPD_STACK_SIZE,       \
        .max_open_sockets    = PDSH_OPEN_DEVICE_DEFAULT_MAX_OPEN_SOCKETS,       \
        .max_uri_handlers    = PDSH_OPEN_DEVICE_DEFAULT_MAX_URI_HANDLERS,       \
        .recv_wait_timeout_s = PDSH_OPEN_DEVICE_DEFAULT_RECV_TIMEOUT_S,         \
        .send_wait_timeout_s = PDSH_OPEN_DEVICE_DEFAULT_SEND_TIMEOUT_S,         \
        .max_req_hdr_len     = PDSH_OPEN_DEVICE_DEFAULT_MAX_REQ_HDR_LEN,        \
    }

/* ---------------- Lifecycle & Extension Registration ---------------- */

/**
 * Allocate and validate a new `pdsh_open_device` server instance.
 * Does not open NVS or sockets until `pdsh_open_device_start()` (or an identity getter) is called.
 */
esp_err_t pdsh_open_device_create(const pdsh_open_device_config_t *cfg,
                                  pdsh_open_device_handle_t *out_handle);

/**
 * Register a custom MCP tool (validates name, description, handler, and `input_schema_json`).
 * May be called before `pdsh_open_device_start()` or while running.
 */
esp_err_t pdsh_open_device_register_tool(pdsh_open_device_handle_t handle,
                                         const pdsh_open_device_tool_t *tool);

/**
 * Register a custom authenticated HTTPS route (automatically wrapped in Host/Origin/Bearer
 * security middleware). Routes registered before `start()` are mounted on startup and
 * automatically re-mounted after `factory_reset_identity()`; routes registered while running
 * are mounted immediately.
 */
esp_err_t pdsh_open_device_register_route(pdsh_open_device_handle_t handle,
                                          const pdsh_open_device_route_t *route);

/**
 * Load (or create on first boot) NVS "pdsh_id" identity, start the pinned TLS 1.2+ HTTPS
 * server with `/mcp` + all registered custom routes, and advertise `_pdsh-mcp._tcp` over mDNS.
 *
 * Preconditions:
 *   - `nvs_flash_init()` and Wi-Fi / netif are initialized.
 *   - Calling task stack >= 8192 bytes for first-boot ECDSA P-256 certificate generation.
 */
esp_err_t pdsh_open_device_start(pdsh_open_device_handle_t handle);

/**
 * Stop the HTTPS server and withdraw the `_pdsh-mcp._tcp` mDNS service.
 * Persistent identity in NVS "pdsh_id" and registered tools/routes are preserved.
 */
esp_err_t pdsh_open_device_stop(pdsh_open_device_handle_t handle);

/**
 * Stop the server (if running), zeroize secret identity material in RAM, and free all resources.
 */
esp_err_t pdsh_open_device_destroy(pdsh_open_device_handle_t handle);

/**
 * Erase NVS namespace "pdsh_id" (leaving Wi-Fi credentials untouched) and generate a new
 * `device_id`, ECDSA P-256 keypair/cert, SPKI pin, and Bearer token. If the server is
 * running, restarts HTTPS (with all registered routes) and mDNS cleanly.
 */
esp_err_t pdsh_open_device_factory_reset_identity(pdsh_open_device_handle_t handle);

/* ---------------- Identity & Status Accessors ---------------- */

/**
 * Format compact `pdsh-enroll-v1` JSON (<= 512 bytes) into `out_buf`.
 * Loads/creates identity lazily if not yet loaded.
 * SECURITY: NEVER log the returned string over UART/console (contains the Bearer token).
 */
esp_err_t pdsh_open_device_get_enrollment_json(pdsh_open_device_handle_t handle,
                                               char *out_buf,
                                               size_t out_len);

/** Copy canonical mDNS hostname `H` (safe to log/display) into `out_buf`. */
esp_err_t pdsh_open_device_get_hostname(pdsh_open_device_handle_t handle,
                                        char *out_buf,
                                        size_t out_len);

/** Copy RFC 7469 SPKI SHA-256 pin ("sha256/<44-char-b64>", safe to log/display) into `out_buf`. */
esp_err_t pdsh_open_device_get_spki_pin(pdsh_open_device_handle_t handle,
                                        char *out_buf,
                                        size_t out_len);

/** Copy lowercase UUID v4 `device_id` (safe to log/display) into `out_buf`. */
esp_err_t pdsh_open_device_get_device_id(pdsh_open_device_handle_t handle,
                                         char *out_buf,
                                         size_t out_len);

/** Copy monotonic `boot_id` from NVS "pdsh_id" into `out_boot_id`. */
esp_err_t pdsh_open_device_get_boot_id(pdsh_open_device_handle_t handle,
                                       uint32_t *out_boot_id);

/** Return true if the HTTPS server and mDNS advertisement are currently active. */
bool pdsh_open_device_is_running(pdsh_open_device_handle_t handle);

/* ---------------- Shared HTTP, Security & Memory Helpers for Extensions ---------------- */

/**
 * Send a JSON response with `Content-Type: application/json`, `Cache-Control: no-store`,
 * and `Connection: close`.
 */
esp_err_t pdsh_open_device_send_json(httpd_req_t *req,
                                     const char *http_status,
                                     const char *json_body);

/**
 * Send a structured JSON error `{"ok":false,"code":"...","message":"..."}` with
 * `Cache-Control: no-store` and `Connection: close`.
 */
esp_err_t pdsh_open_device_send_error_json(httpd_req_t *req,
                                           const char *http_status,
                                           const char *code,
                                           const char *message);

/**
 * Safely read an HTTP request header into `out` (`*present` set true iff header exists).
 * Returns `ESP_ERR_INVALID_SIZE` if header length >= `out_cap`.
 */
esp_err_t pdsh_open_device_read_header_str(httpd_req_t *req,
                                           const char *name,
                                           char *out,
                                           size_t out_cap,
                                           bool *present);

/**
 * Constant-time byte-string comparison (safe for secrets/tokens; does not short-circuit).
 */
bool pdsh_open_device_constant_time_equals(const char *a,
                                           size_t a_len,
                                           const char *b,
                                           size_t b_len);

/**
 * Allocate a heap buffer preferring PSRAM (`MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT`) when
 * available, falling back seamlessly to internal RAM (`malloc`) on no-PSRAM targets
 * such as ESP32-C3. Free with standard `free()`.
 */
void *pdsh_open_device_alloc_buffer(size_t size);

#ifdef __cplusplus
}
#endif
