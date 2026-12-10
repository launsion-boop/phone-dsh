// SPDX-License-Identifier: MIT
// PhoneDSH open-device-v1 persistent device identity, ECDSA P-256 self-signed X.509 v3
// certificate generation, RFC 7469 SPKI SHA-256 pin calculation, and compact
// `pdsh-enroll-v1` JSON formatting.
//
// Stored in NVS namespace "pdsh_id" (strictly isolated from "nvs.net80211" Wi-Fi
// credentials so changing Wi-Fi networks preserves device_id, hostname, cert/pin, and token).

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

#define PDSH_OPEN_DEVICE_NVS_NAMESPACE       "pdsh_id"
#define PDSH_OPEN_DEVICE_UUID_STR_LEN        37    /* 36 chars + NUL */
#define PDSH_OPEN_DEVICE_TOKEN_LEN           48    /* 48 URL-safe printable ASCII chars (288-bit entropy) */
#define PDSH_OPEN_DEVICE_TOKEN_BUF_LEN       49    /* 48 + NUL */
#define PDSH_OPEN_DEVICE_HOSTNAME_MAX_LEN    64    /* e.g. "pdsh-a1b2c3.local" */
#define PDSH_OPEN_DEVICE_SPKI_PIN_BUF_LEN    64    /* "sha256/" + 44-char padded Base64 + NUL */
#define PDSH_OPEN_DEVICE_KEY_PEM_MAX_LEN     512   /* ECDSA P-256 private key PEM */
#define PDSH_OPEN_DEVICE_CERT_PEM_MAX_LEN    2048  /* Self-signed X.509 v3 leaf cert PEM */
#define PDSH_OPEN_DEVICE_ENROLL_JSON_MAX     512   /* open-device.md §2.3 hard limit */
#define PDSH_OPEN_DEVICE_DEFAULT_HOST_PREFIX "pdsh"
#define PDSH_OPEN_DEVICE_DEFAULT_CERT_ORG    "PhoneDSH"

/**
 * Identity configuration passed to load/create and factory-reset routines.
 * Any NULL field falls back to its PDSH_OPEN_DEVICE_DEFAULT_* value.
 */
typedef struct pdsh_open_device_identity_config {
    /**
     * Lowercase ASCII LDH prefix for canonical mDNS hostname `<prefix>-<last6hexmac>.local`
     * (1..32 chars, `[a-z0-9-]`, must not begin/end with `-` or begin with `xn--`).
     * Default: "pdsh".
     */
    const char *hostname_prefix;

    /**
     * X.509 Subject/Issuer Organization (`O=`) attribute (1..40 printable ASCII chars,
     * no DN delimiter characters). Default: "PhoneDSH".
     */
    const char *cert_org;
} pdsh_open_device_identity_config_t;

#define PDSH_OPEN_DEVICE_IDENTITY_CONFIG_DEFAULT()              \
    {                                                           \
        .hostname_prefix = PDSH_OPEN_DEVICE_DEFAULT_HOST_PREFIX,\
        .cert_org        = PDSH_OPEN_DEVICE_DEFAULT_CERT_ORG,   \
    }

/**
 * Runtime identity material loaded from NVS namespace "pdsh_id".
 *
 * SECURITY:
 *   - `token` and `key_pem` are secrets; NEVER log them over UART/console.
 *   - Store this struct in static or heap memory (never on small FreeRTOS task stacks).
 *   - Call `pdsh_open_device_identity_zeroize()` before freeing.
 */
