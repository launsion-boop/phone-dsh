// SPDX-License-Identifier: MIT
// Reusable PhoneDSH open-device-v1 LAN HTTPS + Streamable HTTP JSON-RPC 2.0 MCP server.
//
// Board-agnostic core:
//   - mDNS `_pdsh-mcp._tcp` (TXT: `profile=pdsh-mcp-1`)
//   - Fail-closed `esp_https_server` (TLS 1.2+, exact Host check, Origin reject 403,
//     constant-time Authorization: Bearer check 401, Cache-Control: no-store)
//   - Streamable HTTP `POST /mcp` (`initialize`, `notifications/initialized`, `ping`,
//     `tools/list`, `tools/call`, built-in `device.meta`)
//   - Extension registration for custom MCP tools and custom authenticated HTTPS routes.

#include "pdsh_open_device.h"

#include <math.h>
#include <new>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

#include "esp_heap_caps.h"
#include "esp_https_server.h"
#include "esp_idf_version.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "mdns.h"

static const char *TAG = "pdsh_open_dev";

static constexpr TickType_t kStateLockTimeout      = pdMS_TO_TICKS(5000);
static constexpr size_t     kMaxToolNameLen        = 64U;
static constexpr size_t     kMaxToolDescLen        = 256U;
static constexpr size_t     kMaxRouteUriLen        = 96U;
static constexpr size_t     kMaxCapNameLen         = 24U;
static constexpr size_t     kMaxExpectedHostLen    = 80U;
static constexpr size_t     kMaxTitleBytes         = 160U;  /* up to 40 4-byte UTF-8 chars */
static constexpr size_t     kMaxFwVersionLen       = 32U;
static constexpr size_t     kMaxServerNameLen      = 48U;
static constexpr size_t     kDefaultToolErrCodeCap = 64U;
static constexpr size_t     kDefaultToolErrMsgCap  = 192U;

static const char *kDefaultEmptySchema =
    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";

static void secure_zero(void *ptr, size_t len) {
    if (!ptr || len == 0) {
        return;
    }
    volatile uint8_t *p = static_cast<volatile uint8_t *>(ptr);
    while (len-- > 0) {
        *p++ = 0;
    }
}

namespace {

class ScopedMutex {
public:
    ScopedMutex(SemaphoreHandle_t mtx, TickType_t timeout) : mtx_(mtx) {
        if (mtx_) {
            locked_ = (xSemaphoreTake(mtx_, timeout) == pdTRUE);
        }
    }
    ~ScopedMutex() { unlock(); }

    ScopedMutex(const ScopedMutex &) = delete;
    ScopedMutex &operator=(const ScopedMutex &) = delete;

    bool locked() const { return locked_; }
    void unlock() {
        if (locked_ && mtx_) {
            xSemaphoreGive(mtx_);
            locked_ = false;
        }
    }

private:
    SemaphoreHandle_t mtx_ = nullptr;
    bool locked_ = false;
};

class ScopedCJson {
public:
    explicit ScopedCJson(cJSON *node = nullptr) : node_(node) {}
    ~ScopedCJson() { reset(); }

    ScopedCJson(const ScopedCJson &) = delete;
    ScopedCJson &operator=(const ScopedCJson &) = delete;

    cJSON *get() const { return node_; }
    explicit operator bool() const { return node_ != nullptr; }

    cJSON *release() {
        cJSON *tmp = node_;
        node_ = nullptr;
        return tmp;
    }

    void reset(cJSON *next = nullptr) {
        if (node_) {
            cJSON_Delete(node_);
        }
        node_ = next;
    }

private:
    cJSON *node_ = nullptr;
};

class ScopedHeapBuf {
public:
    explicit ScopedHeapBuf(void *ptr = nullptr) : ptr_(ptr) {}
    ~ScopedHeapBuf() { reset(); }

    ScopedHeapBuf(const ScopedHeapBuf &) = delete;
    ScopedHeapBuf &operator=(const ScopedHeapBuf &) = delete;

    void *get() const { return ptr_; }
    char *as_char() const { return static_cast<char *>(ptr_); }
    explicit operator bool() const { return ptr_ != nullptr; }

    void reset(void *next = nullptr) {
        if (ptr_) {
            free(ptr_);
        }
        ptr_ = next;
    }

private:
    void *ptr_ = nullptr;
};

struct ToolSlot {
    bool                            used = false;
    char                            name[kMaxToolNameLen + 1] = {0};
    char                            description[kMaxToolDescLen + 1] = {0};
    char                           *schema_json = nullptr;
    pdsh_open_device_tool_handler_t handler = nullptr;
    void                           *user_ctx = nullptr;
};

struct RouteSlot {
    bool                             used = false;
    pdsh_open_device_server         *server = nullptr;
    char                             uri[kMaxRouteUriLen + 1] = {0};
    httpd_method_t                   method = HTTP_POST;
    pdsh_open_device_route_handler_t handler = nullptr;
    void                            *user_ctx = nullptr;
    bool                             skip_bearer_auth = false;
};

}  // namespace

struct pdsh_open_device_server {
    /* Lock hierarchy: lifecycle_mutex -> state_mutex.
     * HTTP request handlers NEVER acquire lifecycle_mutex, preventing AB-BA deadlocks
     * when stop()/destroy()/factory_reset_identity()/register_route() call esp_http_server APIs. */
    SemaphoreHandle_t lifecycle_mutex = nullptr;
    SemaphoreHandle_t state_mutex = nullptr;
    bool              running = false;
    bool              stopping = false;
    bool              identity_ready = false;
    bool              mdns_registered = false;
    httpd_handle_t    httpd = nullptr;

    uint16_t port = PDSH_OPEN_DEVICE_DEFAULT_PORT;
    char     hostname_prefix[36] = PDSH_OPEN_DEVICE_DEFAULT_HOST_PREFIX;
    char     cert_org[44] = PDSH_OPEN_DEVICE_DEFAULT_CERT_ORG;
    char     server_name[kMaxServerNameLen + 1] = PDSH_OPEN_DEVICE_DEFAULT_SERVER_NAME;
    char     display_title[kMaxTitleBytes + 1] = PDSH_OPEN_DEVICE_DEFAULT_TITLE;
    char     chip[24] = PDSH_OPEN_DEVICE_DEFAULT_CHIP;
    char     fw_version[kMaxFwVersionLen + 1] = PDSH_OPEN_DEVICE_DEFAULT_FW_VERSION;
    char     caps[PDSH_OPEN_DEVICE_MAX_CAPS][kMaxCapNameLen] = {{0}};
    size_t   caps_count = 0;
    char    *logo_json = nullptr;

    size_t   max_mcp_body_bytes = PDSH_OPEN_DEVICE_DEFAULT_MAX_MCP_BODY_BYTES;
    uint32_t httpd_stack_size = PDSH_OPEN_DEVICE_DEFAULT_HTTPD_STACK_SIZE;
    uint16_t max_open_sockets = PDSH_OPEN_DEVICE_DEFAULT_MAX_OPEN_SOCKETS;
    uint16_t max_uri_handlers = PDSH_OPEN_DEVICE_DEFAULT_MAX_URI_HANDLERS;
    uint16_t recv_wait_timeout_s = PDSH_OPEN_DEVICE_DEFAULT_RECV_TIMEOUT_S;
    uint16_t send_wait_timeout_s = PDSH_OPEN_DEVICE_DEFAULT_SEND_TIMEOUT_S;
    uint16_t max_req_hdr_len = PDSH_OPEN_DEVICE_DEFAULT_MAX_REQ_HDR_LEN;

    char expected_host[kMaxExpectedHostLen] = {0};
    pdsh_open_device_identity_t id = {};

    /* Slot 0 is reserved conceptually for built-in `device.meta`, so max 63 custom tools. */
    ToolSlot  tools[PDSH_OPEN_DEVICE_MAX_TOOLS - 1];
    size_t    tool_count = 0;

    RouteSlot routes[PDSH_OPEN_DEVICE_MAX_ROUTES];
    size_t    route_count = 0;
};

/* ---------------- Spec validators (open-device.md §4.2–§4.3) ---------------- */

