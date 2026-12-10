// SPDX-License-Identifier: MIT
/* Lean Pinned HTTPS (/mcp + /ota/upload) server wrapping espressif/mcp-c-sdk engine */
#include "pdsh_https_mcp.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "cJSON.h"
#include "esp_https_server.h"
#include "esp_log.h"
#include "esp_mcp_engine.h"
#include "esp_mcp_mgr.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "psa/crypto.h"

static const char *TAG = "pdsh_https_mcp";
static const char *FW_VERSION = "0.1.0-poc";
static const char *CHIP_NAME = "esp32c3";

static const pdsh_identity_t *s_id = NULL;
static httpd_handle_t s_httpd = NULL;
static esp_mcp_t *s_mcp = NULL;
static esp_mcp_mgr_handle_t s_mgr = 0;
static bool s_led_on = false;
static SemaphoreHandle_t s_ota_mutex = NULL;

/* ---------- Helper: constant-time Bearer + Host header check ---------- */

static bool ct_equal(const char *a, const char *b) {
    size_t la = strlen(a), lb = strlen(b);
    if (la != lb) return false;
    unsigned char diff = 0;
    for (size_t i = 0; i < la; i++) diff |= (unsigned char)(a[i] ^ b[i]);
    return diff == 0;
}

static esp_err_t send_json_error(httpd_req_t *req, const char *status, const char *code, const char *msg) {
    char body[256];
    snprintf(body, sizeof(body), "{\"ok\":false,\"code\":\"%s\",\"message\":\"%s\"}", code, msg);
    httpd_resp_set_status(req, status);
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_send(req, body, HTTPD_RESP_USE_STRLEN);
}

static bool check_auth_and_host(httpd_req_t *req) {
    char expected_host[80];
    snprintf(expected_host, sizeof(expected_host), "%s:%u", s_id->host, (unsigned)PDSH_HTTPS_PORT);
    char host_hdr[96] = {0};
    if (httpd_req_get_hdr_value_str(req, "Host", host_hdr, sizeof(host_hdr)) != ESP_OK ||
        strcmp(host_hdr, expected_host) != 0) {
        send_json_error(req, "400 Bad Request", "bad_request", "host mismatch");
        return false;
    }

    char expected_auth[PDSH_TOKEN_LEN + 16];
    snprintf(expected_auth, sizeof(expected_auth), "Bearer %s", s_id->token);
    char auth_hdr[PDSH_TOKEN_LEN + 24] = {0};
    if (httpd_req_get_hdr_value_str(req, "Authorization", auth_hdr, sizeof(auth_hdr)) != ESP_OK ||
        !ct_equal(auth_hdr, expected_auth)) {
        send_json_error(req, "401 Unauthorized", "unauthorized", "invalid bearer token");
        return false;
    }
    return true;
}

/* ---------- MCP Tool Callbacks ---------- */

static esp_mcp_value_t tool_device_meta(const esp_mcp_property_list_t *props) {
    (void)props;
    /* Twin-dot vector mark (open-device.md §4.3: <= 2048 B, no A/a arcs) */
    char json[768];
    snprintf(json, sizeof(json),
             "{\"v\":1,\"device_id\":\"%s\",\"boot_id\":%lu,"
             "\"title\":\"Open-Device ESP32-C3 PoC\",\"chip\":\"%s\",\"fw_version\":\"%s\","
             "\"caps\":[\"mcp\",\"ota\"],"
             "\"logo\":{\"type\":\"vector\",\"viewbox\":24,\"bg\":\"#111827\","
             "\"paths\":["
             "{\"d\":\"M4 4h16v16H4z\",\"stroke\":\"#6366F1\",\"stroke_width\":2},"
             "{\"d\":\"M8 10h2v4H8z\",\"fill\":\"#F8FAFC\"},"
             "{\"d\":\"M14 10h2v4h-2z\",\"fill\":\"#F8FAFC\"}"
             "]}}",
             s_id->device_id, (unsigned long)s_id->boot_id, CHIP_NAME, FW_VERSION);
    return esp_mcp_value_create_string(json);
}