typedef struct pdsh_open_device_identity {
    char     device_id[PDSH_OPEN_DEVICE_UUID_STR_LEN];       /* Lowercase RFC 4122 UUID v4 */
    uint32_t boot_id;                                        /* Monotonic boot counter in NVS "pdsh_id" */
    char     hostname[PDSH_OPEN_DEVICE_HOSTNAME_MAX_LEN];    /* Canonical H, e.g. "pdsh-a1b2c3.local" */
    char     short_hostname[PDSH_OPEN_DEVICE_HOSTNAME_MAX_LEN]; /* Without ".local" (for mdns_hostname_set) */
    char     token[PDSH_OPEN_DEVICE_TOKEN_BUF_LEN];          /* SECRET: Bearer token */
    char     spki_pin[PDSH_OPEN_DEVICE_SPKI_PIN_BUF_LEN];    /* RFC 7469 "sha256/<44-char-padded-b64>" */
    char     key_pem[PDSH_OPEN_DEVICE_KEY_PEM_MAX_LEN];      /* SECRET: ECDSA P-256 private key PEM */
    size_t   key_pem_len;                                    /* Includes trailing NUL for esp_https_server */
    char     cert_pem[PDSH_OPEN_DEVICE_CERT_PEM_MAX_LEN];    /* Self-signed X.509 v3 leaf cert PEM */
    size_t   cert_pem_len;                                   /* Includes trailing NUL for esp_https_server */
} pdsh_open_device_identity_t;

/**
 * Validate a canonical hostname `H` strictly per `spec/device/v1/lan-mcp.md` (`lan-names-v2`):
 *   - 1..253 bytes, ASCII lowercase LDH labels (`a-z`, `0-9`, `-`), 1..63 bytes per label
 *   - No leading/trailing `.` or `-`, no `xn--` A-label prefix
 *   - Final label is neither all-decimal digits nor `0x` + hex digits (no IPv4 literals)
 */
bool pdsh_open_device_is_valid_hostname(const char *hostname);

/**
 * Validate a Bearer token per `spec/device/v1/open-device.md` §2.3:
 * 32..128 printable ASCII bytes (`0x21..0x7E`, no whitespace).
 */
bool pdsh_open_device_is_valid_token(const char *token);

/**
 * Validate a hostname prefix (`1..32` lowercase ASCII `[a-z0-9-]`, no leading/trailing `-`,
 * no `xn--` prefix).
 */
bool pdsh_open_device_is_valid_hostname_prefix(const char *prefix);

/**
 * Validate an X.509 Organization (`O=`) attribute (`1..40` printable ASCII chars,
 * no leading/trailing spaces or DN delimiter characters).
 */
bool pdsh_open_device_is_valid_cert_org(const char *org);

/**
 * Load persistent identity from NVS namespace "pdsh_id", or generate and persist a fresh
 * identity (UUID v4, 48-char Bearer token, hardware-RNG ECDSA P-256 keypair + self-signed
 * X.509 v3 cert with `2025-01-01..2049-12-31`, `CA:FALSE` critical, `EKU serverAuth`,
 * `SAN dNSName=H`, and RFC 7469 SPKI SHA-256 pin) on first boot.
 *
 * Preconditions:
 *   - `nvs_flash_init()` has been called.
 *   - Calling task stack >= 8192 bytes for first-boot ECDSA P-256 certificate generation.
 */
esp_err_t pdsh_open_device_identity_load_or_create(
    const pdsh_open_device_identity_config_t *cfg,
    pdsh_open_device_identity_t *out);

/**
 * Erase NVS namespace "pdsh_id" (leaving Wi-Fi credentials in "nvs.net80211" untouched)
 * and generate + persist a brand-new identity into `out`.
 */
esp_err_t pdsh_open_device_identity_factory_reset(
    const pdsh_open_device_identity_config_t *cfg,
    pdsh_open_device_identity_t *out);

/**
 * Format compact `pdsh-enroll-v1` JSON (UTF-8, <= 512 bytes):
 *   {"v":1,"url":"https://H[:port]/mcp","pins":["sha256/<44-char-b64>"],"token":"<token>"}
 * Omits `:443` when `port == 443`.
 *
 * SECURITY: NEVER log the formatted string over UART/console (contains the Bearer token).
 */
esp_err_t pdsh_open_device_identity_format_enrollment_json(
    const pdsh_open_device_identity_t *id,
    uint16_t port,
    char *out_buf,
    size_t out_len);

/**
 * Volatile-zeroize secret fields (`token`, `key_pem`) and clear the identity structure.
 */
void pdsh_open_device_identity_zeroize(pdsh_open_device_identity_t *id);

#ifdef __cplusplus
}
#endif