static bool is_valid_chip(const char *chip) {
    static const char *const kAllowedChips[] = {
        "esp32", "esp32s2", "esp32s3", "esp32s31", "esp32c3", "esp32c6",
        "esp32h2", "esp32p4", "rp2040", "nrf52", "stm32", "generic",
    };
    if (!chip) {
        return false;
    }
    for (size_t i = 0; i < sizeof(kAllowedChips) / sizeof(kAllowedChips[0]); ++i) {
        if (strcmp(chip, kAllowedChips[i]) == 0) {
            return true;
        }
    }
    return false;
}

static bool is_valid_cap(const char *cap) {
    static const char *const kAllowedCaps[] = {
        "mcp", "ble_link", "ota", "audio_in", "device_app", "metalio_elf_app",
    };
    if (!cap) {
        return false;
    }
    for (size_t i = 0; i < sizeof(kAllowedCaps) / sizeof(kAllowedCaps[0]); ++i) {
        if (strcmp(cap, kAllowedCaps[i]) == 0) {
            return true;
        }
    }
    return false;
}

static bool is_valid_fw_version(const char *v) {
    if (!v) {
        return false;
    }
    size_t len = strlen(v);
    if (len == 0 || len > kMaxFwVersionLen) {
        return false;
    }
    for (size_t i = 0; i < len; ++i) {
        char c = v[i];
        bool ok = (c >= '0' && c <= '9') ||
                  (c >= 'A' && c <= 'Z') ||
                  (c >= 'a' && c <= 'z') ||
                  c == '.' || c == '_' || c == '+' || c == '-';
        if (!ok) {
            return false;
        }
    }
    return true;
}

static bool is_valid_display_title(const char *title) {
    if (!title) {
        return false;
    }
    size_t bytes = strlen(title);
    if (bytes == 0 || bytes > kMaxTitleBytes) {
        return false;
    }
    size_t codepoints = 0;
    size_t i = 0;
    while (i < bytes) {
        unsigned char c = static_cast<unsigned char>(title[i]);
        if (c < 0x20 || c == 0x7F) {
            return false;
        }
        if (c <= 0x7F) {
            i += 1;
        } else if (c >= 0xC2 && c <= 0xDF) {
            if (i + 1 >= bytes || (title[i + 1] & 0xC0) != 0x80) return false;
            i += 2;
        } else if (c >= 0xE0 && c <= 0xEF) {
            if (i + 2 >= bytes) return false;
            unsigned char c1 = static_cast<unsigned char>(title[i + 1]);
            unsigned char c2 = static_cast<unsigned char>(title[i + 2]);
            if ((c1 & 0xC0) != 0x80 || (c2 & 0xC0) != 0x80) return false;
            if (c == 0xE0 && c1 < 0xA0) return false;
            if (c == 0xED && c1 >= 0xA0) return false;
            i += 3;
        } else if (c >= 0xF0 && c <= 0xF4) {
            if (i + 3 >= bytes) return false;
            unsigned char c1 = static_cast<unsigned char>(title[i + 1]);
            unsigned char c2 = static_cast<unsigned char>(title[i + 2]);
            unsigned char c3 = static_cast<unsigned char>(title[i + 3]);
            if ((c1 & 0xC0) != 0x80 || (c2 & 0xC0) != 0x80 || (c3 & 0xC0) != 0x80) return false;
            if (c == 0xF0 && c1 < 0x90) return false;
            if (c == 0xF4 && c1 > 0x8F) return false;
            i += 4;
        } else {
            return false;
        }
        codepoints++;
    }
    return codepoints >= 1 && codepoints <= 40;
}

static bool is_valid_tool_name(const char *name) {
    if (!name) {
        return false;
    }
    size_t len = strlen(name);
    if (len == 0 || len > kMaxToolNameLen) {
        return false;
    }
    for (size_t i = 0; i < len; ++i) {
        unsigned char c = static_cast<unsigned char>(name[i]);
        bool ok = (c >= 'a' && c <= 'z') ||
                  (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') ||
                  c == '.' || c == '_' || c == '-';
        if (!ok) {
            return false;
        }
    }
    return true;
}

static bool is_valid_logo_json(const char *logo_json) {
    if (!logo_json) {
        return true;
    }
    size_t len = strlen(logo_json);
    if (len == 0 || len > PDSH_OPEN_DEVICE_MAX_LOGO_JSON_BYTES) {
        return false;
    }
    ScopedCJson parsed(cJSON_Parse(logo_json));
    if (!parsed || !cJSON_IsObject(parsed.get())) {
        return false;
    }
    const cJSON *type = cJSON_GetObjectItemCaseSensitive(parsed.get(), "type");
    if (!cJSON_IsString(type) || !type->valuestring) {
        return false;
    }
    if (strcmp(type->valuestring, "vector") != 0 && strcmp(type->valuestring, "preset") != 0) {
        return false;
    }
    return true;
}

static char *dup_string(const char *src) {
    if (!src) {
        return nullptr;
    }
    size_t len = strlen(src);
    char *copy = static_cast<char *>(malloc(len + 1));
    if (!copy) {
        return nullptr;
    }
    memcpy(copy, src, len + 1);
    return copy;
}

/* ---------------- Public shared HTTP, security & memory helpers ---------------- */

void *pdsh_open_device_alloc_buffer(size_t size) {
    if (size == 0) {
        return nullptr;
    }
    void *p = heap_caps_malloc(size, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!p) {
        p = malloc(size);
    }
    return p;
}

bool pdsh_open_device_constant_time_equals(const char *a,
                                           size_t a_len,
                                           const char *b,
                                           size_t b_len) {
    if (!a || !b) {
        return false;
    }
    volatile uint8_t diff = (a_len != b_len) ? 1U : 0U;
    size_t max_len = (a_len > b_len) ? a_len : b_len;
    for (size_t i = 0; i < max_len; ++i) {
        uint8_t ca = (i < a_len) ? static_cast<uint8_t>(static_cast<unsigned char>(a[i])) : 0U;
        uint8_t cb = (i < b_len) ? static_cast<uint8_t>(static_cast<unsigned char>(b[i])) : 0U;
        diff = static_cast<uint8_t>(diff | static_cast<uint8_t>(ca ^ cb));
    }
    return diff == 0U;
}

esp_err_t pdsh_open_device_send_json(httpd_req_t *req,
                                     const char *http_status,
                                     const char *json_body) {
    if (!req || !http_status) {
        return ESP_ERR_INVALID_ARG;
    }
    httpd_resp_set_status(req, http_status);
    httpd_resp_set_type(req, "application/json");
    httpd_resp_set_hdr(req, "Cache-Control", "no-store");
    httpd_resp_set_hdr(req, "Connection", "close");
    return httpd_resp_send(req, json_body, json_body ? HTTPD_RESP_USE_STRLEN : 0);
}

esp_err_t pdsh_open_device_send_error_json(httpd_req_t *req,
                                           const char *http_status,
                                           const char *code,
                                           const char *message) {
    ScopedCJson obj(cJSON_CreateObject());
    if (!obj) {
        return pdsh_open_device_send_json(
            req,
            "500 Internal Server Error",
            "{\"ok\":false,\"code\":\"internal_error\",\"message\":\"oom\"}");
    }
    cJSON_AddBoolToObject(obj.get(), "ok", false);
    cJSON_AddStringToObject(obj.get(), "code", code ? code : "bad_request");
    cJSON_AddStringToObject(obj.get(), "message", message ? message : "");
    ScopedHeapBuf text(cJSON_PrintUnformatted(obj.get()));
    return pdsh_open_device_send_json(
        req,
        http_status,
        text ? text.as_char() : "{\"ok\":false,\"code\":\"internal_error\",\"message\":\"oom\"}");
}

esp_err_t pdsh_open_device_read_header_str(httpd_req_t *req,
                                           const char *name,
                                           char *out,
                                           size_t out_cap,
                                           bool *present) {
    if (!req || !name || !out || out_cap == 0 || !present) {
        return ESP_ERR_INVALID_ARG;
    }
    *present = false;
    out[0] = '\0';
    size_t len = httpd_req_get_hdr_value_len(req, name);
    if (len == 0) {
        return ESP_OK;
    }
    if (len >= out_cap) {
        return ESP_ERR_INVALID_SIZE;
    }
    esp_err_t err = httpd_req_get_hdr_value_str(req, name, out, out_cap);
    if (err == ESP_OK) {
        *present = true;
    }
    return err;
}

/* ---------------- Internal security middleware & JSON-RPC helpers ---------------- */

/* Detect header presence even when the header value is empty (e.g. "Origin: "). */
static bool has_header(httpd_req_t *req, const char *name) {
    if (!req || !name) {
        return false;
    }
    char probe[2] = {0};
    esp_err_t err = httpd_req_get_hdr_value_str(req, name, probe, sizeof(probe));
    return err != ESP_ERR_NOT_FOUND && err != ESP_ERR_INVALID_ARG && err != ESP_ERR_HTTPD_INVALID_REQ;
}

static bool is_valid_mcp_session_id(const char *s) {
    if (!s) {
        return false;
    }
    size_t len = strlen(s);
    if (len == 0 || len > 128U) {
        return false;
    }
    for (size_t i = 0; i < len; ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (c < 0x21U || c > 0x7EU) {
            return false;
        }
    }
    return true;
}

/* Send a structured JSON error and return ESP_FAIL so esp_http_server immediately
 * closes the TLS session without draining unread request body bytes in httpd_req_delete(). */
static esp_err_t send_error_and_close(httpd_req_t *req,
                                      const char *http_status,
                                      const char *code,
                                      const char *message) {
    (void)pdsh_open_device_send_error_json(req, http_status, code, message);
    return ESP_FAIL;
}

static esp_err_t send_rpc_result(httpd_req_t *req, const cJSON *id_item, cJSON *result_obj) {
    ScopedCJson result_guard(result_obj);
    ScopedCJson env(cJSON_CreateObject());
    if (!env) {
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error",
                                                "internal_error", "oom");
    }
    cJSON_AddStringToObject(env.get(), "jsonrpc", "2.0");
    if (id_item) {
        cJSON *id_dup = cJSON_Duplicate(id_item, true);
        if (!id_dup) {
            return pdsh_open_device_send_error_json(req, "500 Internal Server Error",
                                                    "internal_error", "oom");
        }
        cJSON_AddItemToObject(env.get(), "id", id_dup);
    } else {
        cJSON_AddNullToObject(env.get(), "id");
    }
    cJSON_AddItemToObject(env.get(), "result", result_guard.release());
    ScopedHeapBuf text(cJSON_PrintUnformatted(env.get()));
    if (!text) {
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error",
                                                "internal_error", "oom");
    }
    return pdsh_open_device_send_json(req, "200 OK", text.as_char());
}

