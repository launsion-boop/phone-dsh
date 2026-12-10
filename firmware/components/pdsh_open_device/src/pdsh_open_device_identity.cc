// SPDX-License-Identifier: MIT
// Persistent identity, hardware-RNG ECDSA P-256 self-signed X.509 v3 certificate
// generation, RFC 7469 SPKI SHA-256 pin calculation, and compact `pdsh-enroll-v1`
// JSON formatting for PhoneDSH open-device-v1 ESP-IDF firmware.
//
// Supports both ESP-IDF v6.x (Mbed TLS 4.x / TF-PSA-Crypto) and ESP-IDF v5.5 (Mbed TLS 3.x).
// Persists strictly in NVS namespace "pdsh_id" (isolated from "nvs.net80211" Wi-Fi credentials).

#include "pdsh_open_device_identity.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "esp_log.h"
#include "esp_mac.h"
#include "esp_random.h"
#include "nvs.h"

#include "mbedtls/asn1.h"
#include "mbedtls/base64.h"
#include "mbedtls/build_info.h"
#include "mbedtls/md.h"
#include "mbedtls/oid.h"
#include "mbedtls/pk.h"
#include "mbedtls/x509.h"
#include "mbedtls/x509_crt.h"

#if MBEDTLS_VERSION_MAJOR >= 4
#include "psa/crypto.h"
#else
#include "mbedtls/ecdsa.h"
#include "mbedtls/ecp.h"
#include "mbedtls/sha256.h"
#endif

static const char *TAG = "pdsh_od_id";

static const char *kNvsKeyDevId   = "dev_id";
static const char *kNvsKeyToken   = "token";
static const char *kNvsKeyKeyPem  = "key_pem";
static const char *kNvsKeyCertPem = "cert_pem";
static const char *kNvsKeyBootId  = "boot_id";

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

class ScopedNvsHandle {
public:
    ScopedNvsHandle() = default;
    ~ScopedNvsHandle() { close(); }

    ScopedNvsHandle(const ScopedNvsHandle &) = delete;
    ScopedNvsHandle &operator=(const ScopedNvsHandle &) = delete;

    esp_err_t open(const char *ns, nvs_open_mode_t mode) {
        close();
        esp_err_t err = nvs_open(ns, mode, &handle_);
        if (err == ESP_OK) {
            opened_ = true;
        }
        return err;
    }

    void close() {
        if (opened_) {
            nvs_close(handle_);
            handle_ = 0;
            opened_ = false;
        }
    }

    nvs_handle_t get() const { return handle_; }

private:
    nvs_handle_t handle_ = 0;
    bool opened_ = false;
};

class ScopedX509Crt {
public:
    ScopedX509Crt() : crt_(static_cast<mbedtls_x509_crt *>(malloc(sizeof(mbedtls_x509_crt)))) {
        if (crt_) {
            mbedtls_x509_crt_init(crt_);
        }
    }
    ~ScopedX509Crt() {
        if (crt_) {
            mbedtls_x509_crt_free(crt_);
            free(crt_);
        }
    }

    ScopedX509Crt(const ScopedX509Crt &) = delete;
    ScopedX509Crt &operator=(const ScopedX509Crt &) = delete;

    mbedtls_x509_crt *get() const { return crt_; }
    explicit operator bool() const { return crt_ != nullptr; }

private:
    mbedtls_x509_crt *crt_ = nullptr;
};

}  // namespace

#if MBEDTLS_VERSION_MAJOR < 4
/* Hardware TRNG callback for Mbed TLS 3.x keygen, key parse, and X.509 signing. */
static int pdsh_hw_rng(void *ctx, unsigned char *output, size_t len) {
    (void)ctx;
    esp_fill_random(output, len);
    return 0;
}
#endif

static int pdsh_sha256_bytes(const uint8_t *data, size_t len, uint8_t digest[32]) {
#if MBEDTLS_VERSION_MAJOR >= 4
    size_t hash_len = 0;
    psa_status_t st = psa_hash_compute(PSA_ALG_SHA_256, data, len, digest, 32, &hash_len);
    return (st == PSA_SUCCESS && hash_len == 32) ? 0 : -1;
#else
    return mbedtls_sha256(data, len, digest, 0);
#endif
}

static bool is_lower_hex(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
}

static bool is_valid_uuid_v4(const char *s) {
    if (!s || strlen(s) != 36) {
        return false;
    }
    for (size_t i = 0; i < 36; ++i) {
        if (i == 8 || i == 13 || i == 18 || i == 23) {
            if (s[i] != '-') {
                return false;
            }
        } else if (!is_lower_hex(s[i])) {
            return false;
        }
    }
    return true;
}