static esp_mcp_value_t tool_led_set(const esp_mcp_property_list_t *props) {
    s_led_on = esp_mcp_property_list_get_property_bool(props, "on");
    ESP_LOGI(TAG, "led.set -> %s", s_led_on ? "ON" : "OFF");
    return esp_mcp_value_create_string(s_led_on ? "{\"on\":true}" : "{\"on\":false}");
}

static esp_mcp_value_t tool_led_get(const esp_mcp_property_list_t *props) {
    (void)props;
    return esp_mcp_value_create_string(s_led_on ? "{\"on\":true}" : "{\"on\":false}");
}

/* ---------- Custom minimal esp_mcp_transport_t (no built-in plain httpd) ---------- */

static esp_err_t noop_init(esp_mcp_mgr_handle_t h, esp_mcp_transport_handle_t *th) {
    (void)h;
    *th = 1;
    return ESP_OK;
}
static esp_err_t noop_deinit(esp_mcp_transport_handle_t th) { (void)th; return ESP_OK; }
static esp_err_t noop_start(esp_mcp_transport_handle_t th, void *cfg) { (void)th; (void)cfg; return ESP_OK; }
static esp_err_t noop_stop(esp_mcp_transport_handle_t th) { (void)th; return ESP_OK; }
static esp_err_t noop_create_cfg(const void *cfg, void **out) { (void)cfg; *out = (void *)1; return ESP_OK; }
static esp_err_t noop_delete_cfg(void *cfg) { (void)cfg; return ESP_OK; }
static esp_err_t noop_reg(esp_mcp_transport_handle_t th, const char *ep, void *priv) {
    (void)th; (void)ep; (void)priv; return ESP_OK;
}
static esp_err_t noop_unreg(esp_mcp_transport_handle_t th, const char *ep) {
    (void)th; (void)ep; return ESP_OK;
}

static const esp_mcp_transport_t s_https_transport = {
    .init = noop_init,
    .deinit = noop_deinit,
    .start = noop_start,
    .stop = noop_stop,
    .create_config = noop_create_cfg,
    .delete_config = noop_delete_cfg,
    .register_endpoint = noop_reg,
    .unregister_endpoint = noop_unreg,
};

/* ---------- HTTPS URI Handlers: /mcp and /ota/upload ---------- */

static esp_err_t handle_mcp_post(httpd_req_t *req) {
    if (!check_auth_and_host(req)) return ESP_OK;

    if (req->content_len <= 0 || req->content_len > 4096) {
        return send_json_error(req, "400 Bad Request", "bad_request", "invalid body length");
    }

    char *inbuf = calloc(1, (size_t)req->content_len + 1);
    if (!inbuf) {
        return send_json_error(req, "500 Internal Server Error", "internal", "oom");
    }

    size_t received = 0;
    while (received < (size_t)req->content_len) {
        int r = httpd_req_recv(req, inbuf + received, (size_t)req->content_len - received);
        if (r <= 0) {
            free(inbuf);
            return ESP_FAIL;
        }
        received += (size_t)r;
    }

    uint8_t *outbuf = NULL;
    uint16_t outlen = 0;
    esp_err_t err = esp_mcp_mgr_req_handle(s_mgr, "mcp", (const uint8_t *)inbuf, (uint16_t)received, &outbuf, &outlen);
    free(inbuf);

    ESP_LOGI(TAG, "POST /mcp handled (err=%s, free_heap=%lu, min_heap=%lu)",
             esp_err_to_name(err),
             (unsigned long)esp_get_free_heap_size(),
             (unsigned long)esp_get_minimum_free_heap_size());

    if (outbuf && outlen > 0) {
        httpd_resp_set_type(req, "application/json");
        esp_err_t send_err = httpd_resp_send(req, (const char *)outbuf, outlen);
        cJSON_free(outbuf);
        return send_err;
    }
    if (outbuf) cJSON_free(outbuf);
    httpd_resp_set_status(req, "202 Accepted");
    return httpd_resp_send(req, NULL, 0);
}

static void reboot_timer_cb(void *arg) {
    (void)arg;
    esp_restart();
}