static esp_err_t send_rpc_error(httpd_req_t *req,
                                const cJSON *id_item,
                                int code,
                                const char *message) {
    ScopedCJson env(cJSON_CreateObject());
    ScopedCJson err_obj(cJSON_CreateObject());
    if (!env || !err_obj) {
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error",
                                                "internal_error", "oom");
    }
    cJSON_AddStringToObject(env.get(), "jsonrpc", "2.0");
    if (id_item) {
        cJSON *id_dup = cJSON_Duplicate(id_item, true);
        if (!id_dup) {
            return pdsh_open_device_send_error_json(req, "500 Internal Server Error",
                                                    "internal_error", "oom");
        }
        cJSON_AddItemToObject(env.get(), "id", id_dup);
    } else {
        cJSON_AddNullToObject(env.get(), "id");
    }
    cJSON_AddNumberToObject(err_obj.get(), "code", code);
    cJSON_AddStringToObject(err_obj.get(), "message", message ? message : "error");
    cJSON_AddItemToObject(env.get(), "error", err_obj.release());
    ScopedHeapBuf text(cJSON_PrintUnformatted(env.get()));
    if (!text) {
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error",
                                                "internal_error", "oom");
    }
    return pdsh_open_device_send_json(req, "200 OK", text.as_char());
}

static esp_err_t send_tool_call_ok(httpd_req_t *req, const cJSON *id_item, cJSON *payload_obj) {
    ScopedCJson payload_guard(payload_obj);
    if (!payload_guard) {
        return send_rpc_error(req, id_item, -32603, "empty tool payload");
    }
    ScopedHeapBuf compact(cJSON_PrintUnformatted(payload_guard.get()));
    if (!compact) {
        return send_rpc_error(req, id_item, -32603, "serialization failed");
    }

    ScopedCJson result(cJSON_CreateObject());
    ScopedCJson content(cJSON_CreateArray());
    ScopedCJson item(cJSON_CreateObject());
    if (!result || !content || !item) {
        return send_rpc_error(req, id_item, -32603, "out of memory");
    }
    cJSON_AddStringToObject(item.get(), "type", "text");
    cJSON_AddStringToObject(item.get(), "text", compact.as_char());
    cJSON_AddItemToArray(content.get(), item.release());
    cJSON_AddItemToObject(result.get(), "content", content.release());
    cJSON_AddItemToObject(result.get(), "structuredContent", payload_guard.release());
    cJSON_AddBoolToObject(result.get(), "isError", false);

    return send_rpc_result(req, id_item, result.release());
}

static esp_err_t send_tool_call_error(httpd_req_t *req,
                                      const cJSON *id_item,
                                      const char *code,
                                      const char *message) {
    ScopedCJson payload(cJSON_CreateObject());
    ScopedCJson result(cJSON_CreateObject());
    ScopedCJson content(cJSON_CreateArray());
    ScopedCJson item(cJSON_CreateObject());
    if (!payload || !result || !content || !item) {
        return send_rpc_error(req, id_item, -32603, "out of memory");
    }

    cJSON_AddBoolToObject(payload.get(), "ok", false);
    cJSON_AddStringToObject(payload.get(), "code", (code && code[0]) ? code : "error");
    cJSON_AddStringToObject(payload.get(), "message", message ? message : "");
    ScopedHeapBuf compact(cJSON_PrintUnformatted(payload.get()));

    cJSON_AddStringToObject(item.get(), "type", "text");
    cJSON_AddStringToObject(item.get(), "text", compact ? compact.as_char() : (message ? message : "error"));
    cJSON_AddItemToArray(content.get(), item.release());
    cJSON_AddItemToObject(result.get(), "content", content.release());
    cJSON_AddItemToObject(result.get(), "structuredContent", payload.release());
    cJSON_AddBoolToObject(result.get(), "isError", true);

    return send_rpc_result(req, id_item, result.release());
}

/* Enforce fail-closed security middleware on every route (`/mcp` and all custom routes):
 *   1. Absent Origin header (403)
 *   2. Exact Host header matching canonical H or H:port (403)
 *   3. Constant-time Authorization: Bearer <token> check (401) when `require_bearer` is true
 * Snapshots expected_host & token briefly under state_mutex, then wipes stack copies. */
static bool verify_request_security(pdsh_open_device_server *srv,
                                    httpd_req_t *req,
                                    bool require_bearer = true) {
    if (!srv || !req) {
        return false;
    }

    /* 1. Reject cross-origin browser requests immediately (even empty Origin header). */
    if (has_header(req, "Origin")) {
        pdsh_open_device_send_error_json(req, "403 Forbidden", "forbidden",
                                         "Origin header not allowed");
        return false;
    }

    char expected_host[kMaxExpectedHostLen] = {0};
    char token_copy[PDSH_OPEN_DEVICE_TOKEN_BUF_LEN] = {0};
    {
        ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
        if (!lock.locked() || !srv->identity_ready || srv->stopping) {
            pdsh_open_device_send_error_json(req, "503 Service Unavailable", "unavailable",
                                             "device service unavailable");
            return false;
        }
        snprintf(expected_host, sizeof(expected_host), "%s", srv->expected_host);
        if (require_bearer) {
            snprintf(token_copy, sizeof(token_copy), "%s", srv->id.token);
        }
    }

    /* 2. Require exact Host header matching canonical H (or H:port when port != 443). */
    size_t host_len = httpd_req_get_hdr_value_len(req, "Host");
    if (host_len == 0 || host_len >= sizeof(expected_host)) {
        secure_zero(token_copy, sizeof(token_copy));
        pdsh_open_device_send_error_json(req, "403 Forbidden", "forbidden",
                                         "missing or invalid Host header");
        return false;
    }
    char host_val[kMaxExpectedHostLen] = {0};
    if (httpd_req_get_hdr_value_str(req, "Host", host_val, sizeof(host_val)) != ESP_OK ||
        strcmp(host_val, expected_host) != 0) {
        secure_zero(token_copy, sizeof(token_copy));
        pdsh_open_device_send_error_json(req, "403 Forbidden", "forbidden",
                                         "Host header mismatch");
        return false;
    }

    if (!require_bearer) {
        return true;
    }

    /* 3. Constant-time Authorization: Bearer <token> verification. NEVER log header value. */
    char expected_auth[8 + PDSH_OPEN_DEVICE_TOKEN_BUF_LEN] = {0};
    int exp_len = snprintf(expected_auth, sizeof(expected_auth), "Bearer %s", token_copy);
    secure_zero(token_copy, sizeof(token_copy));

    size_t auth_len = httpd_req_get_hdr_value_len(req, "Authorization");
    char auth_val[160] = {0};
    bool authorized = false;
    if (auth_len > 0 && auth_len < sizeof(auth_val) &&
        httpd_req_get_hdr_value_str(req, "Authorization", auth_val, sizeof(auth_val)) == ESP_OK &&
        exp_len > 0) {
        authorized = pdsh_open_device_constant_time_equals(
            auth_val, auth_len, expected_auth, static_cast<size_t>(exp_len));
    }
    secure_zero(auth_val, sizeof(auth_val));
    secure_zero(expected_auth, sizeof(expected_auth));

    if (!authorized) {
        pdsh_open_device_send_error_json(req, "401 Unauthorized", "unauthorized",
                                         "missing or invalid Bearer token");
        return false;
    }
    return true;
}

