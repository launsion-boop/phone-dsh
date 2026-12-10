// SPDX-License-Identifier: MIT
#include "pdsh_id.h"

#include <stdio.h>
#include <string.h>
#include "bootloader_random.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_random.h"
#include "mbedtls/base64.h"
#include "mbedtls/pk.h"
#include "mbedtls/x509_crt.h"
#include "nvs.h"
#include "psa/crypto.h"

static const char *TAG = "pdsh_id";
static const char *NVS_NS = "pdsh_id";
static const uint16_t PDSH_ID_VER = 1;

/* Fixed DER SubjectPublicKeyInfo prefix for ECDSA P-256 (RFC 5480): 26 bytes + 65-byte pubkey = 91 bytes */
static const uint8_t P256_SPKI_PREFIX[26] = {
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01,
    0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
};

static const uint8_t OID_BASIC_CONSTRAINTS[] = {0x55, 0x1d, 0x13};
static const uint8_t OID_KEY_USAGE[]         = {0x55, 0x1d, 0x0f};
static const uint8_t OID_SAN[]               = {0x55, 0x1d, 0x11};
static const uint8_t OID_EKU[]               = {0x55, 0x1d, 0x25};

static void fill_random_hw(uint8_t *buf, size_t n) {
    bootloader_random_enable();
    esp_fill_random(buf, n);
    bootloader_random_disable();
}

static void generate_uuid_v4(char out[PDSH_UUID_LEN + 1]) {
    uint8_t b[16];
    fill_random_hw(b, sizeof(b));
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    snprintf(out, PDSH_UUID_LEN + 1,
             "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
             b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
             b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]);
}

static void generate_token(char out[PDSH_TOKEN_LEN + 1]) {
    static const char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    uint8_t raw[PDSH_TOKEN_LEN];
    fill_random_hw(raw, sizeof(raw));
    for (size_t i = 0; i < PDSH_TOKEN_LEN; i++) {
        out[i] = alphabet[raw[i] & 0x3f];
    }
    out[PDSH_TOKEN_LEN] = '\0';
}

static bool compute_spki_pin(const uint8_t pub65[65], char out[PDSH_PIN_MAX]) {
    uint8_t spki[sizeof(P256_SPKI_PREFIX) + 65];
    memcpy(spki, P256_SPKI_PREFIX, sizeof(P256_SPKI_PREFIX));
    memcpy(spki + sizeof(P256_SPKI_PREFIX), pub65, 65);

    uint8_t digest[32];
    size_t digest_len = 0;
    if (psa_hash_compute(PSA_ALG_SHA_256, spki, sizeof(spki), digest, sizeof(digest), &digest_len) != PSA_SUCCESS ||
        digest_len != 32) {
        return false;
    }
    size_t b64_len = 0;
    memcpy(out, "sha256/", 7);
    if (mbedtls_base64_encode((unsigned char *)out + 7, PDSH_PIN_MAX - 7, &b64_len, digest, 32) != 0) {
        return false;
    }
    out[7 + b64_len] = '\0';
    return true;
}

/* Build DER-encoded SubjectAltName = SEQUENCE { [2] IMPLICIT IA5String <host> } */
static size_t encode_san_dns(const char *host, uint8_t *buf, size_t cap) {
    size_t hlen = strlen(host);
    if (hlen == 0 || hlen > 120 || hlen + 4 > cap) return 0;
    buf[0] = 0x30;
    buf[1] = (uint8_t)(hlen + 2);
    buf[2] = 0x82; /* GeneralName dNSName [2] IMPLICIT IA5String */
    buf[3] = (uint8_t)hlen;
    memcpy(buf + 4, host, hlen);
    return hlen + 4;
}