bool pdsh_open_device_is_valid_hostname_prefix(const char *prefix) {
    if (!prefix) {
        return false;
    }
    size_t len = strlen(prefix);
    if (len == 0 || len > 32) {
        return false;
    }
    if (prefix[0] == '-' || prefix[len - 1] == '-') {
        return false;
    }
    if (len >= 4 && memcmp(prefix, "xn--", 4) == 0) {
        return false;
    }
    for (size_t i = 0; i < len; ++i) {
        char c = prefix[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
        if (!ok) {
            return false;
        }
    }
    return true;
}

bool pdsh_open_device_is_valid_cert_org(const char *org) {
    if (!org) {
        return false;
    }
    size_t len = strlen(org);
    if (len == 0 || len > 40) {
        return false;
    }
    if (org[0] == ' ' || org[len - 1] == ' ') {
        return false;
    }
    for (size_t i = 0; i < len; ++i) {
        unsigned char c = static_cast<unsigned char>(org[i]);
        if (c < 0x20 || c > 0x7E) {
            return false;
        }
        switch (c) {
            case ',': case '=': case '+': case '<': case '>':
            case '#': case ';': case '"': case '\\':
                return false;
            default:
                break;
        }
    }
    return true;
}

bool pdsh_open_device_is_valid_hostname(const char *hostname) {
    if (!hostname) {
        return false;
    }
    size_t len = strlen(hostname);
    if (len == 0 || len > 253) {
        return false;
    }
    if (hostname[0] == '.' || hostname[len - 1] == '.') {
        return false;
    }

    const char *label_start = hostname;
    const char *last_label_start = hostname;
    size_t last_label_len = 0;

    for (size_t i = 0; i <= len; ++i) {
        char c = hostname[i];
        if (c == '.' || c == '\0') {
            size_t llen = static_cast<size_t>((hostname + i) - label_start);
            if (llen == 0 || llen > 63) {
                return false;
            }
            if (label_start[0] == '-' || label_start[llen - 1] == '-') {
                return false;
            }
            if (llen >= 4 && memcmp(label_start, "xn--", 4) == 0) {
                return false;
            }
            last_label_start = label_start;
            last_label_len = llen;
            label_start = hostname + i + 1;
        } else {
            unsigned char uc = static_cast<unsigned char>(c);
            if (uc >= 0x80) {
                return false;
            }
            bool ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
            if (!ok) {
                return false;
            }
        }
    }

    /* Rule 5 (lan-names-v2): reject all-decimal or 0x<hex> final label (IPv4 literal). */
    bool all_digits = (last_label_len > 0);
    for (size_t i = 0; i < last_label_len; ++i) {
        if (last_label_start[i] < '0' || last_label_start[i] > '9') {
            all_digits = false;
            break;
        }
    }
    if (all_digits) {
        return false;
    }

    if (last_label_len >= 2 && last_label_start[0] == '0' && last_label_start[1] == 'x') {
        bool all_hex = true;
        for (size_t i = 2; i < last_label_len; ++i) {
            if (!is_lower_hex(last_label_start[i])) {
                all_hex = false;
                break;
            }
        }
        if (all_hex) {
            return false;
        }
    }

    return true;
}

bool pdsh_open_device_is_valid_token(const char *token) {
    if (!token) {
        return false;
    }
    size_t len = strlen(token);
    if (len < 32 || len > 128) {
        return false;
    }
    for (size_t i = 0; i < len; ++i) {
        unsigned char c = static_cast<unsigned char>(token[i]);
        if (c < 0x21 || c > 0x7E) {
            return false;
        }
    }
    return true;
}

static esp_err_t resolve_identity_config(const pdsh_open_device_identity_config_t *cfg,
                                         const char **prefix_out,
                                         const char **org_out) {
    const char *prefix = (cfg && cfg->hostname_prefix && cfg->hostname_prefix[0])
                             ? cfg->hostname_prefix
                             : PDSH_OPEN_DEVICE_DEFAULT_HOST_PREFIX;
    const char *org = (cfg && cfg->cert_org && cfg->cert_org[0])
                          ? cfg->cert_org
                          : PDSH_OPEN_DEVICE_DEFAULT_CERT_ORG;

    if (!pdsh_open_device_is_valid_hostname_prefix(prefix) ||
        !pdsh_open_device_is_valid_cert_org(org)) {
        return ESP_ERR_INVALID_ARG;
    }
    *prefix_out = prefix;
    *org_out = org;
    return ESP_OK;
}

static esp_err_t compute_canonical_hostname(const char *prefix,
                                            char *short_out,
                                            size_t short_len,
                                            char *full_out,
                                            size_t full_len) {
    uint8_t mac[6] = {0};
    esp_err_t err = esp_read_mac(mac, ESP_MAC_WIFI_STA);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "esp_read_mac failed: %s", esp_err_to_name(err));
        return err;
    }
    int n1 = snprintf(short_out, short_len, "%s-%02x%02x%02x", prefix, mac[3], mac[4], mac[5]);
    int n2 = snprintf(full_out, full_len, "%s-%02x%02x%02x.local", prefix, mac[3], mac[4], mac[5]);
    if (n1 <= 0 || static_cast<size_t>(n1) >= short_len ||
        n2 <= 0 || static_cast<size_t>(n2) >= full_len) {
        return ESP_ERR_INVALID_SIZE;
    }
    if (!pdsh_open_device_is_valid_hostname(full_out)) {
        return ESP_ERR_INVALID_ARG;
    }
    return ESP_OK;
}