/* ---------------- Built-in `device.meta` & `tools/list` builders ---------------- */

static cJSON *build_device_meta_locked(const pdsh_open_device_server *srv) {
    ScopedCJson meta(cJSON_CreateObject());
    ScopedCJson caps(cJSON_CreateArray());
    if (!meta || !caps) {
        return nullptr;
    }

    cJSON_AddNumberToObject(meta.get(), "v", 1);
    cJSON_AddStringToObject(meta.get(), "device_id", srv->id.device_id);
    cJSON_AddStringToObject(meta.get(), "title", srv->display_title);
    cJSON_AddStringToObject(meta.get(), "chip", srv->chip);
    cJSON_AddStringToObject(meta.get(), "fw_version", srv->fw_version);

    for (size_t i = 0; i < srv->caps_count; ++i) {
        cJSON *cap_str = cJSON_CreateString(srv->caps[i]);
        if (!cap_str) {
            return nullptr;
        }
        cJSON_AddItemToArray(caps.get(), cap_str);
    }
    cJSON_AddItemToObject(meta.get(), "caps", caps.release());

    if (srv->logo_json) {
        cJSON *logo = cJSON_Parse(srv->logo_json);
        if (logo && cJSON_IsObject(logo)) {
            cJSON_AddItemToObject(meta.get(), "logo", logo);
        } else {
            cJSON_Delete(logo);
        }
    }

    return meta.release();
}

static cJSON *build_tools_list_locked(const pdsh_open_device_server *srv) {
    ScopedCJson tools(cJSON_CreateArray());
    if (!tools) {
        return nullptr;
    }

    /* Built-in `device.meta` tool (slot 0). */
    {
        ScopedCJson t(cJSON_CreateObject());
        ScopedCJson schema(cJSON_Parse(kDefaultEmptySchema));
        if (!t || !schema) {
            return nullptr;
        }
        cJSON_AddStringToObject(t.get(), "name", "device.meta");
        cJSON_AddStringToObject(t.get(), "description",
                                "Return open-device-v1 device metadata, capabilities, and optional logo.");
        cJSON_AddItemToObject(t.get(), "inputSchema", schema.release());
        cJSON_AddItemToArray(tools.get(), t.release());
    }

    /* Registered custom tools. */
    for (size_t i = 0; i < srv->tool_count; ++i) {
        const ToolSlot &slot = srv->tools[i];
        if (!slot.used) {
            continue;
        }
        ScopedCJson t(cJSON_CreateObject());
        ScopedCJson schema(cJSON_Parse(slot.schema_json ? slot.schema_json : kDefaultEmptySchema));
        if (!t || !schema) {
            return nullptr;
        }
        cJSON_AddStringToObject(t.get(), "name", slot.name);
        cJSON_AddStringToObject(t.get(), "description", slot.description);
        cJSON_AddItemToObject(t.get(), "inputSchema", schema.release());
        cJSON_AddItemToArray(tools.get(), t.release());
    }

    return tools.release();
}

/* ---------------- HTTPS endpoint handlers ---------------- */

static esp_err_t auth_route_trampoline(httpd_req_t *req) {
    RouteSlot *slot = static_cast<RouteSlot *>(req->user_ctx);
    if (!slot || !slot->used || !slot->server || !slot->handler) {
        return send_error_and_close(req, "500 Internal Server Error",
                                    "internal_error", "invalid route");
    }
    if (!verify_request_security(slot->server, req, !slot->skip_bearer_auth)) {
        /* Return ESP_FAIL so esp_http_server closes the socket without draining unread body. */
        return ESP_FAIL;
    }
    return slot->handler(req, slot->user_ctx);
}