static bool build_self_signed_cert_and_key(const uint8_t priv32[32], const char *host,
                                           uint8_t pub65_out[65],
                                           char *cert_pem, size_t cert_cap, size_t *cert_len_out,
                                           char *key_pem, size_t key_cap, size_t *key_len_out) {
    if (psa_crypto_init() != PSA_SUCCESS) return false;

    psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
    psa_set_key_type(&attr, PSA_KEY_TYPE_ECC_KEY_PAIR(PSA_ECC_FAMILY_SECP_R1));
    psa_set_key_bits(&attr, 256);
    psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_SIGN_HASH | PSA_KEY_USAGE_SIGN_MESSAGE | PSA_KEY_USAGE_EXPORT);
    psa_set_key_algorithm(&attr, PSA_ALG_ECDSA(PSA_ALG_SHA_256));

    psa_key_id_t key_id = 0;
    if (psa_import_key(&attr, priv32, 32, &key_id) != PSA_SUCCESS) {
        return false;
    }

    size_t pub_len = 0;
    bool ok = (psa_export_public_key(key_id, pub65_out, 65, &pub_len) == PSA_SUCCESS && pub_len == 65);

    mbedtls_pk_context pk;
    mbedtls_x509write_cert crt;
    mbedtls_pk_init(&pk);
    mbedtls_x509write_crt_init(&crt);

    if (ok && mbedtls_pk_wrap_psa(&pk, key_id) == 0) {
        static const uint8_t serial[]            = {0x01};
        static const uint8_t basic_constraints[] = {0x30, 0x00};                             /* CA:FALSE */
        static const uint8_t key_usage[]         = {0x03, 0x02, 0x07, 0x80};                 /* digitalSignature */
        static const uint8_t eku_server_auth[]   = {0x30, 0x0a, 0x06, 0x08, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01};
        uint8_t san_der[128];
        size_t san_len = encode_san_dns(host, san_der, sizeof(san_der));
        char subject[80];
        snprintf(subject, sizeof(subject), "CN=%s", host);

        mbedtls_x509write_crt_set_version(&crt, MBEDTLS_X509_CRT_VERSION_3);
        mbedtls_x509write_crt_set_md_alg(&crt, MBEDTLS_MD_SHA256);
        mbedtls_x509write_crt_set_subject_key(&crt, &pk);
        mbedtls_x509write_crt_set_issuer_key(&crt, &pk);

        int ret = (san_len > 0) ? 0 : -1;
        if (!ret) ret = mbedtls_x509write_crt_set_serial_raw(&crt, (unsigned char *)serial, sizeof(serial));
        /* open-device.md §2.4: fixed UTCTime validity safe for no-RTC MCUs */
        if (!ret) ret = mbedtls_x509write_crt_set_validity(&crt, "20250101000000", "20491231235959");
        if (!ret) ret = mbedtls_x509write_crt_set_subject_name(&crt, subject);
        if (!ret) ret = mbedtls_x509write_crt_set_issuer_name(&crt, subject);
        if (!ret) ret = mbedtls_x509write_crt_set_extension(&crt, (const char *)OID_BASIC_CONSTRAINTS, sizeof(OID_BASIC_CONSTRAINTS), 1, basic_constraints, sizeof(basic_constraints));
        if (!ret) ret = mbedtls_x509write_crt_set_extension(&crt, (const char *)OID_KEY_USAGE, sizeof(OID_KEY_USAGE), 1, key_usage, sizeof(key_usage));
        if (!ret) ret = mbedtls_x509write_crt_set_extension(&crt, (const char *)OID_SAN, sizeof(OID_SAN), 0, san_der, san_len);
        if (!ret) ret = mbedtls_x509write_crt_set_extension(&crt, (const char *)OID_EKU, sizeof(OID_EKU), 0, eku_server_auth, sizeof(eku_server_auth));
        if (!ret) ret = mbedtls_x509write_crt_pem(&crt, (unsigned char *)cert_pem, cert_cap);

        /* Write EC private key PEM from PSA-backed pk context */
        if (!ret) {
            mbedtls_pk_context export_pk;
            mbedtls_pk_init(&export_pk);
            /* Build SEC1/PKCS#8 PEM via mbedtls_pk_parse_key or direct pk_write_key_pem */
            ret = mbedtls_pk_write_key_pem(&pk, (unsigned char *)key_pem, key_cap);
            mbedtls_pk_free(&export_pk);
        }

        if (ret == 0) {
            *cert_len_out = strlen(cert_pem) + 1;
            *key_len_out  = strlen(key_pem) + 1;
            ok = true;
        } else {
            ESP_LOGE(TAG, "cert/key generation failed: -0x%04x", (unsigned)(-ret));
            ok = false;
        }
    } else {
        ok = false;
    }

    mbedtls_x509write_crt_free(&crt);
    mbedtls_pk_free(&pk);
    psa_destroy_key(key_id);
    return ok;
}