static esp_err_t handle_ota_upload(httpd_req_t *req) {
    if (!check_auth_and_host(req)) return ESP_OK;

    char chip_hdr[24] = {0};
    char sha_hdr[72] = {0};
    if (httpd_req_get_hdr_value_str(req, "X-PDSH-Chip", chip_hdr, sizeof(chip_hdr)) != ESP_OK ||
        httpd_req_get_hdr_value_str(req, "X-PDSH-SHA256", sha_hdr, sizeof(sha_hdr)) != ESP_OK ||
        strlen(sha_hdr) != 64 || req->content_len <= 0) {
        return send_json_error(req, "400 Bad Request", "bad_request", "missing ota headers");
    }
    if (strcmp(chip_hdr, CHIP_NAME) != 0) {
        return send_json_error(req, "409 Conflict", "chip_mismatch", "target chip mismatch");
    }

    const esp_partition_t *update_part = esp_ota_get_next_update_partition(NULL);
    if (!update_part) {
        return send_json_error(req, "500 Internal Server Error", "flash_error", "no ota partition");
    }
    if ((size_t)req->content_len > update_part->size) {
        return send_json_error(req, "413 Payload Too Large", "image_too_large", "exceeds ota slot");
    }
    if (xSemaphoreTake(s_ota_mutex, 0) != pdTRUE) {
        return send_json_error(req, "409 Conflict", "ota_busy", "ota already in progress");
    }

    esp_ota_handle_t ota_handle = 0;
    esp_err_t err = esp_ota_begin(update_part, (size_t)req->content_len, &ota_handle);
    if (err != ESP_OK) {
        xSemaphoreGive(s_ota_mutex);
        return send_json_error(req, "500 Internal Server Error", "flash_error", "ota begin failed");
    }

    psa_hash_operation_t hash_op = PSA_HASH_OPERATION_INIT;
    psa_hash_setup(&hash_op, PSA_ALG_SHA_256);

    uint8_t *chunk = malloc(4096);
    if (!chunk) {
        psa_hash_abort(&hash_op);
        esp_ota_abort(ota_handle);
        xSemaphoreGive(s_ota_mutex);
        return send_json_error(req, "500 Internal Server Error", "flash_error", "oom");
    }

    size_t remaining = (size_t)req->content_len;
    bool ok = true;
    while (remaining > 0) {
        size_t to_read = remaining > 4096 ? 4096 : remaining;
        int r = httpd_req_recv(req, (char *)chunk, to_read);
        if (r <= 0) {
            ok = false;
            break;
        }
        psa_hash_update(&hash_op, chunk, (size_t)r);
        if (esp_ota_write(ota_handle, chunk, (size_t)r) != ESP_OK) {
            ok = false;
            break;
        }
        remaining -= (size_t)r;
    }
    free(chunk);

    if (!ok) {
        psa_hash_abort(&hash_op);
        esp_ota_abort(ota_handle);
        xSemaphoreGive(s_ota_mutex);
        return send_json_error(req, "500 Internal Server Error", "flash_error", "stream interrupted");
    }

    uint8_t digest[32] = {0};
    size_t digest_len = 0;
    psa_hash_finish(&hash_op, digest, sizeof(digest), &digest_len);
    char hex[65];
    for (int i = 0; i < 32; i++) snprintf(hex + i * 2, 3, "%02x", digest[i]);
    hex[64] = '\0';

    if (strcmp(hex, sha_hdr) != 0) {
        esp_ota_abort(ota_handle);
        xSemaphoreGive(s_ota_mutex);
        return send_json_error(req, "422 Unprocessable Entity", "checksum_mismatch", "sha256 mismatch");
    }

    if (esp_ota_end(ota_handle) != ESP_OK) {
        xSemaphoreGive(s_ota_mutex);
        return send_json_error(req, "422 Unprocessable Entity", "invalid_image", "image validation failed");
    }
    if (esp_ota_set_boot_partition(update_part) != ESP_OK) {
        xSemaphoreGive(s_ota_mutex);
        return send_json_error(req, "500 Internal Server Error", "flash_error", "set boot failed");
    }

    httpd_resp_set_type(req, "application/json");
    httpd_resp_send(req, "{\"ok\":true,\"rebooting\":true}", HTTPD_RESP_USE_STRLEN);

    esp_timer_handle_t t = NULL;
    const esp_timer_create_args_t ta = { .callback = reboot_timer_cb, .name = "ota_reboot" };
    if (esp_timer_create(&ta, &t) == ESP_OK) {
        esp_timer_start_once(t, 250000); /* 250 ms */
    }
    return ESP_OK;
}