static void generate_uuid_v4(char out[PDSH_OPEN_DEVICE_UUID_STR_LEN]) {
    uint8_t b[16];
    esp_fill_random(b, sizeof(b));
    b[6] = static_cast<uint8_t>((b[6] & 0x0F) | 0x40);  /* RFC 4122 Version 4 */
    b[8] = static_cast<uint8_t>((b[8] & 0x3F) | 0x80);  /* RFC 4122 Variant 10xx */
    snprintf(out, PDSH_OPEN_DEVICE_UUID_STR_LEN,
             "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
             b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
             b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]);
    secure_zero(b, sizeof(b));
}

/* 36 random bytes (288 bits) -> 48 URL-safe printable ASCII chars (subset of 0x21..0x7E). */
static void generate_bearer_token(char out[PDSH_OPEN_DEVICE_TOKEN_BUF_LEN]) {
    static const char kAlphabet[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    uint8_t raw[36];
    esp_fill_random(raw, sizeof(raw));

    size_t pos = 0;
    for (size_t i = 0; i < sizeof(raw); i += 3) {
        uint32_t v = (static_cast<uint32_t>(raw[i]) << 16) |
                     (static_cast<uint32_t>(raw[i + 1]) << 8) |
                     static_cast<uint32_t>(raw[i + 2]);
        out[pos++] = kAlphabet[(v >> 18) & 0x3F];
        out[pos++] = kAlphabet[(v >> 12) & 0x3F];
        out[pos++] = kAlphabet[(v >> 6) & 0x3F];
        out[pos++] = kAlphabet[v & 0x3F];
    }
    out[PDSH_OPEN_DEVICE_TOKEN_LEN] = '\0';
    secure_zero(raw, sizeof(raw));
}

static esp_err_t verify_private_key_and_extract_spki(const char *key_pem,
                                                     size_t key_pem_len,
                                                     uint8_t spki_out[160],
                                                     size_t *spki_len_out) {
    if (!key_pem || key_pem_len < 2 || key_pem[key_pem_len - 1] != '\0' || !spki_len_out) {
        return ESP_ERR_INVALID_STATE;
    }
    *spki_len_out = 0;

    mbedtls_pk_context pk;
    mbedtls_pk_init(&pk);
#if MBEDTLS_VERSION_MAJOR >= 4
    int ret = mbedtls_pk_parse_key(&pk,
                                   reinterpret_cast<const unsigned char *>(key_pem),
                                   key_pem_len,
                                   nullptr,
                                   0);
#else
    int ret = mbedtls_pk_parse_key(&pk,
                                   reinterpret_cast<const unsigned char *>(key_pem),
                                   key_pem_len,
                                   nullptr,
                                   0,
                                   pdsh_hw_rng,
                                   nullptr);
#endif
    if (ret != 0) {
        mbedtls_pk_free(&pk);
        ESP_LOGW(TAG, "Stored private key parse failed: -0x%04x", static_cast<unsigned>(-ret));
        return ESP_ERR_INVALID_STATE;
    }

    if (mbedtls_pk_get_bitlen(&pk) != 256) {
        mbedtls_pk_free(&pk);
        ESP_LOGW(TAG, "Stored private key is not 256-bit ECDSA P-256");
        return ESP_ERR_INVALID_STATE;
    }

    int spki_len = mbedtls_pk_write_pubkey_der(&pk, spki_out, 160);
    mbedtls_pk_free(&pk);
    if (spki_len <= 0 || static_cast<size_t>(spki_len) > 160) {
        ESP_LOGW(TAG, "Failed exporting stored private key SPKI: %d", spki_len);
        return ESP_ERR_INVALID_STATE;
    }

    size_t len = static_cast<size_t>(spki_len);
    memmove(spki_out, spki_out + (160U - len), len);
    *spki_len_out = len;
    return ESP_OK;
}

/* Compute exact RFC 7469 SPKI SHA-256 pin ("sha256/<44-char-padded-b64>") from leaf cert PEM.
 * Verifies the certificate parses cleanly, includes `expected_hostname` in SAN dNSName,
 * and (when `expected_key_spki` is provided) cryptographically matches the loaded private key. */
static esp_err_t compute_pin_and_verify_cert(const char *cert_pem,
                                             size_t cert_pem_len,
                                             const char *expected_hostname,
                                             const uint8_t *expected_key_spki,
                                             size_t expected_key_spki_len,
                                             char pin_out[PDSH_OPEN_DEVICE_SPKI_PIN_BUF_LEN]) {
    ScopedX509Crt crt;
    if (!crt) {
        return ESP_ERR_NO_MEM;
    }

    int ret = mbedtls_x509_crt_parse(crt.get(),
                                     reinterpret_cast<const unsigned char *>(cert_pem),
                                     cert_pem_len);
    if (ret != 0) {
        ESP_LOGW(TAG, "Stored cert parse failed: -0x%04x", static_cast<unsigned>(-ret));
        return ESP_ERR_INVALID_STATE;
    }

    bool san_matched = false;
    size_t expected_len = strlen(expected_hostname);
    for (const mbedtls_x509_sequence *cur = &crt.get()->subject_alt_names;
         cur != nullptr;
         cur = cur->next) {
        if (cur->buf.p == nullptr || cur->buf.len == 0) {
            continue;
        }
        /* Tag 0x82 = context-specific [2] primitive = dNSName */
        if (cur->buf.tag == (MBEDTLS_ASN1_CONTEXT_SPECIFIC | MBEDTLS_X509_SAN_DNS_NAME)) {
            if (cur->buf.len == expected_len &&
                memcmp(cur->buf.p, expected_hostname, expected_len) == 0) {
                san_matched = true;
                break;
            }
        }
    }
    if (!san_matched) {
        ESP_LOGW(TAG, "Cert SAN does not match hostname %s", expected_hostname);
        return ESP_ERR_INVALID_STATE;
    }

    uint8_t spki_buf[160] = {0};
    const uint8_t *cert_spki = nullptr;
    size_t cert_spki_len = 0;
    if (crt.get()->pk_raw.p != nullptr && crt.get()->pk_raw.len > 0) {
        cert_spki = crt.get()->pk_raw.p;
        cert_spki_len = crt.get()->pk_raw.len;
    } else {
        int spki_len = mbedtls_pk_write_pubkey_der(&crt.get()->pk, spki_buf, sizeof(spki_buf));
        if (spki_len <= 0 || static_cast<size_t>(spki_len) > sizeof(spki_buf)) {
            return ESP_FAIL;
        }
        cert_spki = spki_buf + sizeof(spki_buf) - static_cast<size_t>(spki_len);
        cert_spki_len = static_cast<size_t>(spki_len);
    }

    if (expected_key_spki != nullptr && expected_key_spki_len > 0) {
        if (cert_spki_len != expected_key_spki_len ||
            memcmp(cert_spki, expected_key_spki, cert_spki_len) != 0) {
            ESP_LOGW(TAG, "Stored private key does not match stored certificate SPKI");
            return ESP_ERR_INVALID_STATE;
        }
    }

    uint8_t digest[32] = {0};
    ret = pdsh_sha256_bytes(cert_spki, cert_spki_len, digest);
    if (ret != 0) {
        return ESP_FAIL;
    }

    unsigned char b64[64] = {0};
    size_t b64_len = 0;
    ret = mbedtls_base64_encode(b64, sizeof(b64), &b64_len, digest, sizeof(digest));
    if (ret != 0 || b64_len != 44) {
        return ESP_FAIL;
    }

    int written = snprintf(pin_out,
                           PDSH_OPEN_DEVICE_SPKI_PIN_BUF_LEN,
                           "sha256/%s",
                           reinterpret_cast<const char *>(b64));
    if (written != 51) {
        return ESP_FAIL;
    }
    return ESP_OK;
}

/* Generate an ECDSA P-256 (secp256r1) keypair and self-signed X.509 v3 certificate per
 * spec/device/v1/open-device.md §2.4:
 *   - Validity: notBefore = 20250101000000, notAfter = 20491231235959
 *   - BasicConstraints: CA:FALSE (critical)
 *   - KeyUsage: digitalSignature
 *   - ExtendedKeyUsage: id-kp-serverAuth (1.3.6.1.5.5.7.3.1)
 *   - SubjectAltName: dNSName = H (exact, no wildcard)
 */
static esp_err_t generate_p256_key_and_cert(const char *hostname,
                                            const char *cert_org,
                                            char key_pem[PDSH_OPEN_DEVICE_KEY_PEM_MAX_LEN],
                                            size_t *key_pem_len,
                                            char cert_pem[PDSH_OPEN_DEVICE_CERT_PEM_MAX_LEN],
                                            size_t *cert_pem_len) {
    esp_err_t result = ESP_FAIL;
    mbedtls_pk_context key;
    mbedtls_x509write_cert crt;

    mbedtls_pk_init(&key);
    mbedtls_x509write_crt_init(&crt);

    int ret = 0;

#if MBEDTLS_VERSION_MAJOR >= 4
    {
        psa_status_t st = psa_crypto_init();
        if (st != PSA_SUCCESS) {
            ESP_LOGE(TAG, "psa_crypto_init failed: %d", static_cast<int>(st));
            goto cleanup;
        }
        psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
        psa_set_key_type(&attr, PSA_KEY_TYPE_ECC_KEY_PAIR(PSA_ECC_FAMILY_SECP_R1));
        psa_set_key_bits(&attr, 256);
        psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_SIGN_HASH | PSA_KEY_USAGE_EXPORT);
        psa_set_key_algorithm(&attr, PSA_ALG_ECDSA(PSA_ALG_SHA_256));

        psa_key_id_t psa_key = 0;
        st = psa_generate_key(&attr, &psa_key);
        psa_reset_key_attributes(&attr);
        if (st != PSA_SUCCESS) {
            ESP_LOGE(TAG, "psa_generate_key(P-256) failed: %d", static_cast<int>(st));
            goto cleanup;
        }
        ret = mbedtls_pk_copy_from_psa(psa_key, &key);
        psa_destroy_key(psa_key);
        if (ret != 0) {
            ESP_LOGE(TAG, "mbedtls_pk_copy_from_psa failed: -0x%04x", static_cast<unsigned>(-ret));
            goto cleanup;
        }
    }
#else
    ret = mbedtls_pk_setup(&key, mbedtls_pk_info_from_type(MBEDTLS_PK_ECKEY));
    if (ret != 0) {
        ESP_LOGE(TAG, "mbedtls_pk_setup failed: -0x%04x", static_cast<unsigned>(-ret));
        goto cleanup;
    }

    ret = mbedtls_ecp_gen_key(MBEDTLS_ECP_DP_SECP256R1,
                              mbedtls_pk_ec(key),
                              pdsh_hw_rng,
                              nullptr);
    if (ret != 0) {
        ESP_LOGE(TAG, "mbedtls_ecp_gen_key(secp256r1) failed: -0x%04x", static_cast<unsigned>(-ret));
        goto cleanup;
    }
#endif

    mbedtls_x509write_crt_set_version(&crt, MBEDTLS_X509_CRT_VERSION_3);
    mbedtls_x509write_crt_set_md_alg(&crt, MBEDTLS_MD_SHA256);
    mbedtls_x509write_crt_set_subject_key(&crt, &key);
    mbedtls_x509write_crt_set_issuer_key(&crt, &key);

    /* Positive 16-byte hardware-random serial number. */
    {
        uint8_t serial[16];
        esp_fill_random(serial, sizeof(serial));
        serial[0] = static_cast<uint8_t>((serial[0] & 0x7F) | 0x01);
        ret = mbedtls_x509write_crt_set_serial_raw(&crt, serial, sizeof(serial));
        if (ret != 0) {
            ESP_LOGE(TAG, "set_serial_raw failed: -0x%04x", static_cast<unsigned>(-ret));
            goto cleanup;
        }
    }

    {
        char dn[128];
        int dn_len = snprintf(dn, sizeof(dn), "CN=%s,O=%s", hostname, cert_org);
        if (dn_len <= 0 || static_cast<size_t>(dn_len) >= sizeof(dn)) {
            ESP_LOGE(TAG, "Subject DN exceeds buffer");
            goto cleanup;
        }
        ret = mbedtls_x509write_crt_set_subject_name(&crt, dn);
        if (ret != 0) {
            ESP_LOGE(TAG, "set_subject_name failed: -0x%04x", static_cast<unsigned>(-ret));
            goto cleanup;
        }
        ret = mbedtls_x509write_crt_set_issuer_name(&crt, dn);
        if (ret != 0) {
            ESP_LOGE(TAG, "set_issuer_name failed: -0x%04x", static_cast<unsigned>(-ret));
            goto cleanup;
        }
    }

    /* Fixed MCU-friendly UTCTime validity window (open-device.md §2.4): 2025-01-01..2049-12-31. */
    ret = mbedtls_x509write_crt_set_validity(&crt, "20250101000000", "20491231235959");
    if (ret != 0) {
        ESP_LOGE(TAG, "set_validity failed: -0x%04x", static_cast<unsigned>(-ret));
        goto cleanup;
    }

    /* BasicConstraints: CA:FALSE, critical=1 (ASN.1 DER empty SEQUENCE 0x30 0x00). */
    {
        static const unsigned char kBcDer[2] = {0x30, 0x00};
        ret = mbedtls_x509write_crt_set_extension(&crt,
                                                  MBEDTLS_OID_BASIC_CONSTRAINTS,
                                                  MBEDTLS_OID_SIZE(MBEDTLS_OID_BASIC_CONSTRAINTS),
                                                  /*critical=*/1,
                                                  kBcDer,
                                                  sizeof(kBcDer));
        if (ret != 0) {
            ESP_LOGE(TAG, "set BasicConstraints failed: -0x%04x", static_cast<unsigned>(-ret));
            goto cleanup;
        }
    }

    /* KeyUsage: digitalSignature (standard for ECDSA TLS leaf certificates). */
    ret = mbedtls_x509write_crt_set_key_usage(&crt, MBEDTLS_X509_KU_DIGITAL_SIGNATURE);
    if (ret != 0) {
        ESP_LOGE(TAG, "set KeyUsage failed: -0x%04x", static_cast<unsigned>(-ret));
        goto cleanup;
    }

    /* ExtendedKeyUsage: SEQUENCE { OID 1.3.6.1.5.5.7.3.1 (id-kp-serverAuth) }. */
    {
        static const unsigned char kEkuDer[12] = {
            0x30, 0x0A,
            0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01,
        };
        ret = mbedtls_x509write_crt_set_extension(&crt,
                                                  MBEDTLS_OID_EXTENDED_KEY_USAGE,
                                                  MBEDTLS_OID_SIZE(MBEDTLS_OID_EXTENDED_KEY_USAGE),
                                                  /*critical=*/0,
                                                  kEkuDer,
                                                  sizeof(kEkuDer));
        if (ret != 0) {
            ESP_LOGE(TAG, "set ExtendedKeyUsage failed: -0x%04x", static_cast<unsigned>(-ret));
            goto cleanup;
        }
    }

    /* SubjectAltName: SEQUENCE { [2] IMPLICIT IA5String hostname } (exact dNSName = H). */
    {
        size_t hlen = strlen(hostname);
        if (hlen == 0 || hlen > 120) {
            ESP_LOGE(TAG, "Invalid hostname length for SAN: %u", static_cast<unsigned>(hlen));
            goto cleanup;
        }
        unsigned char san_der[128];
        size_t idx = 0;
        size_t inner_len = 2 + hlen; /* 0x82 + 1-byte length + hostname */
        san_der[idx++] = 0x30;       /* SEQUENCE */
        if (inner_len < 128) {
            san_der[idx++] = static_cast<unsigned char>(inner_len);
        } else {
            san_der[idx++] = 0x81;
            san_der[idx++] = static_cast<unsigned char>(inner_len);
        }
        san_der[idx++] = 0x82; /* [2] IMPLICIT IA5String (dNSName) */
        san_der[idx++] = static_cast<unsigned char>(hlen);
        memcpy(san_der + idx, hostname, hlen);
        idx += hlen;

        ret = mbedtls_x509write_crt_set_extension(&crt,
                                                  MBEDTLS_OID_SUBJECT_ALT_NAME,
                                                  MBEDTLS_OID_SIZE(MBEDTLS_OID_SUBJECT_ALT_NAME),
                                                  /*critical=*/0,
                                                  san_der,
                                                  idx);
        if (ret != 0) {
            ESP_LOGE(TAG, "set SubjectAltName failed: -0x%04x", static_cast<unsigned>(-ret));
            goto cleanup;
        }
    }

    secure_zero(key_pem, PDSH_OPEN_DEVICE_KEY_PEM_MAX_LEN);
    ret = mbedtls_pk_write_key_pem(&key,
                                   reinterpret_cast<unsigned char *>(key_pem),
                                   PDSH_OPEN_DEVICE_KEY_PEM_MAX_LEN);
    if (ret != 0) {
        ESP_LOGE(TAG, "mbedtls_pk_write_key_pem failed: -0x%04x", static_cast<unsigned>(-ret));
        goto cleanup;
    }
    *key_pem_len = strlen(key_pem) + 1;

    memset(cert_pem, 0, PDSH_OPEN_DEVICE_CERT_PEM_MAX_LEN);
#if MBEDTLS_VERSION_MAJOR >= 4
    ret = mbedtls_x509write_crt_pem(&crt,
                                    reinterpret_cast<unsigned char *>(cert_pem),
                                    PDSH_OPEN_DEVICE_CERT_PEM_MAX_LEN);
#else
    ret = mbedtls_x509write_crt_pem(&crt,
                                    reinterpret_cast<unsigned char *>(cert_pem),
                                    PDSH_OPEN_DEVICE_CERT_PEM_MAX_LEN,
                                    pdsh_hw_rng,
                                    nullptr);
#endif
    if (ret != 0) {
        ESP_LOGE(TAG, "mbedtls_x509write_crt_pem failed: -0x%04x", static_cast<unsigned>(-ret));
        goto cleanup;
    }
    *cert_pem_len = strlen(cert_pem) + 1;

    result = ESP_OK;

cleanup:
    if (result != ESP_OK) {
        secure_zero(key_pem, PDSH_OPEN_DEVICE_KEY_PEM_MAX_LEN);
        *key_pem_len = 0;
        memset(cert_pem, 0, PDSH_OPEN_DEVICE_CERT_PEM_MAX_LEN);
        *cert_pem_len = 0;
    }
    mbedtls_x509write_crt_free(&crt);
    mbedtls_pk_free(&key);
    return result;
}

