// SPDX-License-Identifier: MIT
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"

#define PDSH_HOST_MAX 48
#define PDSH_UUID_LEN 36
#define PDSH_TOKEN_LEN 43
#define PDSH_PIN_MAX 64
#define PDSH_CERT_PEM_MAX 1200
#define PDSH_KEY_PEM_MAX 400
#define PDSH_ENROLL_JSON_MAX 512
#define PDSH_HTTPS_PORT 8443

typedef struct {
    char device_id[PDSH_UUID_LEN + 1];
    uint32_t boot_id;
    char host[PDSH_HOST_MAX];          /* canonical H, e.g. pdsh-a1b2c3.local */
    char token[PDSH_TOKEN_LEN + 1];    /* URL-safe printable ASCII bearer token */
    char spki_pin[PDSH_PIN_MAX];       /* sha256/<44-char base64> */
    char cert_pem[PDSH_CERT_PEM_MAX];
    size_t cert_pem_len;               /* includes trailing NUL */
    char key_pem[PDSH_KEY_PEM_MAX];
    size_t key_pem_len;                /* includes trailing NUL */
    char enroll_json[PDSH_ENROLL_JSON_MAX];
    size_t enroll_json_len;
} pdsh_identity_t;

esp_err_t pdsh_id_load_or_create(pdsh_identity_t *out);
esp_err_t pdsh_id_factory_reset(void);