static esp_err_t mcp_post_handler(httpd_req_t *req) {
    pdsh_open_device_server *srv = static_cast<pdsh_open_device_server *>(req->user_ctx);
    if (!srv) {
        return send_error_and_close(req, "500 Internal Server Error",
                                    "internal_error", "missing server context");
    }

    if (!verify_request_security(srv, req)) {
        return ESP_FAIL;
    }

    if (has_header(req, "Transfer-Encoding")) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "Transfer-Encoding not supported");
    }

    if (has_header(req, "Mcp-Session-Id")) {
        char sess_id[130] = {0};
        bool has_sess = false;
        if (pdsh_open_device_read_header_str(req, "Mcp-Session-Id",
                                             sess_id, sizeof(sess_id), &has_sess) != ESP_OK ||
            !has_sess || !is_valid_mcp_session_id(sess_id)) {
            return send_error_and_close(req, "400 Bad Request", "bad_request",
                                        "invalid Mcp-Session-Id");
        }
    }

    if (req->content_len == 0) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "empty body");
    }
    if (req->content_len > srv->max_mcp_body_bytes) {
        return send_error_and_close(req, "413 Content Too Large", "payload_too_large",
                                    "request body too large");
    }

    ScopedHeapBuf body(pdsh_open_device_alloc_buffer(req->content_len + 1));
    if (!body) {
        return send_error_and_close(req, "500 Internal Server Error",
                                    "internal_error", "out of memory");
    }

    size_t received = 0;
    while (received < req->content_len) {
        int r = httpd_req_recv(req, body.as_char() + received, req->content_len - received);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) {
                return send_error_and_close(req, "408 Request Timeout", "bad_request",
                                            "request body timed out");
            }
            if (r == 0 || r == HTTPD_SOCK_ERR_FAIL) {
                /* Peer closed/reset TCP connection mid-body; close socket cleanly without purge. */
                return ESP_FAIL;
            }
            return send_error_and_close(req, "400 Bad Request", "bad_request",
                                        "incomplete request body");
        }
        received += static_cast<size_t>(r);
    }
    body.as_char()[received] = '\0';

    if (memchr(body.as_char(), '\0', received) != nullptr) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "invalid JSON");
    }

    const char *parse_end = nullptr;
    ScopedCJson msg(cJSON_ParseWithLengthOpts(body.as_char(), received, &parse_end, 0));
    bool trailing_garbage = false;
    if (msg && parse_end) {
        const char *end_limit = body.as_char() + received;
        while (parse_end < end_limit) {
            char c = *parse_end++;
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') {
                trailing_garbage = true;
                break;
            }
        }
    }
    body.reset();  /* Release raw body buffer immediately before constructing response. */
    if (!msg || trailing_garbage || !cJSON_IsObject(msg.get())) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "invalid JSON");
    }

    const cJSON *jsonrpc = cJSON_GetObjectItemCaseSensitive(msg.get(), "jsonrpc");
    const cJSON *method  = cJSON_GetObjectItemCaseSensitive(msg.get(), "method");
    const cJSON *id_item = cJSON_GetObjectItemCaseSensitive(msg.get(), "id");
    if (!cJSON_IsString(jsonrpc) || strcmp(jsonrpc->valuestring, "2.0") != 0 ||
        !cJSON_IsString(method)) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "invalid JSON-RPC 2.0 envelope");
    }

    /* JSON-RPC notification (e.g. `notifications/initialized`): no `id` -> HTTP 202. */
    if (!id_item) {
        httpd_resp_set_status(req, "202 Accepted");
        httpd_resp_set_hdr(req, "Cache-Control", "no-store");
        httpd_resp_set_hdr(req, "Connection", "close");
        return httpd_resp_send(req, "", 0);
    }

    bool valid_id = cJSON_IsString(id_item);
    if (!valid_id && cJSON_IsNumber(id_item)) {
        double d = id_item->valuedouble;
        valid_id = isfinite(d) && (trunc(d) == d) &&
                   d >= -9007199254740991.0 && d <= 9007199254740991.0;
    }
    if (!valid_id) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "invalid JSON-RPC id");
    }

    const cJSON *params = cJSON_GetObjectItemCaseSensitive(msg.get(), "params");
    if (params && !cJSON_IsObject(params)) {
        return send_rpc_error(req, id_item, -32602, "params must be an object");
    }

    const char *m = method->valuestring;

    if (strcmp(m, "initialize") == 0) {
        const char *ver = "2025-06-18";
        if (params) {
            const cJSON *pv = cJSON_GetObjectItemCaseSensitive(params, "protocolVersion");
            if (cJSON_IsString(pv) &&
                (strcmp(pv->valuestring, "2024-11-05") == 0 ||
                 strcmp(pv->valuestring, "2025-03-26") == 0 ||
                 strcmp(pv->valuestring, "2025-06-18") == 0 ||
                 strcmp(pv->valuestring, "2025-11-25") == 0)) {
                ver = pv->valuestring;
            }
        }
        ScopedCJson init(cJSON_CreateObject());
        ScopedCJson caps(cJSON_CreateObject());
        ScopedCJson tools_cap(cJSON_CreateObject());
        ScopedCJson info(cJSON_CreateObject());
        if (!init || !caps || !tools_cap || !info) {
            return send_rpc_error(req, id_item, -32603, "out of memory");
        }
        cJSON_AddStringToObject(init.get(), "protocolVersion", ver);
        cJSON_AddBoolToObject(tools_cap.get(), "listChanged", false);
        cJSON_AddItemToObject(caps.get(), "tools", tools_cap.release());
        cJSON_AddItemToObject(init.get(), "capabilities", caps.release());
        cJSON_AddStringToObject(info.get(), "name", srv->server_name);
        cJSON_AddStringToObject(info.get(), "version", srv->fw_version);
        cJSON_AddItemToObject(init.get(), "serverInfo", info.release());
        return send_rpc_result(req, id_item, init.release());
    }

    if (strcmp(m, "ping") == 0) {
        ScopedCJson empty(cJSON_CreateObject());
        if (!empty) {
            return send_rpc_error(req, id_item, -32603, "out of memory");
        }
        return send_rpc_result(req, id_item, empty.release());
    }

    if (strcmp(m, "tools/list") == 0) {
        ScopedCJson tools_arr;
        {
            ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
            if (!lock.locked() || srv->stopping) {
                return send_rpc_error(req, id_item, -32603, "server busy");
            }
            tools_arr.reset(build_tools_list_locked(srv));
        }
        ScopedCJson obj(cJSON_CreateObject());
        if (!tools_arr || !obj) {
            return send_rpc_error(req, id_item, -32603, "out of memory");
        }
        cJSON_AddItemToObject(obj.get(), "tools", tools_arr.release());
        return send_rpc_result(req, id_item, obj.release());
    }

    if (strcmp(m, "tools/call") == 0) {
        const cJSON *tname = params ? cJSON_GetObjectItemCaseSensitive(params, "name") : nullptr;
        const cJSON *targs = params ? cJSON_GetObjectItemCaseSensitive(params, "arguments") : nullptr;
        if (!cJSON_IsString(tname)) {
            return send_rpc_error(req, id_item, -32602, "missing tool name");
        }
        if (targs && !cJSON_IsObject(targs)) {
            return send_rpc_error(req, id_item, -32602, "arguments must be an object");
        }

        if (strcmp(tname->valuestring, "device.meta") == 0) {
            if (targs && targs->child != nullptr) {
                return send_tool_call_error(req, id_item, "bad_request", "unexpected arguments");
            }
            ScopedCJson meta;
            {
                ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
                if (!lock.locked() || !srv->identity_ready || srv->stopping) {
                    return send_rpc_error(req, id_item, -32603, "server busy");
                }
                meta.reset(build_device_meta_locked(srv));
            }
            if (!meta) {
                return send_rpc_error(req, id_item, -32603, "out of memory");
            }
            return send_tool_call_ok(req, id_item, meta.release());
        }

        /* Look up registered custom tool briefly under mutex, then invoke outside lock. */
        pdsh_open_device_tool_handler_t handler = nullptr;
        void *user_ctx = nullptr;
        {
            ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
            if (!lock.locked() || srv->stopping) {
                return send_rpc_error(req, id_item, -32603, "server busy");
            }
            for (size_t i = 0; i < srv->tool_count; ++i) {
                if (srv->tools[i].used &&
                    strcmp(srv->tools[i].name, tname->valuestring) == 0) {
                    handler = srv->tools[i].handler;
                    user_ctx = srv->tools[i].user_ctx;
                    break;
                }
            }
        }

        if (!handler) {
            return send_tool_call_error(req, id_item, "unknown_tool", "unknown tool name");
        }

        ScopedCJson empty_args;
        const cJSON *effective_args = targs;
        if (!effective_args) {
            empty_args.reset(cJSON_CreateObject());
            if (!empty_args) {
                return send_rpc_error(req, id_item, -32603, "out of memory");
            }
            effective_args = empty_args.get();
        }

        cJSON *tool_result = nullptr;
        char err_code[kDefaultToolErrCodeCap] = {0};
        char err_msg[kDefaultToolErrMsgCap] = {0};
        esp_err_t herr = handler(effective_args,
                                 user_ctx,
                                 &tool_result,
                                 err_code,
                                 sizeof(err_code),
                                 err_msg,
                                 sizeof(err_msg));
        if (herr == ESP_OK && tool_result != nullptr) {
            return send_tool_call_ok(req, id_item, tool_result);
        }
        cJSON_Delete(tool_result);
        return send_tool_call_error(req,
                                    id_item,
                                    err_code[0] ? err_code : "tool_error",
                                    err_msg[0] ? err_msg : esp_err_to_name(herr));
    }

    return send_rpc_error(req, id_item, -32601, "method not found");
}

/* ---------------- mDNS & HTTPS lifecycle helpers (caller holds state_mutex) ---------------- */

static void update_expected_host_locked(pdsh_open_device_server *srv) {
    if (srv->port == 443) {
        snprintf(srv->expected_host, sizeof(srv->expected_host), "%s", srv->id.hostname);
    } else {
        snprintf(srv->expected_host, sizeof(srv->expected_host), "%s:%u",
                 srv->id.hostname, static_cast<unsigned>(srv->port));
    }
}

static esp_err_t ensure_identity_loaded_locked(pdsh_open_device_server *srv) {
    if (srv->identity_ready) {
        return ESP_OK;
    }
    pdsh_open_device_identity_config_t id_cfg = {
        .hostname_prefix = srv->hostname_prefix,
        .cert_org        = srv->cert_org,
    };
    esp_err_t err = pdsh_open_device_identity_load_or_create(&id_cfg, &srv->id);
    if (err != ESP_OK) {
        return err;
    }
    srv->identity_ready = true;
    update_expected_host_locked(srv);
    return ESP_OK;
}

static esp_err_t mount_route(httpd_handle_t httpd, RouteSlot *slot) {
    httpd_uri_t uri_cfg = {};
    uri_cfg.uri      = slot->uri;
    uri_cfg.method   = slot->method;
    uri_cfg.handler  = auth_route_trampoline;
    uri_cfg.user_ctx = slot;
    return httpd_register_uri_handler(httpd, &uri_cfg);
}

/* Truncate a valid UTF-8 string to at most `max_bytes` bytes on a UTF-8 codepoint boundary.
 * Used to keep DNS-SD service instance names within the 1..63-byte RFC 6763 / lan-mcp.md bound. */