static void ssl_user_cb(esp_https_server_user_cb_arg_t *arg) {
    if (arg->user_cb_state == HTTPD_SSL_USER_CB_SESS_CREATE) {
        ESP_LOGI(TAG, "TLS session established (free_heap=%lu, min_heap=%lu)",
                 (unsigned long)esp_get_free_heap_size(),
                 (unsigned long)esp_get_minimum_free_heap_size());
    }
}

esp_err_t pdsh_https_mcp_start(const pdsh_identity_t *id) {
    s_id = id;
    s_ota_mutex = xSemaphoreCreateMutex();

    /* 1. Create official espressif/mcp-c-sdk engine and register tools */
    ESP_ERROR_CHECK(esp_mcp_create(&s_mcp));

    esp_mcp_tool_t *meta_tool = esp_mcp_tool_create("device.meta", "Read device metadata and vector logo", tool_device_meta);
    ESP_ERROR_CHECK(esp_mcp_add_tool(s_mcp, meta_tool));

    esp_mcp_tool_t *led_set = esp_mcp_tool_create("led.set", "Turn board LED on or off", tool_led_set);
    esp_mcp_tool_add_property(led_set, esp_mcp_property_create("on", ESP_MCP_PROPERTY_TYPE_BOOLEAN));
    ESP_ERROR_CHECK(esp_mcp_add_tool(s_mcp, led_set));

    esp_mcp_tool_t *led_get = esp_mcp_tool_create("led.get", "Read board LED state", tool_led_get);
    ESP_ERROR_CHECK(esp_mcp_add_tool(s_mcp, led_get));

    esp_mcp_mgr_config_t mgr_cfg = {
        .transport = s_https_transport,
        .config = NULL,
        .instance = s_mcp,
    };
    ESP_ERROR_CHECK(esp_mcp_mgr_init(mgr_cfg, &s_mgr));
    ESP_ERROR_CHECK(esp_mcp_mgr_start(s_mgr));
    ESP_ERROR_CHECK(esp_mcp_mgr_register_endpoint(s_mgr, "mcp", NULL));

    /* 2. Start lean Pinned HTTPS server (4 KiB mbedTLS buffers, max 2 open sockets) */
    httpd_ssl_config_t ssl_cfg = HTTPD_SSL_CONFIG_DEFAULT();
    ssl_cfg.port_secure = PDSH_HTTPS_PORT;
    ssl_cfg.transport_mode = HTTPD_SSL_TRANSPORT_SECURE;
    ssl_cfg.servercert = (const uint8_t *)id->cert_pem;
    ssl_cfg.servercert_len = id->cert_pem_len;
    ssl_cfg.prvtkey_pem = (const uint8_t *)id->key_pem;
    ssl_cfg.prvtkey_len = id->key_pem_len;
    ssl_cfg.tls_handshake_timeout_ms = 5000;
    ssl_cfg.user_cb = ssl_user_cb;
    ssl_cfg.httpd.stack_size = 8192;
    ssl_cfg.httpd.max_open_sockets = 2;
    ssl_cfg.httpd.recv_wait_timeout = 30;
    ssl_cfg.httpd.send_wait_timeout = 10;

    ESP_ERROR_CHECK(httpd_ssl_start(&s_httpd, &ssl_cfg));

    static const httpd_uri_t uri_mcp = {
        .uri = "/mcp",
        .method = HTTP_POST,
        .handler = handle_mcp_post,
    };
    static const httpd_uri_t uri_ota = {
        .uri = "/ota/upload",
        .method = HTTP_POST,
        .handler = handle_ota_upload,
    };
    ESP_ERROR_CHECK(httpd_register_uri_handler(s_httpd, &uri_mcp));
    ESP_ERROR_CHECK(httpd_register_uri_handler(s_httpd, &uri_ota));

    ESP_LOGI(TAG, "Pinned HTTPS MCP + OTA started on https://%s:%u/mcp (free_heap=%lu, min_heap=%lu)",
             id->host, (unsigned)PDSH_HTTPS_PORT,
             (unsigned long)esp_get_free_heap_size(),
             (unsigned long)esp_get_minimum_free_heap_size());
    return ESP_OK;
}