static void erase_identity_namespace(void) {
    ScopedNvsHandle nvs;
    if (nvs.open(PDSH_OPEN_DEVICE_NVS_NAMESPACE, NVS_READWRITE) == ESP_OK) {
        esp_err_t erase_err = nvs_erase_all(nvs.get());
        if (erase_err == ESP_OK) {
            erase_err = nvs_commit(nvs.get());
        }
        if (erase_err != ESP_OK) {
            ESP_LOGW(TAG, "Failed erasing NVS '%s': %s",
                     PDSH_OPEN_DEVICE_NVS_NAMESPACE, esp_err_to_name(erase_err));
        }
    }
}

static esp_err_t save_identity_to_nvs(const pdsh_open_device_identity_t *id) {
    ScopedNvsHandle nvs;
    esp_err_t err = nvs.open(PDSH_OPEN_DEVICE_NVS_NAMESPACE, NVS_READWRITE);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "nvs_open(%s) failed: %s",
                 PDSH_OPEN_DEVICE_NVS_NAMESPACE, esp_err_to_name(err));
        return err;
    }

    /* Wipe any stale/partial/type-mismatched keys in "pdsh_id" before persisting fresh set. */
    (void)nvs_erase_all(nvs.get());

    err = nvs_set_str(nvs.get(), kNvsKeyDevId, id->device_id);
    if (err == ESP_OK) err = nvs_set_str(nvs.get(), kNvsKeyToken, id->token);
    if (err == ESP_OK) err = nvs_set_blob(nvs.get(), kNvsKeyKeyPem, id->key_pem, id->key_pem_len);
    if (err == ESP_OK) err = nvs_set_blob(nvs.get(), kNvsKeyCertPem, id->cert_pem, id->cert_pem_len);
    if (err == ESP_OK) err = nvs_set_u32(nvs.get(), kNvsKeyBootId, id->boot_id);
    if (err == ESP_OK) err = nvs_commit(nvs.get());

    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Failed saving identity to NVS: %s", esp_err_to_name(err));
        /* Clean up half-written entries so next boot self-heals cleanly. */
        (void)nvs_erase_all(nvs.get());
        (void)nvs_commit(nvs.get());
    }
    return err;
}