static void truncate_utf8_bytes(const char *src, char *dst, size_t max_bytes) {
    if (!dst || max_bytes == 0) {
        return;
    }
    dst[0] = '\0';
    if (!src) {
        return;
    }
    size_t len = strlen(src);
    if (len <= max_bytes) {
        memcpy(dst, src, len + 1);
        return;
    }
    size_t cut = max_bytes;
    while (cut > 0 && (static_cast<unsigned char>(src[cut]) & 0xC0) == 0x80) {
        --cut;
    }
    memcpy(dst, src, cut);
    dst[cut] = '\0';
}

/* Caller holds lifecycle_mutex and does NOT hold state_mutex. */
static esp_err_t start_mdns_lifecycle(pdsh_open_device_server *srv) {
    char short_host[PDSH_OPEN_DEVICE_HOSTNAME_MAX_LEN] = {0};
    char instance_name[64] = {0};
    uint16_t port = 0;
    {
        ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
        if (!lock.locked() || !srv->identity_ready) {
            return ESP_ERR_INVALID_STATE;
        }
        snprintf(short_host, sizeof(short_host), "%s", srv->id.short_hostname);
        truncate_utf8_bytes(srv->display_title, instance_name, 63);
        if (instance_name[0] == '\0') {
            truncate_utf8_bytes(srv->id.short_hostname, instance_name, 63);
        }
        port = srv->port;
    }

    esp_err_t err = mdns_init();
    if (err != ESP_OK && err != ESP_ERR_INVALID_STATE) {
        ESP_LOGE(TAG, "mdns_init failed: %s", esp_err_to_name(err));
        return err;
    }

    err = mdns_hostname_set(short_host);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "mdns_hostname_set(%s) failed: %s", short_host, esp_err_to_name(err));
        return err;
    }

    (void)mdns_instance_name_set(instance_name);

    mdns_txt_item_t txt[1] = {
        {"profile", "pdsh-mcp-1"},
    };
    (void)mdns_service_remove("_pdsh-mcp", "_tcp");
    err = mdns_service_add(instance_name, "_pdsh-mcp", "_tcp", port, txt, 1);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "mdns_service_add(_pdsh-mcp._tcp) failed: %s", esp_err_to_name(err));
        return err;
    }

    ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
    if (lock.locked()) {
        srv->mdns_registered = true;
    }
    return ESP_OK;
}

/* Caller holds lifecycle_mutex and does NOT hold state_mutex.
 * Because httpd is not yet running and lifecycle_mutex serializes factory_reset/destroy,
 * srv->id cert/key buffers remain stable for the entire lifetime of the started server. */
static esp_err_t start_https_lifecycle(pdsh_open_device_server *srv) {
    httpd_ssl_config_t conf = HTTPD_SSL_CONFIG_DEFAULT();
    size_t route_count = 0;
    char expected_host[kMaxExpectedHostLen] = {0};
    char spki_pin[PDSH_OPEN_DEVICE_SPKI_PIN_BUF_LEN] = {0};

    {
        ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
        if (!lock.locked() || !srv->identity_ready) {
            return ESP_ERR_INVALID_STATE;
        }
        route_count = srv->route_count;
        uint16_t min_handlers = static_cast<uint16_t>(route_count + 1U);
        uint16_t max_handlers = (srv->max_uri_handlers >= min_handlers)
                                    ? srv->max_uri_handlers
                                    : min_handlers;

        conf.port_secure = srv->port;
        conf.transport_mode = HTTPD_SSL_TRANSPORT_SECURE;
        conf.servercert = reinterpret_cast<const uint8_t *>(srv->id.cert_pem);
        conf.servercert_len = srv->id.cert_pem_len;
        conf.prvtkey_pem = reinterpret_cast<const uint8_t *>(srv->id.key_pem);
        conf.prvtkey_len = srv->id.key_pem_len;
        conf.tls_handshake_timeout_ms = 5000;
        conf.httpd.stack_size = srv->httpd_stack_size;
        conf.httpd.max_open_sockets = srv->max_open_sockets;
        conf.httpd.max_uri_handlers = max_handlers;
        conf.httpd.recv_wait_timeout = srv->recv_wait_timeout_s;
        conf.httpd.send_wait_timeout = srv->send_wait_timeout_s;
        conf.httpd.lru_purge_enable = true;
#if ESP_IDF_VERSION >= ESP_IDF_VERSION_VAL(5, 4, 0)
        if (srv->max_req_hdr_len > conf.httpd.max_req_hdr_len) {
            conf.httpd.max_req_hdr_len = srv->max_req_hdr_len;
        }
#endif
        snprintf(expected_host, sizeof(expected_host), "%s", srv->expected_host);
        snprintf(spki_pin, sizeof(spki_pin), "%s", srv->id.spki_pin);
    }

    httpd_handle_t httpd = nullptr;
    esp_err_t err = httpd_ssl_start(&httpd, &conf);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "httpd_ssl_start failed: %s", esp_err_to_name(err));
        return err;
    }

    httpd_uri_t mcp_uri = {};
    mcp_uri.uri      = "/mcp";
    mcp_uri.method   = HTTP_POST;
    mcp_uri.handler  = mcp_post_handler;
    mcp_uri.user_ctx = srv;
    err = httpd_register_uri_handler(httpd, &mcp_uri);

    for (size_t i = 0; err == ESP_OK && i < route_count; ++i) {
        if (srv->routes[i].used) {
            err = mount_route(httpd, &srv->routes[i]);
        }
    }

    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Failed registering HTTPS handlers: %s", esp_err_to_name(err));
        (void)httpd_ssl_stop(httpd);
        return err;
    }

    {
        ScopedMutex lock(srv->state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            (void)httpd_ssl_stop(httpd);
            return ESP_ERR_TIMEOUT;
        }
        srv->httpd = httpd;
    }

    ESP_LOGI(TAG, "Listening on https://%s/mcp (SPKI pin: %s)", expected_host, spki_pin);
    return ESP_OK;
}

/* Stop mDNS + HTTPS cleanly without holding state_mutex across httpd_ssl_stop().
 * In-flight HTTP handlers see `stopping == true`, fail closed immediately, and
 * never deadlock waiting for state_mutex while httpd_ssl_stop() joins the httpd task.
 * Caller holds lifecycle_mutex. */
static void stop_server_lifecycle(pdsh_open_device_server *srv) {
    httpd_handle_t httpd_to_stop = nullptr;
    bool had_mdns = false;

    {
        ScopedMutex lock(srv->state_mutex, portMAX_DELAY);
        if (lock.locked()) {
            srv->stopping = true;
            srv->running = false;
            httpd_to_stop = srv->httpd;
            srv->httpd = nullptr;
            had_mdns = srv->mdns_registered;
            srv->mdns_registered = false;
        }
    }

    if (had_mdns) {
        (void)mdns_service_remove("_pdsh-mcp", "_tcp");
    }
    if (httpd_to_stop) {
        (void)httpd_ssl_stop(httpd_to_stop);
    }

    {
        ScopedMutex lock(srv->state_mutex, portMAX_DELAY);
        if (lock.locked()) {
            srv->stopping = false;
        }
    }
}

/* ---------------- Public C API ---------------- */