esp_err_t pdsh_id_load_or_create(pdsh_identity_t *out) {
    memset(out, 0, sizeof(*out));
    nvs_handle_t h;
    esp_err_t err = nvs_open(NVS_NS, NVS_READWRITE, &h);
    if (err != ESP_OK) return err;

    uint16_t ver = 0;
    uint8_t priv[32] = {0};
    size_t priv_len = sizeof(priv);
    size_t dev_len = sizeof(out->device_id);
    size_t host_len = sizeof(out->host);
    size_t tok_len = sizeof(out->token);

    bool have_id = (nvs_get_u16(h, "ver", &ver) == ESP_OK && ver == PDSH_ID_VER &&
                    nvs_get_blob(h, "priv", priv, &priv_len) == ESP_OK && priv_len == 32 &&
                    nvs_get_str(h, "dev_id", out->device_id, &dev_len) == ESP_OK &&
                    nvs_get_str(h, "host", out->host, &host_len) == ESP_OK &&
                    nvs_get_str(h, "token", out->token, &tok_len) == ESP_OK);

    if (!have_id) {
        ESP_LOGI(TAG, "First boot: generating pdsh_id identity (ECDSA P-256 + token + hostname)");
        if (psa_crypto_init() != PSA_SUCCESS) {
            nvs_close(h);
            return ESP_FAIL;
        }
        bootloader_random_enable();
        psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
        psa_set_key_type(&attr, PSA_KEY_TYPE_ECC_KEY_PAIR(PSA_ECC_FAMILY_SECP_R1));
        psa_set_key_bits(&attr, 256);
        psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_EXPORT);
        psa_key_id_t gen_id = 0;
        psa_status_t st = psa_generate_key(&attr, &gen_id);
        size_t out_priv_len = 0;
        if (st == PSA_SUCCESS) {
            st = psa_export_key(gen_id, priv, sizeof(priv), &out_priv_len);
            psa_destroy_key(gen_id);
        }
        bootloader_random_disable();
        if (st != PSA_SUCCESS || out_priv_len != 32) {
            nvs_close(h);
            return ESP_FAIL;
        }

        generate_uuid_v4(out->device_id);
        generate_token(out->token);
        uint8_t mac[6] = {0};
        esp_read_mac(mac, ESP_MAC_WIFI_STA);
        snprintf(out->host, sizeof(out->host), "pdsh-%02x%02x%02x.local", mac[3], mac[4], mac[5]);
        out->boot_id = 1;

        nvs_set_u16(h, "ver", PDSH_ID_VER);
        nvs_set_blob(h, "priv", priv, sizeof(priv));
        nvs_set_str(h, "dev_id", out->device_id);
        nvs_set_str(h, "host", out->host);
        nvs_set_str(h, "token", out->token);
        nvs_set_u32(h, "boot_id", out->boot_id);
        nvs_commit(h);
    } else {
        uint32_t bid = 0;
        if (nvs_get_u32(h, "boot_id", &bid) == ESP_OK) {
            out->boot_id = bid + 1;
        } else {
            out->boot_id = 1;
        }
        nvs_set_u32(h, "boot_id", out->boot_id);
        nvs_commit(h);
    }
    nvs_close(h);

    uint8_t pub65[65];
    if (!build_self_signed_cert_and_key(priv, out->host, pub65,
                                        out->cert_pem, sizeof(out->cert_pem), &out->cert_pem_len,
                                        out->key_pem, sizeof(out->key_pem), &out->key_pem_len)) {
        memset(priv, 0, sizeof(priv));
        return ESP_FAIL;
    }
    memset(priv, 0, sizeof(priv));

    if (!compute_spki_pin(pub65, out->spki_pin)) {
        return ESP_FAIL;
    }

    int n = snprintf(out->enroll_json, sizeof(out->enroll_json),
                     "{\"v\":1,\"url\":\"https://%s:%u/mcp\",\"pins\":[\"%s\"],\"token\":\"%s\"}",
                     out->host, (unsigned)PDSH_HTTPS_PORT, out->spki_pin, out->token);
    if (n <= 0 || (size_t)n >= sizeof(out->enroll_json)) {
        return ESP_ERR_NO_MEM;
    }
    out->enroll_json_len = (size_t)n;
    return ESP_OK;
}

esp_err_t pdsh_id_factory_reset(void) {
    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_erase_all(h);
        nvs_commit(h);
        nvs_close(h);
    }
    return ESP_OK;
}