static esp_err_t try_load_identity_from_nvs(pdsh_open_device_identity_t *id) {
    ScopedNvsHandle nvs;
    esp_err_t err = nvs.open(PDSH_OPEN_DEVICE_NVS_NAMESPACE, NVS_READWRITE);
    if (err != ESP_OK) {
        return err;
    }

    size_t len_dev = sizeof(id->device_id);
    size_t len_tok = sizeof(id->token);
    size_t len_key = sizeof(id->key_pem);
    size_t len_crt = sizeof(id->cert_pem);

    err = nvs_get_str(nvs.get(), kNvsKeyDevId, id->device_id, &len_dev);
    if (err == ESP_OK) err = nvs_get_str(nvs.get(), kNvsKeyToken, id->token, &len_tok);
    if (err == ESP_OK) err = nvs_get_blob(nvs.get(), kNvsKeyKeyPem, id->key_pem, &len_key);
    if (err == ESP_OK) err = nvs_get_blob(nvs.get(), kNvsKeyCertPem, id->cert_pem, &len_crt);
    if (err != ESP_OK) {
        return err;
    }

    if (!is_valid_uuid_v4(id->device_id) ||
        !pdsh_open_device_is_valid_token(id->token) ||
        len_key == 0 || len_crt == 0 ||
        id->key_pem[len_key - 1] != '\0' ||
        id->cert_pem[len_crt - 1] != '\0') {
        return ESP_ERR_INVALID_STATE;
    }

    id->key_pem_len = len_key;
    id->cert_pem_len = len_crt;

    uint8_t key_spki[160] = {0};
    size_t key_spki_len = 0;
    err = verify_private_key_and_extract_spki(id->key_pem, id->key_pem_len,
                                              key_spki, &key_spki_len);
    if (err != ESP_OK) {
        return err;
    }

    err = compute_pin_and_verify_cert(id->cert_pem, id->cert_pem_len,
                                      id->hostname, key_spki, key_spki_len,
                                      id->spki_pin);
    if (err != ESP_OK) {
        return err;
    }

    uint32_t prev_boot = 0;
    if (nvs_get_u32(nvs.get(), kNvsKeyBootId, &prev_boot) == ESP_OK) {
        id->boot_id = (prev_boot < UINT32_MAX) ? (prev_boot + 1U) : 1U;
    } else {
        id->boot_id = 1U;
    }
    if (nvs_set_u32(nvs.get(), kNvsKeyBootId, id->boot_id) == ESP_OK) {
        (void)nvs_commit(nvs.get());
    }
    return ESP_OK;
}