esp_err_t pdsh_open_device_create(const pdsh_open_device_config_t *cfg,
                                  pdsh_open_device_handle_t *out_handle) {
    if (!out_handle) {
        return ESP_ERR_INVALID_ARG;
    }
    *out_handle = nullptr;

    pdsh_open_device_config_t defaults = PDSH_OPEN_DEVICE_CONFIG_DEFAULT();
    const pdsh_open_device_config_t *c = cfg ? cfg : &defaults;

    const char *prefix = (c->hostname_prefix && c->hostname_prefix[0])
                             ? c->hostname_prefix
                             : PDSH_OPEN_DEVICE_DEFAULT_HOST_PREFIX;
    const char *org = (c->cert_org && c->cert_org[0])
                          ? c->cert_org
                          : PDSH_OPEN_DEVICE_DEFAULT_CERT_ORG;
    const char *server_name = (c->server_name && c->server_name[0])
                                  ? c->server_name
                                  : PDSH_OPEN_DEVICE_DEFAULT_SERVER_NAME;
    const char *title = (c->display_title && c->display_title[0])
                            ? c->display_title
                            : PDSH_OPEN_DEVICE_DEFAULT_TITLE;
    const char *chip = (c->chip && c->chip[0]) ? c->chip : PDSH_OPEN_DEVICE_DEFAULT_CHIP;
    const char *fw_ver = (c->fw_version && c->fw_version[0])
                             ? c->fw_version
                             : PDSH_OPEN_DEVICE_DEFAULT_FW_VERSION;

    if (!pdsh_open_device_is_valid_hostname_prefix(prefix) ||
        !pdsh_open_device_is_valid_cert_org(org) ||
        !is_valid_display_title(title) ||
        !is_valid_chip(chip) ||
        !is_valid_fw_version(fw_ver) ||
        !is_valid_logo_json(c->logo_json) ||
        strlen(server_name) > kMaxServerNameLen ||
        c->caps_count > PDSH_OPEN_DEVICE_MAX_CAPS) {
        return ESP_ERR_INVALID_ARG;
    }

    pdsh_open_device_server *srv = new (std::nothrow) pdsh_open_device_server();
    if (!srv) {
        return ESP_ERR_NO_MEM;
    }

    srv->lifecycle_mutex = xSemaphoreCreateMutex();
    srv->state_mutex = xSemaphoreCreateMutex();
    if (!srv->lifecycle_mutex || !srv->state_mutex) {
        if (srv->lifecycle_mutex) {
            vSemaphoreDelete(srv->lifecycle_mutex);
        }
        if (srv->state_mutex) {
            vSemaphoreDelete(srv->state_mutex);
        }
        delete srv;
        return ESP_ERR_NO_MEM;
    }

    srv->port = (c->port != 0) ? c->port : PDSH_OPEN_DEVICE_DEFAULT_PORT;
    snprintf(srv->hostname_prefix, sizeof(srv->hostname_prefix), "%s", prefix);
    snprintf(srv->cert_org, sizeof(srv->cert_org), "%s", org);
    snprintf(srv->server_name, sizeof(srv->server_name), "%s", server_name);
    snprintf(srv->display_title, sizeof(srv->display_title), "%s", title);
    snprintf(srv->chip, sizeof(srv->chip), "%s", chip);
    snprintf(srv->fw_version, sizeof(srv->fw_version), "%s", fw_ver);

    /* Always include "mcp" in deduplicated `caps`. */
    snprintf(srv->caps[0], sizeof(srv->caps[0]), "mcp");
    srv->caps_count = 1;
    for (size_t i = 0; i < c->caps_count; ++i) {
        const char *cap = c->caps ? c->caps[i] : nullptr;
        if (!is_valid_cap(cap)) {
            pdsh_open_device_destroy(srv);
            return ESP_ERR_INVALID_ARG;
        }
        bool dup = false;
        for (size_t j = 0; j < srv->caps_count; ++j) {
            if (strcmp(srv->caps[j], cap) == 0) {
                dup = true;
                break;
            }
        }
        if (!dup) {
            if (srv->caps_count >= PDSH_OPEN_DEVICE_MAX_CAPS) {
                pdsh_open_device_destroy(srv);
                return ESP_ERR_INVALID_ARG;
            }
            snprintf(srv->caps[srv->caps_count], sizeof(srv->caps[0]), "%s", cap);
            srv->caps_count++;
        }
    }

    if (c->logo_json) {
        srv->logo_json = dup_string(c->logo_json);
        if (!srv->logo_json) {
            pdsh_open_device_destroy(srv);
            return ESP_ERR_NO_MEM;
        }
    }

    srv->max_mcp_body_bytes = (c->max_mcp_body_bytes != 0)
                                  ? c->max_mcp_body_bytes
                                  : PDSH_OPEN_DEVICE_DEFAULT_MAX_MCP_BODY_BYTES;
    srv->httpd_stack_size = (c->httpd_stack_size != 0)
                                ? c->httpd_stack_size
                                : PDSH_OPEN_DEVICE_DEFAULT_HTTPD_STACK_SIZE;
    srv->max_open_sockets = (c->max_open_sockets != 0)
                                ? c->max_open_sockets
                                : PDSH_OPEN_DEVICE_DEFAULT_MAX_OPEN_SOCKETS;
    srv->max_uri_handlers = (c->max_uri_handlers != 0)
                                ? c->max_uri_handlers
                                : PDSH_OPEN_DEVICE_DEFAULT_MAX_URI_HANDLERS;
    srv->recv_wait_timeout_s = (c->recv_wait_timeout_s != 0)
                                   ? c->recv_wait_timeout_s
                                   : PDSH_OPEN_DEVICE_DEFAULT_RECV_TIMEOUT_S;
    srv->send_wait_timeout_s = (c->send_wait_timeout_s != 0)
                                   ? c->send_wait_timeout_s
                                   : PDSH_OPEN_DEVICE_DEFAULT_SEND_TIMEOUT_S;
    srv->max_req_hdr_len = (c->max_req_hdr_len != 0)
                               ? c->max_req_hdr_len
                               : PDSH_OPEN_DEVICE_DEFAULT_MAX_REQ_HDR_LEN;

    *out_handle = srv;
    return ESP_OK;
}

esp_err_t pdsh_open_device_register_tool(pdsh_open_device_handle_t handle,
                                         const pdsh_open_device_tool_t *tool) {
    if (!handle || !tool || !tool->handler || !is_valid_tool_name(tool->name) ||
        !tool->description || strlen(tool->description) > kMaxToolDescLen) {
        return ESP_ERR_INVALID_ARG;
    }
    if (strcmp(tool->name, "device.meta") == 0) {
        return ESP_ERR_INVALID_ARG;
    }

    const char *schema_src = tool->input_schema_json ? tool->input_schema_json : kDefaultEmptySchema;
    ScopedCJson parsed(cJSON_Parse(schema_src));
    if (!parsed || !cJSON_IsObject(parsed.get())) {
        return ESP_ERR_INVALID_ARG;
    }
    ScopedHeapBuf canonical_schema(cJSON_PrintUnformatted(parsed.get()));
    if (!canonical_schema) {
        return ESP_ERR_NO_MEM;
    }

    ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }

    for (size_t i = 0; i < handle->tool_count; ++i) {
        if (handle->tools[i].used && strcmp(handle->tools[i].name, tool->name) == 0) {
            return ESP_ERR_INVALID_STATE;
        }
    }
    if (handle->tool_count >= (PDSH_OPEN_DEVICE_MAX_TOOLS - 1)) {
        return ESP_ERR_NO_MEM;
    }

    ToolSlot &slot = handle->tools[handle->tool_count];
    slot.used = true;
    snprintf(slot.name, sizeof(slot.name), "%s", tool->name);
    snprintf(slot.description, sizeof(slot.description), "%s", tool->description);
    slot.schema_json = dup_string(canonical_schema.as_char());
    if (!slot.schema_json) {
        slot.used = false;
        return ESP_ERR_NO_MEM;
    }
    slot.handler = tool->handler;
    slot.user_ctx = tool->user_ctx;
    handle->tool_count++;
    return ESP_OK;
}

esp_err_t pdsh_open_device_register_route(pdsh_open_device_handle_t handle,
                                          const pdsh_open_device_route_t *route) {
    if (!handle || !route || !route->uri || !route->handler ||
        route->uri[0] != '/' || strlen(route->uri) > kMaxRouteUriLen) {
        return ESP_ERR_INVALID_ARG;
    }
    if (strcmp(route->uri, "/mcp") == 0) {
        return ESP_ERR_INVALID_ARG;
    }

    ScopedMutex life_lock(handle->lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }

    size_t slot_idx = 0;
    httpd_handle_t live_httpd = nullptr;
    {
        ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return ESP_ERR_TIMEOUT;
        }

        for (size_t i = 0; i < handle->route_count; ++i) {
            if (handle->routes[i].used &&
                handle->routes[i].method == route->method &&
                strcmp(handle->routes[i].uri, route->uri) == 0) {
                return ESP_ERR_INVALID_STATE;
            }
        }
        if (handle->route_count >= PDSH_OPEN_DEVICE_MAX_ROUTES) {
            return ESP_ERR_NO_MEM;
        }

        slot_idx = handle->route_count;
        RouteSlot &slot = handle->routes[slot_idx];
        slot.used = true;
        slot.server = handle;
        snprintf(slot.uri, sizeof(slot.uri), "%s", route->uri);
        slot.method = route->method;
        slot.handler = route->handler;
        slot.user_ctx = route->user_ctx;
        slot.skip_bearer_auth = route->skip_bearer_auth;

        if (handle->running && handle->httpd) {
            live_httpd = handle->httpd;
        } else {
            handle->route_count++;
            return ESP_OK;
        }
    }

    /* Mount into running httpd WITHOUT holding state_mutex to avoid AB-BA deadlock. */
    esp_err_t err = mount_route(live_httpd, &handle->routes[slot_idx]);

    ScopedMutex lock(handle->state_mutex, portMAX_DELAY);
    if (err != ESP_OK) {
        handle->routes[slot_idx].used = false;
        return err;
    }
    handle->route_count++;
    return ESP_OK;
}