static esp_err_t create_and_persist_identity(const char *cert_org,
                                             pdsh_open_device_identity_t *out) {
    generate_uuid_v4(out->device_id);
    generate_bearer_token(out->token);
    out->boot_id = 1U;

    esp_err_t err = generate_p256_key_and_cert(out->hostname,
                                               cert_org,
                                               out->key_pem,
                                               &out->key_pem_len,
                                               out->cert_pem,
                                               &out->cert_pem_len);
    if (err != ESP_OK) {
        pdsh_open_device_identity_zeroize(out);
        return err;
    }

    uint8_t key_spki[160] = {0};
    size_t key_spki_len = 0;
    err = verify_private_key_and_extract_spki(out->key_pem, out->key_pem_len,
                                              key_spki, &key_spki_len);
    if (err == ESP_OK) {
        err = compute_pin_and_verify_cert(out->cert_pem,
                                          out->cert_pem_len,
                                          out->hostname,
                                          key_spki,
                                          key_spki_len,
                                          out->spki_pin);
    }
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Self-check of generated key/cert/pin failed");
        pdsh_open_device_identity_zeroize(out);
        return err;
    }

    err = save_identity_to_nvs(out);
    if (err != ESP_OK) {
        pdsh_open_device_identity_zeroize(out);
        return err;
    }

    /* SECURITY: never log Bearer token or private key PEM. */
    ESP_LOGI(TAG, "Provisioned open-device-v1 identity: device_id=%s host=%s pin=%s",
             out->device_id, out->hostname, out->spki_pin);
    return ESP_OK;
}

void pdsh_open_device_identity_zeroize(pdsh_open_device_identity_t *id) {
    if (!id) {
        return;
    }
    secure_zero(id->token, sizeof(id->token));
    secure_zero(id->key_pem, sizeof(id->key_pem));
    memset(id, 0, sizeof(*id));
}

esp_err_t pdsh_open_device_identity_load_or_create(
    const pdsh_open_device_identity_config_t *cfg,
    pdsh_open_device_identity_t *out) {
    if (!out) {
        return ESP_ERR_INVALID_ARG;
    }

    const char *prefix = nullptr;
    const char *cert_org = nullptr;
    esp_err_t err = resolve_identity_config(cfg, &prefix, &cert_org);
    if (err != ESP_OK) {
        return err;
    }

    pdsh_open_device_identity_zeroize(out);

#if MBEDTLS_VERSION_MAJOR >= 4
    if (psa_crypto_init() != PSA_SUCCESS) {
        ESP_LOGE(TAG, "psa_crypto_init failed");
        return ESP_FAIL;
    }
#endif

    err = compute_canonical_hostname(prefix,
                                     out->short_hostname,
                                     sizeof(out->short_hostname),
                                     out->hostname,
                                     sizeof(out->hostname));
    if (err != ESP_OK) {
        return err;
    }

    esp_err_t load_err = try_load_identity_from_nvs(out);
    if (load_err == ESP_OK) {
        ESP_LOGI(TAG, "Loaded open-device-v1 identity: device_id=%s boot_id=%lu host=%s pin=%s",
                 out->device_id,
                 static_cast<unsigned long>(out->boot_id),
                 out->hostname,
                 out->spki_pin);
        return ESP_OK;
    }

    if (load_err != ESP_ERR_NVS_NOT_FOUND) {
        ESP_LOGW(TAG, "NVS '%s' identity incomplete or invalid (%s); erasing and self-healing...",
                 PDSH_OPEN_DEVICE_NVS_NAMESPACE, esp_err_to_name(load_err));
        erase_identity_namespace();
    }

    /* Clear any partial/stale fields loaded before generating a fresh identity. */
    char saved_short[PDSH_OPEN_DEVICE_HOSTNAME_MAX_LEN] = {0};
    char saved_host[PDSH_OPEN_DEVICE_HOSTNAME_MAX_LEN] = {0};
    snprintf(saved_short, sizeof(saved_short), "%s", out->short_hostname);
    snprintf(saved_host, sizeof(saved_host), "%s", out->hostname);
    pdsh_open_device_identity_zeroize(out);
    snprintf(out->short_hostname, sizeof(out->short_hostname), "%s", saved_short);
    snprintf(out->hostname, sizeof(out->hostname), "%s", saved_host);

    ESP_LOGI(TAG, "No valid identity in NVS '%s'; generating ECDSA P-256 identity...",
             PDSH_OPEN_DEVICE_NVS_NAMESPACE);
    return create_and_persist_identity(cert_org, out);
}