esp_err_t pdsh_open_device_start(pdsh_open_device_handle_t handle) {
    if (!handle) {
        return ESP_ERR_INVALID_ARG;
    }

    ScopedMutex life_lock(handle->lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }

    {
        ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return ESP_ERR_TIMEOUT;
        }
        if (handle->running) {
            return ESP_OK;
        }
        esp_err_t err = ensure_identity_loaded_locked(handle);
        if (err != ESP_OK) {
            return err;
        }
    }

    esp_err_t err = start_https_lifecycle(handle);
    if (err != ESP_OK) {
        return err;
    }

    err = start_mdns_lifecycle(handle);
    if (err != ESP_OK) {
        stop_server_lifecycle(handle);
        return err;
    }

    ScopedMutex lock(handle->state_mutex, portMAX_DELAY);
    handle->running = true;
    return ESP_OK;
}

esp_err_t pdsh_open_device_stop(pdsh_open_device_handle_t handle) {
    if (!handle) {
        return ESP_ERR_INVALID_ARG;
    }

    ScopedMutex life_lock(handle->lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    stop_server_lifecycle(handle);
    return ESP_OK;
}

esp_err_t pdsh_open_device_destroy(pdsh_open_device_handle_t handle) {
    if (!handle) {
        return ESP_ERR_INVALID_ARG;
    }

    if (handle->lifecycle_mutex) {
        if (xSemaphoreTake(handle->lifecycle_mutex, kStateLockTimeout) != pdTRUE) {
            /* Never free handle while another lifecycle call or httpd task still owns it. */
            return ESP_ERR_TIMEOUT;
        }
        stop_server_lifecycle(handle);
        xSemaphoreGive(handle->lifecycle_mutex);
        vSemaphoreDelete(handle->lifecycle_mutex);
        handle->lifecycle_mutex = nullptr;
    }

    if (handle->state_mutex) {
        vSemaphoreDelete(handle->state_mutex);
        handle->state_mutex = nullptr;
    }

    for (size_t i = 0; i < handle->tool_count; ++i) {
        free(handle->tools[i].schema_json);
        handle->tools[i].schema_json = nullptr;
    }
    free(handle->logo_json);
    handle->logo_json = nullptr;

    pdsh_open_device_identity_zeroize(&handle->id);
    delete handle;
    return ESP_OK;
}

esp_err_t pdsh_open_device_factory_reset_identity(pdsh_open_device_handle_t handle) {
    if (!handle) {
        return ESP_ERR_INVALID_ARG;
    }

    ScopedMutex life_lock(handle->lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }

    bool was_running = false;
    {
        ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return ESP_ERR_TIMEOUT;
        }
        was_running = handle->running;
    }

    if (was_running) {
        stop_server_lifecycle(handle);
    }

    ScopedHeapBuf next_id_mem(calloc(1, sizeof(pdsh_open_device_identity_t)));
    if (!next_id_mem) {
        return ESP_ERR_NO_MEM;
    }
    pdsh_open_device_identity_t *next_id =
        static_cast<pdsh_open_device_identity_t *>(next_id_mem.get());

    pdsh_open_device_identity_config_t id_cfg = {
        .hostname_prefix = handle->hostname_prefix,
        .cert_org        = handle->cert_org,
    };
    esp_err_t err = pdsh_open_device_identity_factory_reset(&id_cfg, next_id);

    {
        ScopedMutex lock(handle->state_mutex, portMAX_DELAY);
        pdsh_open_device_identity_zeroize(&handle->id);
        if (err == ESP_OK) {
            memcpy(&handle->id, next_id, sizeof(handle->id));
            handle->identity_ready = true;
            update_expected_host_locked(handle);
        } else {
            handle->identity_ready = false;
            handle->expected_host[0] = '\0';
        }
    }
    pdsh_open_device_identity_zeroize(next_id);
    next_id_mem.reset();

    if (err != ESP_OK) {
        return err;
    }

    if (was_running) {
        err = start_https_lifecycle(handle);
        if (err == ESP_OK) {
            err = start_mdns_lifecycle(handle);
        }
        if (err == ESP_OK) {
            ScopedMutex lock(handle->state_mutex, portMAX_DELAY);
            handle->running = true;
        } else {
            stop_server_lifecycle(handle);
        }
    }
    return err;
}

esp_err_t pdsh_open_device_get_enrollment_json(pdsh_open_device_handle_t handle,
                                               char *out_buf,
                                               size_t out_len) {
    if (!handle || !out_buf || out_len == 0) {
        return ESP_ERR_INVALID_ARG;
    }

    ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    esp_err_t err = ensure_identity_loaded_locked(handle);
    if (err != ESP_OK) {
        return err;
    }
    return pdsh_open_device_identity_format_enrollment_json(
        &handle->id, handle->port, out_buf, out_len);
}

esp_err_t pdsh_open_device_get_hostname(pdsh_open_device_handle_t handle,
                                        char *out_buf,
                                        size_t out_len) {
    if (!handle || !out_buf || out_len == 0) {
        return ESP_ERR_INVALID_ARG;
    }
    ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    esp_err_t err = ensure_identity_loaded_locked(handle);
    if (err != ESP_OK) {
        return err;
    }
    int n = snprintf(out_buf, out_len, "%s", handle->id.hostname);
    return (n > 0 && static_cast<size_t>(n) < out_len) ? ESP_OK : ESP_ERR_INVALID_SIZE;
}

esp_err_t pdsh_open_device_get_spki_pin(pdsh_open_device_handle_t handle,
                                        char *out_buf,
                                        size_t out_len) {
    if (!handle || !out_buf || out_len == 0) {
        return ESP_ERR_INVALID_ARG;
    }
    ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    esp_err_t err = ensure_identity_loaded_locked(handle);
    if (err != ESP_OK) {
        return err;
    }
    int n = snprintf(out_buf, out_len, "%s", handle->id.spki_pin);
    return (n > 0 && static_cast<size_t>(n) < out_len) ? ESP_OK : ESP_ERR_INVALID_SIZE;
}

esp_err_t pdsh_open_device_get_device_id(pdsh_open_device_handle_t handle,
                                         char *out_buf,
                                         size_t out_len) {
    if (!handle || !out_buf || out_len == 0) {
        return ESP_ERR_INVALID_ARG;
    }
    ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    esp_err_t err = ensure_identity_loaded_locked(handle);
    if (err != ESP_OK) {
        return err;
    }
    int n = snprintf(out_buf, out_len, "%s", handle->id.device_id);
    return (n > 0 && static_cast<size_t>(n) < out_len) ? ESP_OK : ESP_ERR_INVALID_SIZE;
}

esp_err_t pdsh_open_device_get_boot_id(pdsh_open_device_handle_t handle,
                                       uint32_t *out_boot_id) {
    if (!handle || !out_boot_id) {
        return ESP_ERR_INVALID_ARG;
    }
    ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    esp_err_t err = ensure_identity_loaded_locked(handle);
    if (err != ESP_OK) {
        return err;
    }
    *out_boot_id = handle->id.boot_id;
    return ESP_OK;
}

bool pdsh_open_device_is_running(pdsh_open_device_handle_t handle) {
    if (!handle) {
        return false;
    }
    ScopedMutex lock(handle->state_mutex, kStateLockTimeout);
    return lock.locked() && handle->running;
}