esp_err_t pdsh_open_device_identity_factory_reset(
    const pdsh_open_device_identity_config_t *cfg,
    pdsh_open_device_identity_t *out) {
    if (!out) {
        return ESP_ERR_INVALID_ARG;
    }

    const char *prefix = nullptr;
    const char *cert_org = nullptr;
    esp_err_t err = resolve_identity_config(cfg, &prefix, &cert_org);
    if (err != ESP_OK) {
        return err;
    }

    erase_identity_namespace();

    pdsh_open_device_identity_zeroize(out);
#if MBEDTLS_VERSION_MAJOR >= 4
    if (psa_crypto_init() != PSA_SUCCESS) {
        ESP_LOGE(TAG, "psa_crypto_init failed");
        return ESP_FAIL;
    }
#endif

    err = compute_canonical_hostname(prefix,
                                     out->short_hostname,
                                     sizeof(out->short_hostname),
                                     out->hostname,
                                     sizeof(out->hostname));
    if (err != ESP_OK) {
        return err;
    }
    return create_and_persist_identity(cert_org, out);
}

esp_err_t pdsh_open_device_identity_format_enrollment_json(
    const pdsh_open_device_identity_t *id,
    uint16_t port,
    char *out_buf,
    size_t out_len) {
    if (!id || !out_buf || out_len == 0 || port == 0) {
        return ESP_ERR_INVALID_ARG;
    }
    if (!pdsh_open_device_is_valid_hostname(id->hostname) ||
        id->spki_pin[0] == '\0' ||
        !pdsh_open_device_is_valid_token(id->token)) {
        out_buf[0] = '\0';
        return ESP_ERR_INVALID_STATE;
    }

    int written = 0;
    if (port == 443) {
        written = snprintf(out_buf,
                           out_len,
                           "{\"v\":1,\"url\":\"https://%s/mcp\",\"pins\":[\"%s\"],\"token\":\"%s\"}",
                           id->hostname,
                           id->spki_pin,
                           id->token);
    } else {
        written = snprintf(out_buf,
                           out_len,
                           "{\"v\":1,\"url\":\"https://%s:%u/mcp\",\"pins\":[\"%s\"],\"token\":\"%s\"}",
                           id->hostname,
                           static_cast<unsigned>(port),
                           id->spki_pin,
                           id->token);
    }

    if (written <= 0 ||
        static_cast<size_t>(written) >= out_len ||
        written > PDSH_OPEN_DEVICE_ENROLL_JSON_MAX) {
        secure_zero(out_buf, out_len);
        return ESP_ERR_INVALID_SIZE;
    }
    return ESP_OK;
}
