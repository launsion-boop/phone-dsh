// SPDX-License-Identifier: MIT
// Metalio E-Ink 4 Plus (ESP32-S31) ELF app extension built on `pdsh_open_device`.
//
// All open-device-v1 plumbing (NVS "pdsh_id" identity, ECDSA P-256 self-signed X.509 v3 cert,
// RFC 7469 SPKI pin, mDNS `_pdsh-mcp._tcp`, fail-closed Host/Origin/Bearer auth middleware,
// and Streamable HTTP `/mcp` JSON-RPC 2.0 + `device.meta`) lives in
// `firmware/components/pdsh_open_device/`.
//
// This module adds only Metalio-specific SD card ELF app management:
//   - MCP tools: `metalio.storage`, `metalio.list_apps`, `metalio.install_app`, `metalio.remove_app`
//   - Authenticated HTTPS route: `POST /metalio/apps/upload` (zero-copy streaming ELF32 RISC-V installer)

#include "pdsh_metalio_open_device.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <new>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include "lwip/inet.h"
#include "lwip/sockets.h"
#include <sys/stat.h>
#include <unistd.h>

#include "cJSON.h"
#include "esp_log.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "esp_vfs_fat.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "mbedtls/base64.h"
#include "mbedtls/build_info.h"
#if MBEDTLS_VERSION_MAJOR >= 4
#include "psa/crypto.h"
#else
#include "mbedtls/sha256.h"
#endif

static const char *TAG = "pdsh_metalio";

static constexpr TickType_t kStateLockTimeout  = pdMS_TO_TICKS(5000);
static constexpr size_t     kMaxMcpBodyBytes   = 6U * 1024U * 1024U; /* Supports 4 MiB ELF base64 fallback on PSRAM */
static constexpr size_t     kStreamChunkBytes  = 4096U;
static constexpr size_t     kXzicBytes         = 2064U;
static constexpr size_t     kXzicBase64Len     = 2752U;
static constexpr size_t     kMaxAppNameBytes   = 40U;
static constexpr size_t     kMaxAppNameEnBytes = 64U;
static constexpr size_t     kMaxAppIdBytes     = 48U;
static constexpr size_t     kMaxDescBytes      = 240U;
static constexpr size_t     kPathBufLen        = 320U;
static constexpr int        kMaxRemoveDepth    = 8;
static constexpr size_t     kMaxPairBodyBytes  = 512U;
static constexpr size_t     kMaxClientNameBytes = 32U;
static constexpr int64_t    kPairTtlUs         = static_cast<int64_t>(PDSH_METALIO_PAIR_TTL_SEC) * 1000000LL;

/* Vector E-Ink reader logo compliant with open-device.md §4.3 (<= 2048 B, no A/a arc commands). */
static const char *kMetalioVectorLogoJson =
    "{\"type\":\"vector\",\"viewbox\":24,\"bg\":\"#111827\",\"paths\":["
    "{\"d\":\"M5 3H19V21H5Z\",\"fill\":\"#F3F4F6\"},"
    "{\"d\":\"M7 6H17V16H7Z\",\"fill\":\"#1F2937\"},"
    "{\"d\":\"M9 9H15M9 12H13\",\"stroke\":\"#E5E7EB\",\"stroke_width\":1.5},"
    "{\"d\":\"M10 18.5H14\",\"stroke\":\"#6B7280\",\"stroke_width\":1.5}"
    "]}";

static const char *kInstallAppSchemaJson =
    "{\"type\":\"object\","
    "\"properties\":{"
    "\"appId\":{\"type\":\"string\"},"
    "\"name\":{\"type\":\"string\"},"
    "\"nameEn\":{\"type\":\"string\"},"
    "\"version\":{\"type\":\"string\"},"
    "\"description\":{\"type\":\"string\"},"
    "\"sha256\":{\"type\":\"string\"},"
    "\"elfBase64\":{\"type\":\"string\"},"
    "\"iconBase64\":{\"type\":\"string\"}"
    "},"
    "\"required\":[\"appId\",\"name\",\"version\",\"sha256\",\"elfBase64\"],"
    "\"additionalProperties\":false}";

static const char *kRemoveAppSchemaJson =
    "{\"type\":\"object\","
    "\"properties\":{\"name\":{\"type\":\"string\"}},"
    "\"required\":[\"name\"],"
    "\"additionalProperties\":false}";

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

class ScopedHeapBuf {
public:
    explicit ScopedHeapBuf(void *ptr = nullptr) : ptr_(ptr) {}
    ~ScopedHeapBuf() { reset(); }

    ScopedHeapBuf(const ScopedHeapBuf &) = delete;
    ScopedHeapBuf &operator=(const ScopedHeapBuf &) = delete;

    void *get() const { return ptr_; }
    uint8_t *as_u8() const { return static_cast<uint8_t *>(ptr_); }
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

class ScopedDir {
public:
    explicit ScopedDir(DIR *d = nullptr) : dir_(d) {}
    ~ScopedDir() { close(); }

    ScopedDir(const ScopedDir &) = delete;
    ScopedDir &operator=(const ScopedDir &) = delete;

    void close() {
        if (dir_) {
            closedir(dir_);
            dir_ = nullptr;
        }
    }

    DIR *get() const { return dir_; }
    explicit operator bool() const { return dir_ != nullptr; }

private:
    DIR *dir_ = nullptr;
};

class ScopedFile {
public:
    explicit ScopedFile(FILE *fp = nullptr) : fp_(fp) {}
    ~ScopedFile() {
        if (fp_) {
            fclose(fp_);
        }
    }

    ScopedFile(const ScopedFile &) = delete;
    ScopedFile &operator=(const ScopedFile &) = delete;

    FILE *get() const { return fp_; }
    explicit operator bool() const { return fp_ != nullptr; }

private:
    FILE *fp_ = nullptr;
};

class ScopedTempFd {
public:
    ScopedTempFd(int fd, const char *tmp_path) : fd_(fd), tmp_path_(tmp_path) {}
    ~ScopedTempFd() { abort_cleanup(); }

    ScopedTempFd(const ScopedTempFd &) = delete;
    ScopedTempFd &operator=(const ScopedTempFd &) = delete;

    int fd() const { return fd_; }
    bool valid() const { return fd_ >= 0; }

    bool sync_and_close() {
        if (fd_ < 0) {
            return false;
        }
        int sync_rc = fsync(fd_);
        int close_rc = close(fd_);
        fd_ = -1;
        return (sync_rc == 0 && close_rc == 0);
    }

    void disown_temp() { unlink_on_exit_ = false; }

    void abort_cleanup() {
        if (fd_ >= 0) {
            close(fd_);
            fd_ = -1;
        }
        if (unlink_on_exit_ && tmp_path_ && tmp_path_[0]) {
            unlink(tmp_path_);
            unlink_on_exit_ = false;
        }
    }

private:
    int fd_ = -1;
    const char *tmp_path_ = nullptr;
    bool unlink_on_exit_ = true;
};

struct PdshSha256Stream {
#if MBEDTLS_VERSION_MAJOR >= 4
    psa_hash_operation_t op = PSA_HASH_OPERATION_INIT;
#else
    mbedtls_sha256_context ctx;
#endif
    bool active = false;

    PdshSha256Stream() = default;
    ~PdshSha256Stream() { abort(); }

    PdshSha256Stream(const PdshSha256Stream &) = delete;
    PdshSha256Stream &operator=(const PdshSha256Stream &) = delete;

    bool start() {
        abort();
#if MBEDTLS_VERSION_MAJOR >= 4
        op = PSA_HASH_OPERATION_INIT;
        active = (psa_hash_setup(&op, PSA_ALG_SHA_256) == PSA_SUCCESS);
        return active;
#else
        mbedtls_sha256_init(&ctx);
        if (mbedtls_sha256_starts(&ctx, 0) == 0) {
            active = true;
            return true;
        }
        mbedtls_sha256_free(&ctx);
        return false;
#endif
    }

    bool update(const uint8_t *data, size_t len) {
        if (!active) return false;
#if MBEDTLS_VERSION_MAJOR >= 4
        return psa_hash_update(&op, data, len) == PSA_SUCCESS;
#else
        return mbedtls_sha256_update(&ctx, data, len) == 0;
#endif
    }

    bool finish(uint8_t digest[32]) {
        if (!active) return false;
        active = false;
#if MBEDTLS_VERSION_MAJOR >= 4
        size_t out_len = 0;
        psa_status_t st = psa_hash_finish(&op, digest, 32, &out_len);
        return st == PSA_SUCCESS && out_len == 32;
#else
        bool ok = (mbedtls_sha256_finish(&ctx, digest) == 0);
        mbedtls_sha256_free(&ctx);
        return ok;
#endif
    }

    void abort() {
        if (!active) return;
        active = false;
#if MBEDTLS_VERSION_MAJOR >= 4
        psa_hash_abort(&op);
#else
        mbedtls_sha256_free(&ctx);
#endif
    }
};

/* Heap-allocated scratch for streaming upload & install paths so httpd stack stays < 1 KiB. */
struct UploadWorkBuf {
    char expected_sha[72];
    char app_id[64];
    char raw_name[160];
    char app_name[64];
    char app_version[32];
    char raw_name_en[200];
    char app_name_en[kMaxAppNameEnBytes + 1];
    char raw_desc[768];
    char app_desc[kMaxDescBytes + 1];
    char app_dir[kPathBufLen];
    char tmp_elf[kPathBufLen];
    char final_elf[kPathBufLen];
};

struct InstallPathBuf {
    char app_dir[kPathBufLen];
    char tmp_elf[kPathBufLen];
    char final_elf[kPathBufLen];
};

struct ManifestPathBuf {
    char tmp_path[kPathBufLen];
    char final_path[kPathBufLen];
};

struct ListEntryPathBuf {
    char app_dir[kPathBufLen];
    char elf_path[kPathBufLen];
    char manifest_path[kPathBufLen];
};

}  // namespace

enum class PairState : uint8_t {
    None = 0,
    Pending,
    Approved,
    Denied,
};

struct PairSession {
    PairState state = PairState::None;
    char      request_id[17] = {0};
    char      pair_secret[33] = {0};
    char      client_name[48] = {0};
    char      source_ip[46] = {0};
    int64_t   expires_at_us = 0;
};

struct MetalioState {
    /* Lock hierarchy: lifecycle_mutex -> state_mutex.
     * HTTP/MCP handlers only touch state_mutex briefly for config snapshots,
     * install_mutex for SD card mutations, and pair_mutex (leaf lock) for pairing state;
     * they NEVER acquire lifecycle_mutex or invoke user callbacks while holding any mutex. */
    SemaphoreHandle_t         lifecycle_mutex = nullptr;
    StaticSemaphore_t         lifecycle_mutex_buf = {};
    SemaphoreHandle_t         state_mutex = nullptr;
    StaticSemaphore_t         state_mutex_buf = {};
    SemaphoreHandle_t         install_mutex = nullptr;
    StaticSemaphore_t         install_mutex_buf = {};
    SemaphoreHandle_t         pair_mutex = nullptr;
    StaticSemaphore_t         pair_mutex_buf = {};
    pdsh_open_device_handle_t device = nullptr;

    uint16_t port = PDSH_METALIO_DEFAULT_PORT;
    char     apps_root[192] = PDSH_METALIO_DEFAULT_APPS_ROOT;
    char     sd_mount[64] = PDSH_METALIO_DEFAULT_SD_MOUNT;
    char     fw_version[40] = PDSH_METALIO_DEFAULT_FW_VERSION;
    char     display_title[64] = PDSH_METALIO_DEFAULT_TITLE;
    void   (*on_apps_changed)(void) = nullptr;
    void   (*on_pair_request)(const pdsh_metalio_pair_prompt_t *prompt) = nullptr;
    void   (*on_pair_dismiss)(void) = nullptr;

    PairSession pair = {};
};

static portMUX_TYPE g_init_mux = portMUX_INITIALIZER_UNLOCKED;
static MetalioState g_metalio;

static void secure_zero(void *ptr, size_t len) {
    if (!ptr || len == 0) {
        return;
    }
    volatile uint8_t *p = static_cast<volatile uint8_t *>(ptr);
    while (len-- > 0) {
        *p++ = 0;
    }
}

static bool ensure_mutexes(void) {
    portENTER_CRITICAL(&g_init_mux);
    if (!g_metalio.lifecycle_mutex) {
        g_metalio.lifecycle_mutex = xSemaphoreCreateMutexStatic(&g_metalio.lifecycle_mutex_buf);
    }
    if (!g_metalio.state_mutex) {
        g_metalio.state_mutex = xSemaphoreCreateMutexStatic(&g_metalio.state_mutex_buf);
    }
    if (!g_metalio.install_mutex) {
        g_metalio.install_mutex = xSemaphoreCreateMutexStatic(&g_metalio.install_mutex_buf);
    }
    if (!g_metalio.pair_mutex) {
        g_metalio.pair_mutex = xSemaphoreCreateMutexStatic(&g_metalio.pair_mutex_buf);
    }
    portEXIT_CRITICAL(&g_init_mux);
    return g_metalio.lifecycle_mutex != nullptr &&
           g_metalio.state_mutex != nullptr &&
           g_metalio.install_mutex != nullptr &&
           g_metalio.pair_mutex != nullptr;
}

static bool snapshot_sd_mount(char *out, size_t cap) {
    if (!out || cap == 0 || !ensure_mutexes()) {
        return false;
    }
    ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return false;
    }
    int n = snprintf(out, cap, "%s", g_metalio.sd_mount);
    return n > 0 && static_cast<size_t>(n) < cap;
}

static bool snapshot_apps_root(char *out, size_t cap) {
    if (!out || cap == 0 || !ensure_mutexes()) {
        return false;
    }
    ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return false;
    }
    int n = snprintf(out, cap, "%s", g_metalio.apps_root);
    return n > 0 && static_cast<size_t>(n) < cap;
}

static void notify_apps_changed(void) {
    void (*cb)(void) = nullptr;
    if (ensure_mutexes()) {
        ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
        if (lock.locked()) {
            cb = g_metalio.on_apps_changed;
        }
    }
    if (cb) {
        cb();
    }
}

static void notify_pair_request(const pdsh_metalio_pair_prompt_t *prompt) {
    if (!prompt) {
        return;
    }
    void (*cb)(const pdsh_metalio_pair_prompt_t *) = nullptr;
    if (ensure_mutexes()) {
        ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
        if (lock.locked()) {
            cb = g_metalio.on_pair_request;
        }
    }
    if (cb) {
        cb(prompt);
    }
}

static void notify_pair_dismiss(void) {
    void (*cb)(void) = nullptr;
    if (ensure_mutexes()) {
        ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
        if (lock.locked()) {
            cb = g_metalio.on_pair_dismiss;
        }
    }
    if (cb) {
        cb();
    }
}

static void clear_active_pair_and_dismiss(void) {
    if (!ensure_mutexes()) {
        return;
    }
    bool had_session = false;
    {
        ScopedMutex lock(g_metalio.pair_mutex, kStateLockTimeout);
        if (lock.locked() && g_metalio.pair.state != PairState::None) {
            had_session = true;
            secure_zero(&g_metalio.pair, sizeof(g_metalio.pair));
        }
    }
    if (had_session) {
        notify_pair_dismiss();
    }
}

static bool pdsh_sha256_once(const uint8_t *data, size_t len, uint8_t digest[32]) {
#if MBEDTLS_VERSION_MAJOR >= 4
    size_t out_len = 0;
    return psa_hash_compute(PSA_ALG_SHA_256, data, len, digest, 32, &out_len) == PSA_SUCCESS &&
           out_len == 32;
#else
    return mbedtls_sha256(data, len, digest, 0) == 0;
#endif
}

static void sha256_to_hex(const uint8_t digest[32], char hex_out[65]) {
    static const char kHex[] = "0123456789abcdef";
    for (int i = 0; i < 32; ++i) {
        hex_out[i * 2]     = kHex[(digest[i] >> 4) & 0x0F];
        hex_out[i * 2 + 1] = kHex[digest[i] & 0x0F];
    }
    hex_out[64] = '\0';
}

/* ---------------- Strict input, FAT32 path, ELF & XZIC validators ---------------- */

static bool is_valid_app_id(const char *s) {
    if (!s) return false;
    size_t len = strlen(s);
    if (len == 0 || len > kMaxAppIdBytes) return false;
    if (s[0] < 'a' || s[0] > 'z') return false;
    for (size_t i = 0; i < len; ++i) {
        char c = s[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
        if (!ok) return false;
    }
    return true;
}

static bool is_valid_version(const char *s) {
    if (!s) return false;
    size_t len = strlen(s);
    if (len < 5 || len > 20) return false;

    int parts = 0;
    const char *p = s;
    while (parts < 3) {
        const char *start = p;
        while (*p >= '0' && *p <= '9') {
            ++p;
        }
        size_t dlen = static_cast<size_t>(p - start);
        if (dlen == 0 || dlen > 6) return false;
        if (dlen > 1 && start[0] == '0') return false;
        ++parts;
        if (parts < 3) {
            if (*p != '.') return false;
            ++p;
        }
    }
    return *p == '\0';
}

static bool is_valid_sha256_hex(const char *s) {
    if (!s || strlen(s) != 64) return false;
    for (size_t i = 0; i < 64; ++i) {
        char c = s[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

static bool is_valid_utf8(const unsigned char *s, size_t len) {
    size_t i = 0;
    while (i < len) {
        unsigned char c = s[i];
        if (c <= 0x7F) {
            ++i;
        } else if (c >= 0xC2 && c <= 0xDF) {
            if (i + 1 >= len || (s[i + 1] & 0xC0) != 0x80) return false;
            i += 2;
        } else if (c >= 0xE0 && c <= 0xEF) {
            if (i + 2 >= len) return false;
            unsigned char c1 = s[i + 1], c2 = s[i + 2];
            if ((c1 & 0xC0) != 0x80 || (c2 & 0xC0) != 0x80) return false;
            if (c == 0xE0 && c1 < 0xA0) return false;
            if (c == 0xED && c1 >= 0xA0) return false;
            i += 3;
        } else if (c >= 0xF0 && c <= 0xF4) {
            if (i + 3 >= len) return false;
            unsigned char c1 = s[i + 1], c2 = s[i + 2], c3 = s[i + 3];
            if ((c1 & 0xC0) != 0x80 || (c2 & 0xC0) != 0x80 || (c3 & 0xC0) != 0x80) return false;
            if (c == 0xF0 && c1 < 0x90) return false;
            if (c == 0xF4 && c1 > 0x8F) return false;
            i += 4;
        } else {
            return false;
        }
    }
    return true;
}

/* Safe single path component for FAT32 SD card directory & `.elf` filename.
 * Rejects "..", leading/trailing '.' or whitespace, '/', '\', FAT32 reserved chars, and control chars. */
static bool is_valid_app_name(const char *s) {
    if (!s) return false;
    size_t len = strlen(s);
    if (len == 0 || len > kMaxAppNameBytes) return false;
    if (s[0] == ' ' || s[0] == '\t' || s[0] == '\r' || s[0] == '\n') return false;
    if (s[len - 1] == ' ' || s[len - 1] == '\t' || s[len - 1] == '\r' || s[len - 1] == '\n') return false;
    if (s[0] == '.' || s[len - 1] == '.') return false;
    if (strstr(s, "..") != nullptr) return false;
    for (size_t i = 0; i < len; ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (c < 0x20 || c == 0x7F) return false;
        switch (c) {
            case '/': case '\\': case ':': case '*': case '?':
            case '"': case '<': case '>': case '|':
                return false;
            default:
                break;
        }
    }
    return is_valid_utf8(reinterpret_cast<const unsigned char *>(s), len);
}

static int hex_nibble(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
    if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
    return -1;
}

static bool percent_decode_utf8(const char *in, char *out, size_t out_cap) {
    if (!in || !out || out_cap == 0) return false;
    size_t oi = 0;
    for (size_t i = 0; in[i] != '\0'; ++i) {
        if (oi + 1 >= out_cap) return false;
        if (in[i] == '%') {
            int hi = hex_nibble(in[i + 1]);
            int lo = (hi >= 0) ? hex_nibble(in[i + 2]) : -1;
            if (hi < 0 || lo < 0) return false;
            unsigned char b = static_cast<unsigned char>((hi << 4) | lo);
            if (b == 0) return false;
            out[oi++] = static_cast<char>(b);
            i += 2;
        } else {
            out[oi++] = in[i];
        }
    }
    out[oi] = '\0';
    return is_valid_utf8(reinterpret_cast<const unsigned char *>(out), oi);
}

static uint16_t read_le16(const uint8_t *p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

static uint32_t read_le32(const uint8_t *p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

/* Validate ELF32 little-endian ET_DYN (3) EM_RISCV (243) header, version, ehsize,
 * and overflow-safe program/section header table bounds against `total_file_size`. */
static bool is_valid_metalio_elf_header(const uint8_t *hdr,
                                        size_t hdr_len,
                                        size_t total_file_size) {
    if (!hdr || hdr_len < 52U || total_file_size < 52U ||
        total_file_size > PDSH_METALIO_MAX_ELF_BYTES) {
        return false;
    }
    if (hdr[0] != 0x7F || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return false;
    if (hdr[4] != 1) return false; /* ELFCLASS32 */
    if (hdr[5] != 1) return false; /* ELFDATA2LSB */
    if (hdr[6] != 1) return false; /* EI_VERSION == EV_CURRENT */

    uint16_t e_type      = read_le16(hdr + 16);
    uint16_t e_machine   = read_le16(hdr + 18);
    uint32_t e_version   = read_le32(hdr + 20);
    uint32_t e_phoff     = read_le32(hdr + 28);
    uint32_t e_shoff     = read_le32(hdr + 32);
    uint16_t e_ehsize    = read_le16(hdr + 40);
    uint16_t e_phentsize = read_le16(hdr + 42);
    uint16_t e_phnum     = read_le16(hdr + 44);
    uint16_t e_shentsize = read_le16(hdr + 46);
    uint16_t e_shnum     = read_le16(hdr + 48);
    uint16_t e_shstrndx  = read_le16(hdr + 50);

    if (e_type != 3U || e_machine != 243U || e_version != 1U || e_ehsize != 52U) {
        return false;
    }

    uint64_t file_sz = static_cast<uint64_t>(total_file_size);
    if (e_phnum > 0U) {
        if (e_phentsize != 32U || e_phoff < 52U) return false;
        uint64_t ph_end = static_cast<uint64_t>(e_phoff) +
                          static_cast<uint64_t>(e_phentsize) * static_cast<uint64_t>(e_phnum);
        if (ph_end > file_sz) return false;
    } else if (static_cast<uint64_t>(e_phoff) > file_sz) {
        return false;
    }

    if (e_shnum > 0U) {
        if (e_shentsize != 40U || e_shoff < 52U) return false;
        uint64_t sh_end = static_cast<uint64_t>(e_shoff) +
                          static_cast<uint64_t>(e_shentsize) * static_cast<uint64_t>(e_shnum);
        if (sh_end > file_sz) return false;
        if (e_shstrndx != 0U && e_shstrndx != 0xFFFFU && e_shstrndx >= e_shnum) return false;
    } else if (static_cast<uint64_t>(e_shoff) > file_sz) {
        return false;
    }

    return true;
}

/* Validate optional 2752-char base64 XZIC v1 128x128 1-bit icon (heap decode, zero large stack). */
static bool is_valid_icon_base64(const char *b64) {
    if (!b64 || strlen(b64) != kXzicBase64Len) return false;
    ScopedHeapBuf raw_buf(malloc(kXzicBytes + 4));
    if (!raw_buf) return false;

    size_t out_len = 0;
    int ret = mbedtls_base64_decode(raw_buf.as_u8(),
                                    kXzicBytes + 4,
                                    &out_len,
                                    reinterpret_cast<const unsigned char *>(b64),
                                    kXzicBase64Len);
    if (ret != 0 || out_len != kXzicBytes) return false;

    const uint8_t *raw = raw_buf.as_u8();
    if (memcmp(raw, "XZIC", 4) != 0) return false;
    if (read_le16(raw + 4) != 1) return false;     /* version 1 */
    if (read_le16(raw + 6) != 128) return false;   /* width */
    if (read_le16(raw + 8) != 128) return false;   /* height */
    if (read_le16(raw + 10) != 1) return false;    /* bpp */
    if (read_le32(raw + 12) != 2048) return false; /* bitmap payload bytes */
    return true;
}

static void set_tool_err(char *code_buf, size_t code_cap,
                         char *msg_buf, size_t msg_cap,
                         const char *code, const char *msg) {
    if (code_buf && code_cap > 0) {
        snprintf(code_buf, code_cap, "%s", code ? code : "error");
    }
    if (msg_buf && msg_cap > 0) {
        snprintf(msg_buf, msg_cap, "%s", msg ? msg : "");
    }
}

/* ---------------- SD card storage & atomic filesystem helpers ---------------- */

static bool probe_sd_storage(uint64_t *total_bytes, uint64_t *free_bytes) {
    *total_bytes = 0;
    *free_bytes = 0;
    char sd_mount[64] = {0};
    if (!snapshot_sd_mount(sd_mount, sizeof(sd_mount))) {
        return false;
    }
    uint64_t total = 0, free_b = 0;
    esp_err_t err = esp_vfs_fat_info(sd_mount, &total, &free_b);
    if (err != ESP_OK) {
        return false;
    }
    *total_bytes = total;
    *free_bytes = free_b;
    return total > 0;
}

static bool ensure_dir_recursive(const char *path) {
    char tmp[kPathBufLen];
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(tmp)) return false;
    memcpy(tmp, path, len + 1);

    for (size_t i = 1; i < len; ++i) {
        if (tmp[i] == '/') {
            tmp[i] = '\0';
            if (mkdir(tmp, 0755) != 0 && errno != EEXIST) {
                struct stat st;
                if (stat(tmp, &st) != 0 || !S_ISDIR(st.st_mode)) {
                    return false;
                }
            }
            tmp[i] = '/';
        }
    }
    if (mkdir(tmp, 0755) != 0 && errno != EEXIST) {
        struct stat st;
        if (stat(tmp, &st) != 0 || !S_ISDIR(st.st_mode)) {
            return false;
        }
    }
    return true;
}

static bool write_file_atomic(const char *tmp_path,
                              const char *final_path,
                              const void *data,
                              size_t len) {
    int fd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) return false;
    ScopedTempFd file_guard(fd, tmp_path);

    const uint8_t *p = static_cast<const uint8_t *>(data);
    size_t remaining = len;
    while (remaining > 0) {
        ssize_t n = write(file_guard.fd(), p, remaining);
        if (n < 0 && errno == EINTR) {
            continue;
        }
        if (n <= 0) {
            return false;
        }
        p += static_cast<size_t>(n);
        remaining -= static_cast<size_t>(n);
    }
    if (!file_guard.sync_and_close()) {
        return false;
    }

    /* FATFS rename may fail if target exists; remove old target before renaming. */
    unlink(final_path);
    if (rename(tmp_path, final_path) != 0) {
        return false;
    }
    file_guard.disown_temp();
    return true;
}

static bool write_stock_manifest_atomic(const char *app_dir,
                                        const char *app_id,
                                        const char *name,
                                        const char *name_en,
                                        const char *version,
                                        const char *description,
                                        const char *sha256_hex,
                                        size_t elf_bytes,
                                        const char *icon_b64) {
    char manifest_id[33] = {0};
    memcpy(manifest_id, sha256_hex, 32);

    const char *eff_name_en = (name_en && name_en[0] != '\0') ? name_en : name;
    const char *eff_desc    = description ? description : "";

    ScopedCJson m(cJSON_CreateObject());
    if (!m) return false;

    cJSON_AddStringToObject(m.get(), "id", manifest_id);
    cJSON_AddStringToObject(m.get(), "appId", app_id);
    cJSON_AddStringToObject(m.get(), "installedName", name);
    cJSON_AddStringToObject(m.get(), "name", name);
    cJSON_AddStringToObject(m.get(), "nameEn", eff_name_en);
    cJSON_AddStringToObject(m.get(), "description", eff_desc);
    cJSON_AddStringToObject(m.get(), "descriptionEn", eff_desc);
    cJSON_AddStringToObject(m.get(), "summary", eff_desc);
    cJSON_AddStringToObject(m.get(), "summaryEn", eff_desc);
    cJSON_AddStringToObject(m.get(), "category", "工具");
    cJSON_AddStringToObject(m.get(), "categoryEn", "Tools");
    cJSON_AddStringToObject(m.get(), "languages", "zh,en");
    cJSON_AddStringToObject(m.get(), "provider", "Phone DSH");
    cJSON_AddStringToObject(m.get(), "version", version);
    cJSON_AddStringToObject(m.get(), "sha256", sha256_hex);
    cJSON_AddStringToObject(m.get(), "target", "esp32s31");
    cJSON_AddNumberToObject(m.get(), "abiVersion", 1);
    cJSON_AddNumberToObject(m.get(), "size", static_cast<double>(elf_bytes));
    if (icon_b64 && icon_b64[0] != '\0') {
        cJSON_AddStringToObject(m.get(), "icon", icon_b64);
    }

    ScopedHeapBuf json_text(cJSON_PrintUnformatted(m.get()));
    m.reset();
    if (!json_text) return false;

    ScopedHeapBuf path_mem(malloc(sizeof(ManifestPathBuf)));
    if (!path_mem) return false;
    ManifestPathBuf *paths = static_cast<ManifestPathBuf *>(path_mem.get());

    int n1 = snprintf(paths->tmp_path, sizeof(paths->tmp_path), "%s/.tmp.manifest.json", app_dir);
    int n2 = snprintf(paths->final_path, sizeof(paths->final_path), "%s/manifest.json", app_dir);
    if (n1 <= 0 || static_cast<size_t>(n1) >= sizeof(paths->tmp_path) ||
        n2 <= 0 || static_cast<size_t>(n2) >= sizeof(paths->final_path)) {
        return false;
    }

    return write_file_atomic(paths->tmp_path,
                             paths->final_path,
                             json_text.as_char(),
                             strlen(json_text.as_char()));
}

static bool remove_dir_recursive(const char *path, int *deleted_count, int depth) {
    if (depth > kMaxRemoveDepth) {
        return false;
    }
    ScopedDir dir(opendir(path));
    if (!dir) return false;

    ScopedHeapBuf child_buf(malloc(kPathBufLen));
    if (!child_buf) return false;
    char *child = child_buf.as_char();

    bool ok = true;
    struct dirent *ent = nullptr;
    while ((ent = readdir(dir.get())) != nullptr) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        int n = snprintf(child, kPathBufLen, "%s/%s", path, ent->d_name);
        if (n <= 0 || static_cast<size_t>(n) >= kPathBufLen) {
            ok = false;
            continue;
        }
        struct stat st;
        if (stat(child, &st) != 0) {
            ok = false;
            continue;
        }
        if (S_ISDIR(st.st_mode)) {
            if (!remove_dir_recursive(child, deleted_count, depth + 1)) ok = false;
        } else {
            if (unlink(child) == 0) {
                (*deleted_count)++;
            } else {
                ok = false;
            }
        }
    }

    /* Close DIR* before rmdir(): ESP-IDF FATFS rejects rmdir() on an open directory handle. */
    dir.close();

    if (rmdir(path) == 0) {
        (*deleted_count)++;
    } else {
        ok = false;
    }
    return ok;
}

static void read_manifest_summary(const char *manifest_path,
                                  char *app_id_out, size_t app_id_cap,
                                  char *ver_out, size_t ver_cap) {
    app_id_out[0] = '\0';
    ver_out[0] = '\0';

    struct stat mst;
    if (stat(manifest_path, &mst) != 0 || !S_ISREG(mst.st_mode) ||
        mst.st_size <= 0 || mst.st_size > 16384) {
        return;
    }

    ScopedFile fp(fopen(manifest_path, "rb"));
    if (!fp) return;

    size_t sz = static_cast<size_t>(mst.st_size);
    ScopedHeapBuf buf(malloc(sz + 1));
    if (!buf) return;
    size_t nr = fread(buf.as_char(), 1, sz, fp.get());
    buf.as_char()[nr] = '\0';

    ScopedCJson m(cJSON_Parse(buf.as_char()));
    if (!m || !cJSON_IsObject(m.get())) return;

    const cJSON *aid = cJSON_GetObjectItemCaseSensitive(m.get(), "appId");
    if (cJSON_IsString(aid) && aid->valuestring) {
        snprintf(app_id_out, app_id_cap, "%s", aid->valuestring);
    }
    const cJSON *ver = cJSON_GetObjectItemCaseSensitive(m.get(), "version");
    if (cJSON_IsString(ver) && ver->valuestring) {
        snprintf(ver_out, ver_cap, "%s", ver->valuestring);
    }
}

/* ---------------- Registered MCP Tool Handlers ---------------- */

static esp_err_t tool_metalio_storage(const cJSON *args,
                                      void *user_ctx,
                                      cJSON **out_result,
                                      char *err_code, size_t err_code_cap,
                                      char *err_msg, size_t err_msg_cap) {
    (void)user_ctx;
    if (args && args->child != nullptr) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "unexpected arguments");
        return ESP_ERR_INVALID_ARG;
    }
    uint64_t total_b = 0, free_b = 0;
    bool mounted = probe_sd_storage(&total_b, &free_b);

    ScopedCJson st(cJSON_CreateObject());
    if (!st) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "out of memory");
        return ESP_ERR_NO_MEM;
    }
    cJSON_AddBoolToObject(st.get(), "mounted", mounted);
    cJSON_AddNumberToObject(st.get(), "totalBytes", static_cast<double>(total_b));
    cJSON_AddNumberToObject(st.get(), "freeBytes", static_cast<double>(free_b));
    *out_result = st.release();
    return ESP_OK;
}

static esp_err_t tool_metalio_list_apps(const cJSON *args,
                                        void *user_ctx,
                                        cJSON **out_result,
                                        char *err_code, size_t err_code_cap,
                                        char *err_msg, size_t err_msg_cap) {
    (void)user_ctx;
    if (args && args->child != nullptr) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "unexpected arguments");
        return ESP_ERR_INVALID_ARG;
    }

    char apps_root[192] = {0};
    if (!snapshot_apps_root(apps_root, sizeof(apps_root))) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "server busy");
        return ESP_ERR_TIMEOUT;
    }

    ScopedCJson out(cJSON_CreateObject());
    ScopedCJson apps(cJSON_CreateArray());
    if (!out || !apps) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "out of memory");
        return ESP_ERR_NO_MEM;
    }

    ScopedHeapBuf paths_mem(malloc(sizeof(ListEntryPathBuf)));
    if (!paths_mem) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "out of memory");
        return ESP_ERR_NO_MEM;
    }
    ListEntryPathBuf *paths = static_cast<ListEntryPathBuf *>(paths_mem.get());

    ScopedDir dir(opendir(apps_root));
    if (dir) {
        struct dirent *ent = nullptr;
        while ((ent = readdir(dir.get())) != nullptr) {
            if (ent->d_name[0] == '.') continue;
            int n = snprintf(paths->app_dir, sizeof(paths->app_dir),
                             "%s/%s", apps_root, ent->d_name);
            if (n <= 0 || static_cast<size_t>(n) >= sizeof(paths->app_dir)) continue;

            struct stat st;
            if (stat(paths->app_dir, &st) != 0 || !S_ISDIR(st.st_mode)) continue;

            uint64_t elf_size = 0;
            if (snprintf(paths->elf_path, sizeof(paths->elf_path),
                         "%s/%s.elf", paths->app_dir, ent->d_name) < static_cast<int>(sizeof(paths->elf_path))) {
                struct stat est;
                if (stat(paths->elf_path, &est) == 0 && S_ISREG(est.st_mode)) {
                    elf_size = static_cast<uint64_t>(est.st_size);
                }
            }

            char app_id[64] = {0};
            char version[32] = {0};
            if (snprintf(paths->manifest_path, sizeof(paths->manifest_path),
                         "%s/manifest.json", paths->app_dir) < static_cast<int>(sizeof(paths->manifest_path))) {
                read_manifest_summary(paths->manifest_path,
                                      app_id, sizeof(app_id),
                                      version, sizeof(version));
            }

            ScopedCJson entry(cJSON_CreateObject());
            if (!entry) continue;
            cJSON_AddStringToObject(entry.get(), "name", ent->d_name);
            cJSON_AddBoolToObject(entry.get(), "dir", true);
            cJSON_AddNumberToObject(entry.get(), "size", static_cast<double>(elf_size));
            if (app_id[0] != '\0') cJSON_AddStringToObject(entry.get(), "appId", app_id);
            if (version[0] != '\0') cJSON_AddStringToObject(entry.get(), "version", version);
            cJSON_AddItemToArray(apps.get(), entry.release());
        }
    }

    cJSON_AddItemToObject(out.get(), "apps", apps.release());
    *out_result = out.release();
    return ESP_OK;
}

static esp_err_t tool_metalio_install_app(const cJSON *args,
                                          void *user_ctx,
                                          cJSON **out_result,
                                          char *err_code, size_t err_code_cap,
                                          char *err_msg, size_t err_msg_cap) {
    (void)user_ctx;

    const cJSON *j_app_id  = cJSON_GetObjectItemCaseSensitive(args, "appId");
    const cJSON *j_name    = cJSON_GetObjectItemCaseSensitive(args, "name");
    const cJSON *j_name_en = cJSON_GetObjectItemCaseSensitive(args, "nameEn");
    const cJSON *j_ver     = cJSON_GetObjectItemCaseSensitive(args, "version");
    const cJSON *j_desc    = cJSON_GetObjectItemCaseSensitive(args, "description");
    const cJSON *j_sha     = cJSON_GetObjectItemCaseSensitive(args, "sha256");
    const cJSON *j_b64     = cJSON_GetObjectItemCaseSensitive(args, "elfBase64");
    const cJSON *j_icon    = cJSON_GetObjectItemCaseSensitive(args, "iconBase64");

    if (!cJSON_IsString(j_app_id) || !is_valid_app_id(j_app_id->valuestring)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid appId");
        return ESP_ERR_INVALID_ARG;
    }
    if (!cJSON_IsString(j_name) || !is_valid_app_name(j_name->valuestring)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid app name");
        return ESP_ERR_INVALID_ARG;
    }
    if (!cJSON_IsString(j_ver) || !is_valid_version(j_ver->valuestring)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid version");
        return ESP_ERR_INVALID_ARG;
    }
    if (!cJSON_IsString(j_sha) || !is_valid_sha256_hex(j_sha->valuestring)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid sha256");
        return ESP_ERR_INVALID_ARG;
    }
    if (!cJSON_IsString(j_b64) || !j_b64->valuestring[0]) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "missing elfBase64");
        return ESP_ERR_INVALID_ARG;
    }
    const char *name_en = j_name->valuestring;
    if (j_name_en && !cJSON_IsNull(j_name_en)) {
        if (!cJSON_IsString(j_name_en)) {
            set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid nameEn");
            return ESP_ERR_INVALID_ARG;
        }
        size_t len = strlen(j_name_en->valuestring);
        if (len > kMaxAppNameEnBytes ||
            !is_valid_utf8(reinterpret_cast<const unsigned char *>(j_name_en->valuestring), len)) {
            set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid nameEn");
            return ESP_ERR_INVALID_ARG;
        }
        if (len > 0) {
            name_en = j_name_en->valuestring;
        }
    }

    const char *desc = "";
    if (j_desc && !cJSON_IsNull(j_desc)) {
        if (!cJSON_IsString(j_desc)) {
            set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid description");
            return ESP_ERR_INVALID_ARG;
        }
        size_t len = strlen(j_desc->valuestring);
        if (len > kMaxDescBytes ||
            !is_valid_utf8(reinterpret_cast<const unsigned char *>(j_desc->valuestring), len)) {
            set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid description");
            return ESP_ERR_INVALID_ARG;
        }
        desc = j_desc->valuestring;
    }

    const char *icon_b64 = nullptr;
    if (j_icon && !cJSON_IsNull(j_icon)) {
        if (!cJSON_IsString(j_icon) || !is_valid_icon_base64(j_icon->valuestring)) {
            set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid iconBase64");
            return ESP_ERR_INVALID_ARG;
        }
        icon_b64 = j_icon->valuestring;
    }

    uint64_t total_b = 0, free_b = 0;
    if (!probe_sd_storage(&total_b, &free_b)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "storage_unmounted", "SD card not mounted");
        return ESP_ERR_INVALID_STATE;
    }

    /* Exact 4 MiB (4,194,304 B) base64 encodes to 5,592,408 chars -> (len/4)*3 = 4,194,306 B.
     * Allow +8 B slack for padding before exact post-decode length validation. */
    size_t b64_len = strlen(j_b64->valuestring);
    size_t max_dec = (b64_len / 4U) * 3U + 4U;
    if (max_dec > PDSH_METALIO_MAX_ELF_BYTES + 8U) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "app_too_large", "ELF exceeds 4 MiB limit");
        return ESP_ERR_INVALID_SIZE;
    }

    char apps_root[192] = {0};
    if (!snapshot_apps_root(apps_root, sizeof(apps_root))) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "server busy");
        return ESP_ERR_TIMEOUT;
    }

    ScopedMutex install_lock(g_metalio.install_mutex, 0);
    if (!install_lock.locked()) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "app_install_busy", "another app install is in progress");
        return ESP_ERR_INVALID_STATE;
    }

    ScopedHeapBuf elf_buf(pdsh_open_device_alloc_buffer(max_dec));
    if (!elf_buf) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "storage_error", "out of memory decoding ELF");
        return ESP_ERR_NO_MEM;
    }

    size_t elf_len = 0;
    int ret = mbedtls_base64_decode(elf_buf.as_u8(),
                                    max_dec,
                                    &elf_len,
                                    reinterpret_cast<const unsigned char *>(j_b64->valuestring),
                                    b64_len);
    if (ret != 0 || elf_len == 0) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "bad_request", "invalid elfBase64 encoding");
        return ESP_ERR_INVALID_ARG;
    }
    if (elf_len > PDSH_METALIO_MAX_ELF_BYTES) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "app_too_large", "ELF exceeds 4 MiB limit");
        return ESP_ERR_INVALID_SIZE;
    }

    if (!is_valid_metalio_elf_header(elf_buf.as_u8(), elf_len, elf_len)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "invalid_elf", "expected ELF32 LE ET_DYN EM_RISCV(243)");
        return ESP_ERR_INVALID_ARG;
    }

    uint8_t digest[32] = {0};
    if (!pdsh_sha256_once(elf_buf.as_u8(), elf_len, digest)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "storage_error", "SHA-256 computation failed");
        return ESP_FAIL;
    }
    char actual_hex[65] = {0};
    sha256_to_hex(digest, actual_hex);
    if (strcmp(actual_hex, j_sha->valuestring) != 0) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "checksum_mismatch", "ELF SHA-256 mismatch");
        return ESP_ERR_INVALID_CRC;
    }

    ScopedHeapBuf path_mem(malloc(sizeof(InstallPathBuf)));
    if (!path_mem) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "storage_error", "out of memory");
        return ESP_ERR_NO_MEM;
    }
    InstallPathBuf *paths = static_cast<InstallPathBuf *>(path_mem.get());

    int n_dir = snprintf(paths->app_dir, sizeof(paths->app_dir),
                         "%s/%s", apps_root, j_name->valuestring);
    int n_tmp = snprintf(paths->tmp_elf, sizeof(paths->tmp_elf),
                         "%s/.tmp.elf", paths->app_dir);
    int n_fin = snprintf(paths->final_elf, sizeof(paths->final_elf),
                         "%s/%s.elf", paths->app_dir, j_name->valuestring);

    bool ok = (n_dir > 0 && static_cast<size_t>(n_dir) < sizeof(paths->app_dir) &&
               n_tmp > 0 && static_cast<size_t>(n_tmp) < sizeof(paths->tmp_elf) &&
               n_fin > 0 && static_cast<size_t>(n_fin) < sizeof(paths->final_elf)) &&
              ensure_dir_recursive(paths->app_dir) &&
              write_file_atomic(paths->tmp_elf, paths->final_elf, elf_buf.as_u8(), elf_len);
    elf_buf.reset();

    if (ok) {
        ok = write_stock_manifest_atomic(paths->app_dir,
                                         j_app_id->valuestring,
                                         j_name->valuestring,
                                         name_en,
                                         j_ver->valuestring,
                                         desc,
                                         actual_hex,
                                         elf_len,
                                         icon_b64);
    } else if (n_dir > 0 && static_cast<size_t>(n_dir) < sizeof(paths->app_dir)) {
        /* Best-effort prune empty newly-created directory without affecting an existing app. */
        (void)rmdir(paths->app_dir);
    }

    install_lock.unlock();

    if (!ok) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "storage_error", "failed writing ELF or manifest to SD card");
        return ESP_FAIL;
    }

    notify_apps_changed();

    ScopedCJson res(cJSON_CreateObject());
    if (!res) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "out of memory");
        return ESP_ERR_NO_MEM;
    }
    cJSON_AddBoolToObject(res.get(), "ok", true);
    cJSON_AddStringToObject(res.get(), "appId", j_app_id->valuestring);
    cJSON_AddStringToObject(res.get(), "name", j_name->valuestring);
    cJSON_AddNumberToObject(res.get(), "bytes", static_cast<double>(elf_len));
    cJSON_AddStringToObject(res.get(), "sha256", actual_hex);
    *out_result = res.release();
    return ESP_OK;
}

static esp_err_t tool_metalio_remove_app(const cJSON *args,
                                         void *user_ctx,
                                         cJSON **out_result,
                                         char *err_code, size_t err_code_cap,
                                         char *err_msg, size_t err_msg_cap) {
    (void)user_ctx;

    const cJSON *j_name = cJSON_GetObjectItemCaseSensitive(args, "name");
    if (!cJSON_IsString(j_name) || !is_valid_app_name(j_name->valuestring)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "invalid app name");
        return ESP_ERR_INVALID_ARG;
    }

    char apps_root[192] = {0};
    if (!snapshot_apps_root(apps_root, sizeof(apps_root))) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "server busy");
        return ESP_ERR_TIMEOUT;
    }

    char app_dir[kPathBufLen];
    int n = snprintf(app_dir, sizeof(app_dir), "%s/%s", apps_root, j_name->valuestring);
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(app_dir)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "bad_request", "path too long");
        return ESP_ERR_INVALID_SIZE;
    }

    uint64_t total_b = 0, free_b = 0;
    if (!probe_sd_storage(&total_b, &free_b)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "storage_unmounted", "SD card not mounted");
        return ESP_ERR_INVALID_STATE;
    }

    ScopedMutex install_lock(g_metalio.install_mutex, 0);
    if (!install_lock.locked()) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "app_install_busy", "another app operation is in progress");
        return ESP_ERR_INVALID_STATE;
    }

    struct stat st;
    if (stat(app_dir, &st) != 0 || !S_ISDIR(st.st_mode)) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "app_not_found", "app directory not found");
        return ESP_ERR_NOT_FOUND;
    }

    int deleted = 0;
    bool ok = remove_dir_recursive(app_dir, &deleted, 0);
    install_lock.unlock();

    if (!ok) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap,
                     "storage_error", "failed removing app directory");
        return ESP_FAIL;
    }

    notify_apps_changed();

    ScopedCJson res(cJSON_CreateObject());
    if (!res) {
        set_tool_err(err_code, err_code_cap, err_msg, err_msg_cap, "internal_error", "out of memory");
        return ESP_ERR_NO_MEM;
    }
    cJSON_AddBoolToObject(res.get(), "ok", true);
    cJSON_AddStringToObject(res.get(), "name", j_name->valuestring);
    cJSON_AddNumberToObject(res.get(), "deleted", deleted);
    *out_result = res.release();
    return ESP_OK;
}

/* ---------------- Authenticated Binary Upload Route (`POST /metalio/apps/upload`) ---------------- */

static bool has_header(httpd_req_t *req, const char *name) {
    char probe[2] = {0};
    esp_err_t err = httpd_req_get_hdr_value_str(req, name, probe, sizeof(probe));
    return err != ESP_ERR_NOT_FOUND && err != ESP_ERR_INVALID_ARG && err != ESP_ERR_HTTPD_INVALID_REQ;
}

/* Send structured JSON error and return ESP_FAIL so esp_http_server immediately
 * closes the socket without draining unread megabytes in httpd_req_delete(). */
static esp_err_t send_error_and_close(httpd_req_t *req,
                                      const char *http_status,
                                      const char *code,
                                      const char *message) {
    (void)pdsh_open_device_send_error_json(req, http_status, code, message);
    return ESP_FAIL;
}

static esp_err_t apps_upload_post_handler(httpd_req_t *req, void *user_ctx) {
    (void)user_ctx;
    /* Security middleware (TLS 1.2+, Origin absent, Host == H[:port], constant-time Bearer)
     * has ALREADY been verified by `pdsh_open_device` before invoking this route handler. */

    if (has_header(req, "Transfer-Encoding")) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "Transfer-Encoding not supported");
    }

    /* Validate Content-Type == application/octet-stream. */
    char ctype[64] = {0};
    bool has_ctype = false;
    if (pdsh_open_device_read_header_str(req, "Content-Type", ctype, sizeof(ctype), &has_ctype) != ESP_OK ||
        !has_ctype || strcasecmp(ctype, "application/octet-stream") != 0) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "Content-Type must be application/octet-stream");
    }

    /* Validate Content-Length: 1..4 MiB. */
    if (req->content_len == 0) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "Content-Length must be > 0");
    }
    if (req->content_len > PDSH_METALIO_MAX_ELF_BYTES) {
        return send_error_and_close(req, "413 Content Too Large", "app_too_large",
                                    "ELF binary exceeds 4 MiB limit");
    }

    /* Allocate work buffers on heap to keep httpd task stack footprint tiny. */
    ScopedHeapBuf work_mem(calloc(1, sizeof(UploadWorkBuf)));
    if (!work_mem) {
        return send_error_and_close(req, "500 Internal Server Error", "storage_error",
                                    "out of memory");
    }
    UploadWorkBuf *w = static_cast<UploadWorkBuf *>(work_mem.get());

    bool has_sha = false, has_id = false, has_name = false, has_ver = false;
    if (pdsh_open_device_read_header_str(req, "X-PDSH-SHA256", w->expected_sha,
                                         sizeof(w->expected_sha), &has_sha) != ESP_OK ||
        !has_sha || !is_valid_sha256_hex(w->expected_sha)) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "invalid or missing X-PDSH-SHA256");
    }
    if (pdsh_open_device_read_header_str(req, "X-PDSH-App-Id", w->app_id,
                                         sizeof(w->app_id), &has_id) != ESP_OK ||
        !has_id || !is_valid_app_id(w->app_id)) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "invalid or missing X-PDSH-App-Id");
    }
    if (pdsh_open_device_read_header_str(req, "X-PDSH-App-Name", w->raw_name,
                                         sizeof(w->raw_name), &has_name) != ESP_OK ||
        !has_name || !percent_decode_utf8(w->raw_name, w->app_name, sizeof(w->app_name)) ||
        !is_valid_app_name(w->app_name)) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "invalid or missing X-PDSH-App-Name");
    }
    if (pdsh_open_device_read_header_str(req, "X-PDSH-App-Version", w->app_version,
                                         sizeof(w->app_version), &has_ver) != ESP_OK ||
        !has_ver || !is_valid_version(w->app_version)) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "invalid or missing X-PDSH-App-Version");
    }

    bool has_name_en = false;
    if (pdsh_open_device_read_header_str(req, "X-PDSH-App-Name-En", w->raw_name_en,
                                         sizeof(w->raw_name_en), &has_name_en) != ESP_OK) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "X-PDSH-App-Name-En too long");
    }
    if (has_name_en) {
        if (!percent_decode_utf8(w->raw_name_en, w->app_name_en, sizeof(w->app_name_en))) {
            return send_error_and_close(req, "400 Bad Request", "bad_request",
                                        "invalid X-PDSH-App-Name-En");
        }
    } else {
        snprintf(w->app_name_en, sizeof(w->app_name_en), "%s", w->app_name);
    }

    bool has_desc = false;
    if (pdsh_open_device_read_header_str(req, "X-PDSH-App-Desc", w->raw_desc,
                                         sizeof(w->raw_desc), &has_desc) != ESP_OK) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "X-PDSH-App-Desc too long");
    }
    if (has_desc && !percent_decode_utf8(w->raw_desc, w->app_desc, sizeof(w->app_desc))) {
        return send_error_and_close(req, "400 Bad Request", "bad_request",
                                    "invalid X-PDSH-App-Desc");
    }

    ScopedHeapBuf icon_b64;
    size_t icon_hdr_len = httpd_req_get_hdr_value_len(req, "X-PDSH-Icon-Base64");
    if (icon_hdr_len > 0) {
        if (icon_hdr_len != kXzicBase64Len) {
            return send_error_and_close(req, "400 Bad Request", "bad_request",
                                        "X-PDSH-Icon-Base64 must be 2752 chars");
        }
        icon_b64.reset(malloc(kXzicBase64Len + 1));
        if (!icon_b64) {
            return send_error_and_close(req, "500 Internal Server Error", "storage_error",
                                        "out of memory");
        }
        if (httpd_req_get_hdr_value_str(req, "X-PDSH-Icon-Base64",
                                        icon_b64.as_char(), kXzicBase64Len + 1) != ESP_OK ||
            !is_valid_icon_base64(icon_b64.as_char())) {
            return send_error_and_close(req, "400 Bad Request", "bad_request",
                                        "invalid X-PDSH-Icon-Base64");
        }
    }

    /* Check SD card mounted. */
    uint64_t total_b = 0, free_b = 0;
    if (!probe_sd_storage(&total_b, &free_b)) {
        return send_error_and_close(req, "503 Service Unavailable", "storage_unmounted",
                                    "microSD card not mounted");
    }

    char apps_root[192] = {0};
    if (!snapshot_apps_root(apps_root, sizeof(apps_root))) {
        return send_error_and_close(req, "503 Service Unavailable", "storage_error",
                                    "server busy");
    }

    /* Single-concurrency install lock (`409 app_install_busy`). */
    ScopedMutex install_lock(g_metalio.install_mutex, 0);
    if (!install_lock.locked()) {
        return send_error_and_close(req, "409 Conflict", "app_install_busy",
                                    "another app install is in progress");
    }

    int n_dir = snprintf(w->app_dir, sizeof(w->app_dir), "%s/%s", apps_root, w->app_name);
    int n_tmp = snprintf(w->tmp_elf, sizeof(w->tmp_elf), "%s/.tmp.elf", w->app_dir);
    int n_fin = snprintf(w->final_elf, sizeof(w->final_elf), "%s/%s.elf", w->app_dir, w->app_name);
    if (n_dir <= 0 || static_cast<size_t>(n_dir) >= sizeof(w->app_dir) ||
        n_tmp <= 0 || static_cast<size_t>(n_tmp) >= sizeof(w->tmp_elf) ||
        n_fin <= 0 || static_cast<size_t>(n_fin) >= sizeof(w->final_elf) ||
        !ensure_dir_recursive(w->app_dir)) {
        return send_error_and_close(req, "500 Internal Server Error", "storage_error",
                                    "failed creating app directory");
    }

    int fd = open(w->tmp_elf, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) {
        (void)rmdir(w->app_dir);
        return send_error_and_close(req, "500 Internal Server Error", "storage_error",
                                    "failed opening temporary ELF file");
    }
    ScopedTempFd file_guard(fd, w->tmp_elf);

    ScopedHeapBuf chunk(malloc(kStreamChunkBytes));
    if (!chunk) {
        file_guard.abort_cleanup();
        (void)rmdir(w->app_dir);
        install_lock.unlock();
        return send_error_and_close(req, "500 Internal Server Error", "storage_error",
                                    "out of memory");
    }

    PdshSha256Stream sha_stream;
    if (!sha_stream.start()) {
        file_guard.abort_cleanup();
        (void)rmdir(w->app_dir);
        install_lock.unlock();
        return send_error_and_close(req, "500 Internal Server Error", "storage_error",
                                    "SHA-256 init failed");
    }

    uint8_t elf_hdr[52] = {0};
    size_t hdr_collected = 0;
    bool hdr_checked = false;
    bool peer_disconnected = false;
    size_t remaining = req->content_len;
    size_t total_written = 0;

    const char *fail_status = nullptr;
    const char *fail_code = nullptr;
    const char *fail_msg = nullptr;

    while (remaining > 0) {
        size_t to_read = (remaining < kStreamChunkBytes) ? remaining : kStreamChunkBytes;
        int r = httpd_req_recv(req, chunk.as_char(), to_read);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) {
                fail_status = "408 Request Timeout";
                fail_code   = "bad_request";
                fail_msg    = "upload stream timed out";
            } else {
                peer_disconnected = (r == 0 || r == HTTPD_SOCK_ERR_FAIL);
                fail_status = "400 Bad Request";
                fail_code   = "bad_request";
                fail_msg    = "upload stream interrupted";
            }
            break;
        }

        size_t got = static_cast<size_t>(r);
        if (hdr_collected < sizeof(elf_hdr)) {
            size_t copy_n = sizeof(elf_hdr) - hdr_collected;
            if (copy_n > got) copy_n = got;
            memcpy(elf_hdr + hdr_collected, chunk.as_u8(), copy_n);
            hdr_collected += copy_n;
            if (hdr_collected == sizeof(elf_hdr)) {
                hdr_checked = true;
                if (!is_valid_metalio_elf_header(elf_hdr, sizeof(elf_hdr), req->content_len)) {
                    fail_status = "422 Unprocessable Entity";
                    fail_code   = "invalid_elf";
                    fail_msg    = "expected ELF32 LE ET_DYN EM_RISCV(243)";
                    break;
                }
            }
        }

        if (!sha_stream.update(chunk.as_u8(), got)) {
            fail_status = "500 Internal Server Error";
            fail_code   = "storage_error";
            fail_msg    = "SHA-256 update failed";
            break;
        }

        size_t off = 0;
        while (off < got) {
            ssize_t wr = write(file_guard.fd(), chunk.as_u8() + off, got - off);
            if (wr < 0 && errno == EINTR) {
                continue;
            }
            if (wr <= 0) {
                fail_status = "500 Internal Server Error";
                fail_code   = "storage_error";
                fail_msg    = "SD card write failed";
                break;
            }
            off += static_cast<size_t>(wr);
        }
        if (fail_status) break;

        total_written += got;
        remaining -= got;
    }

    uint8_t digest[32] = {0};
    bool sha_done = (!fail_status) && sha_stream.finish(digest);
    if (!sha_done) {
        sha_stream.abort();
        if (!fail_status) {
            fail_status = "500 Internal Server Error";
            fail_code   = "storage_error";
            fail_msg    = "SHA-256 finalize failed";
        }
    }
    chunk.reset();

    if (!fail_status && !hdr_checked) {
        fail_status = "422 Unprocessable Entity";
        fail_code   = "invalid_elf";
        fail_msg    = "ELF binary shorter than 52-byte header";
    }

    char actual_hex[65] = {0};
    sha256_to_hex(digest, actual_hex);

    if (!fail_status && strcmp(actual_hex, w->expected_sha) != 0) {
        fail_status = "422 Unprocessable Entity";
        fail_code   = "checksum_mismatch";
        fail_msg    = "SHA-256 checksum mismatch";
    }

    if (fail_status) {
        /* Always close fd, unlink .tmp.elf, and prune empty dir BEFORE releasing install_mutex. */
        file_guard.abort_cleanup();
        (void)rmdir(w->app_dir);
        install_lock.unlock();
        if (peer_disconnected) {
            return ESP_FAIL;
        }
        if (remaining > 0) {
            return send_error_and_close(req, fail_status, fail_code, fail_msg);
        }
        return pdsh_open_device_send_error_json(req, fail_status, fail_code, fail_msg);
    }

    bool committed = file_guard.sync_and_close();
    if (committed) {
        unlink(w->final_elf);
        committed = (rename(w->tmp_elf, w->final_elf) == 0);
        if (committed) {
            file_guard.disown_temp();
            committed = write_stock_manifest_atomic(w->app_dir,
                                                    w->app_id,
                                                    w->app_name,
                                                    w->app_name_en,
                                                    w->app_version,
                                                    w->app_desc,
                                                    actual_hex,
                                                    total_written,
                                                    icon_b64 ? icon_b64.as_char() : nullptr);
        }
    }
    if (!committed) {
        /* Cleanup tmp file BEFORE releasing install_mutex to avoid unlinking next upload's tmp. */
        file_guard.abort_cleanup();
        (void)rmdir(w->app_dir);
    }
    install_lock.unlock();

    if (!committed) {
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error", "storage_error",
                                                "failed committing ELF or manifest.json");
    }

    notify_apps_changed();

    ScopedCJson ok_obj(cJSON_CreateObject());
    if (!ok_obj) {
        return pdsh_open_device_send_json(req, "200 OK", "{\"ok\":true}");
    }
    cJSON_AddBoolToObject(ok_obj.get(), "ok", true);
    cJSON_AddStringToObject(ok_obj.get(), "appId", w->app_id);
    cJSON_AddStringToObject(ok_obj.get(), "name", w->app_name);
    cJSON_AddNumberToObject(ok_obj.get(), "bytes", static_cast<double>(total_written));
    cJSON_AddStringToObject(ok_obj.get(), "sha256", actual_hex);
    ScopedHeapBuf body(cJSON_PrintUnformatted(ok_obj.get()));
    return pdsh_open_device_send_json(req, "200 OK", body ? body.as_char() : "{\"ok\":true}");
}

/* ---------------- Direct LAN Pairing (`pdsh-lan-pair-v1`, open-device.md §2.3.1) ---------------- */

static bool is_lower_hex_exact(const char *s, size_t expected_len) {
    if (!s || strlen(s) != expected_len) {
        return false;
    }
    for (size_t i = 0; i < expected_len; ++i) {
        char c = s[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
            return false;
        }
    }
    return true;
}

static void random_lower_hex(char *out, size_t num_bytes) {
    static const char kHex[] = "0123456789abcdef";
    uint8_t raw[32] = {0};
    size_t n = (num_bytes <= sizeof(raw)) ? num_bytes : sizeof(raw);
    esp_fill_random(raw, n);
    for (size_t i = 0; i < n; ++i) {
        out[i * 2]     = kHex[(raw[i] >> 4) & 0x0F];
        out[i * 2 + 1] = kHex[raw[i] & 0x0F];
    }
    out[n * 2] = '\0';
    secure_zero(raw, sizeof(raw));
}

/* Sanitize `clientName` to 1..32 safe UTF-8 bytes without control characters; fallback "Phone". */
static void sanitize_client_name(const char *raw, char *out, size_t out_cap) {
    if (!out || out_cap < 6U) {
        if (out && out_cap > 0) out[0] = '\0';
        return;
    }
    size_t max_bytes = kMaxClientNameBytes;
    if (max_bytes >= out_cap) {
        max_bytes = out_cap - 1U;
    }

    size_t raw_len = raw ? strlen(raw) : 0;
    if (!raw || raw_len == 0 ||
        !is_valid_utf8(reinterpret_cast<const unsigned char *>(raw), raw_len)) {
        snprintf(out, out_cap, "Phone");
        return;
    }

    char filtered[kMaxClientNameBytes + 1] = {0};
    size_t oi = 0;
    size_t i = 0;
    while (i < raw_len) {
        unsigned char c = static_cast<unsigned char>(raw[i]);
        size_t cp_len = 1U;
        if (c <= 0x7FU) {
            cp_len = 1U;
        } else if (c >= 0xC2U && c <= 0xDFU) {
            cp_len = 2U;
        } else if (c >= 0xE0U && c <= 0xEFU) {
            cp_len = 3U;
        } else {
            cp_len = 4U;
        }
        if (i + cp_len > raw_len) {
            break;
        }
        if (cp_len == 1U && (c < 0x20U || c == 0x7FU)) {
            i += 1U;
            continue;
        }
        if (oi + cp_len > max_bytes) {
            break;
        }
        memcpy(filtered + oi, raw + i, cp_len);
        oi += cp_len;
        i += cp_len;
    }
    filtered[oi] = '\0';

    /* Trim leading and trailing ASCII spaces. */
    size_t start = 0;
    while (start < oi && filtered[start] == ' ') {
        ++start;
    }
    size_t end = oi;
    while (end > start && filtered[end - 1] == ' ') {
        --end;
    }
    size_t clean_len = end - start;
    if (clean_len == 0) {
        snprintf(out, out_cap, "Phone");
        return;
    }
    memcpy(out, filtered + start, clean_len);
    out[clean_len] = '\0';
}

/* Copy the request peer IP literal for the on-screen "clientName (sourceIP)" prompt. */
static void request_source_ip(httpd_req_t *req, char *out, size_t out_cap) {
    if (!out || out_cap == 0) {
        return;
    }
    out[0] = '\0';
    int fd = httpd_req_to_sockfd(req);
    if (fd < 0) {
        snprintf(out, out_cap, "unknown");
        return;
    }
    struct sockaddr_storage peer = {};
    socklen_t peer_len = sizeof(peer);
    if (getpeername(fd, reinterpret_cast<struct sockaddr *>(&peer), &peer_len) != 0) {
        snprintf(out, out_cap, "unknown");
        return;
    }
    if (peer.ss_family == AF_INET) {
        const auto *v4 = reinterpret_cast<const struct sockaddr_in *>(&peer);
        inet_ntop(AF_INET, &v4->sin_addr, out, static_cast<socklen_t>(out_cap));
    } else if (peer.ss_family == AF_INET6) {
        const auto *v6 = reinterpret_cast<const struct sockaddr_in6 *>(&peer);
        inet_ntop(AF_INET6, &v6->sin6_addr, out, static_cast<socklen_t>(out_cap));
    }
    if (out[0] == '\0') {
        snprintf(out, out_cap, "unknown");
    }
}

static bool has_json_content_type(httpd_req_t *req) {
    char ctype[96] = {0};
    bool present = false;
    if (pdsh_open_device_read_header_str(req, "Content-Type", ctype, sizeof(ctype), &present) != ESP_OK ||
        !present) {
        return false;
    }
    char *semi = strchr(ctype, ';');
    if (semi) {
        *semi = '\0';
    }
    size_t len = strlen(ctype);
    while (len > 0 && (ctype[len - 1] == ' ' || ctype[len - 1] == '\t')) {
        ctype[--len] = '\0';
    }
    const char *p = ctype;
    while (*p == ' ' || *p == '\t') {
        ++p;
    }
    return strcasecmp(p, "application/json") == 0;
}

/* Read and parse a small JSON object body (<= kMaxPairBodyBytes) for pairing routes.
 * On failure, sends an appropriate HTTP error and returns false (caller should return ESP_FAIL). */
static bool read_pair_json_body(httpd_req_t *req, ScopedCJson *out_obj) {
    if (has_header(req, "Transfer-Encoding")) {
        (void)pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                               "Transfer-Encoding not supported");
        return false;
    }
    if (!has_json_content_type(req)) {
        (void)pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                               "Content-Type must be application/json");
        return false;
    }
    if (req->content_len == 0) {
        (void)pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                               "empty request body");
        return false;
    }
    if (req->content_len > kMaxPairBodyBytes) {
        (void)pdsh_open_device_send_error_json(req, "413 Content Too Large", "payload_too_large",
                                               "request body exceeds 512 bytes");
        return false;
    }

    char body[kMaxPairBodyBytes + 1] = {0};
    size_t received = 0;
    while (received < req->content_len) {
        int r = httpd_req_recv(req, body + received, req->content_len - received);
        if (r <= 0) {
            if (r == HTTPD_SOCK_ERR_TIMEOUT) {
                (void)pdsh_open_device_send_error_json(req, "408 Request Timeout", "bad_request",
                                                       "request body timed out");
            } else if (r != 0 && r != HTTPD_SOCK_ERR_FAIL) {
                (void)pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                       "incomplete request body");
            }
            return false;
        }
        received += static_cast<size_t>(r);
    }
    body[received] = '\0';

    if (memchr(body, '\0', received) != nullptr) {
        (void)pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                               "invalid JSON");
        return false;
    }

    const char *parse_end = nullptr;
    ScopedCJson msg(cJSON_ParseWithLengthOpts(body, received, &parse_end, 0));
    bool trailing_garbage = false;
    if (msg && parse_end) {
        const char *end_limit = body + received;
        while (parse_end < end_limit) {
            char c = *parse_end++;
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') {
                trailing_garbage = true;
                break;
            }
        }
    }
    secure_zero(body, sizeof(body));
    if (!msg || trailing_garbage || !cJSON_IsObject(msg.get())) {
        (void)pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                               "invalid JSON object");
        return false;
    }

    out_obj->reset(msg.release());
    return true;
}

static esp_err_t pair_request_post_handler(httpd_req_t *req, void *user_ctx) {
    (void)user_ctx;
    /* Security middleware (TLS 1.2+, Origin absent, exact Host == H[:port]) has ALREADY run. */

    ScopedCJson body;
    if (!read_pair_json_body(req, &body)) {
        return ESP_FAIL;
    }

    const cJSON *j_v      = cJSON_GetObjectItemCaseSensitive(body.get(), "v");
    const cJSON *j_name   = cJSON_GetObjectItemCaseSensitive(body.get(), "clientName");
    const cJSON *j_secret = cJSON_GetObjectItemCaseSensitive(body.get(), "pairSecret");

    if (cJSON_GetArraySize(body.get()) != 3) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "exactly v, clientName and pairSecret are required");
    }
    if (!cJSON_IsNumber(j_v) || j_v->valuedouble != 1.0) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "unsupported pairing protocol version");
    }
    if (!cJSON_IsString(j_secret) || !is_lower_hex_exact(j_secret->valuestring, 32U)) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "pairSecret must be 32 lowercase hex chars");
    }
    if (!cJSON_IsString(j_name)) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "clientName must be a string");
    }

    char request_id[17] = {0};
    random_lower_hex(request_id, 8U);

    pdsh_metalio_pair_prompt_t prompt = {};
    snprintf(prompt.request_id, sizeof(prompt.request_id), "%s", request_id);
    sanitize_client_name(j_name->valuestring, prompt.client_name, sizeof(prompt.client_name));
    request_source_ip(req, prompt.source_ip, sizeof(prompt.source_ip));
    prompt.expires_sec = PDSH_METALIO_PAIR_TTL_SEC;

    bool expired = false;
    {
        ScopedMutex lock(g_metalio.pair_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return pdsh_open_device_send_error_json(req, "503 Service Unavailable", "unavailable",
                                                    "server busy");
        }
        int64_t now = esp_timer_get_time();
        if (g_metalio.pair.state != PairState::None) {
            if (now >= g_metalio.pair.expires_at_us) {
                expired = true;
                secure_zero(&g_metalio.pair, sizeof(g_metalio.pair));
            } else {
                return pdsh_open_device_send_error_json(req, "409 Conflict", "pair_busy",
                                                        "another pairing request is active");
            }
        }

        g_metalio.pair.state = PairState::Pending;
        snprintf(g_metalio.pair.request_id, sizeof(g_metalio.pair.request_id), "%s", request_id);
        snprintf(g_metalio.pair.pair_secret, sizeof(g_metalio.pair.pair_secret),
                 "%s", j_secret->valuestring);
        snprintf(g_metalio.pair.client_name, sizeof(g_metalio.pair.client_name),
                 "%s", prompt.client_name);
        snprintf(g_metalio.pair.source_ip, sizeof(g_metalio.pair.source_ip),
                 "%s", prompt.source_ip);
        g_metalio.pair.expires_at_us = now + kPairTtlUs;
    }

    if (expired) {
        notify_pair_dismiss();
    }
    notify_pair_request(&prompt);

    /* NEVER log the pairSecret. */
    ESP_LOGI(TAG, "LAN pair requested: client=%s ip=%s", prompt.client_name, prompt.source_ip);

    char resp[128] = {0};
    int n = snprintf(resp, sizeof(resp),
                     "{\"ok\":true,\"status\":\"pending\",\"expiresIn\":%u}",
                     static_cast<unsigned>(PDSH_METALIO_PAIR_TTL_SEC));
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(resp)) {
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error", "internal_error",
                                                "response serialization failed");
    }
    return pdsh_open_device_send_json(req, "200 OK", resp);
}

static esp_err_t pair_poll_post_handler(httpd_req_t *req, void *user_ctx) {
    (void)user_ctx;
    /* Security middleware (TLS 1.2+, Origin absent, exact Host == H[:port]) has ALREADY run. */

    ScopedCJson body;
    if (!read_pair_json_body(req, &body)) {
        return ESP_FAIL;
    }

    const cJSON *j_v      = cJSON_GetObjectItemCaseSensitive(body.get(), "v");
    const cJSON *j_secret = cJSON_GetObjectItemCaseSensitive(body.get(), "pairSecret");
    if (cJSON_GetArraySize(body.get()) != 2 ||
        !cJSON_IsNumber(j_v) || j_v->valuedouble != 1.0 ||
        !cJSON_IsString(j_secret) || !is_lower_hex_exact(j_secret->valuestring, 32U)) {
        return pdsh_open_device_send_error_json(req, "400 Bad Request", "bad_request",
                                                "exactly v=1 and pairSecret (32-hex) are required");
    }

    PairState matched_state = PairState::None;
    bool expired = false;
    bool found = false;
    {
        ScopedMutex lock(g_metalio.pair_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return pdsh_open_device_send_error_json(req, "503 Service Unavailable", "unavailable",
                                                    "server busy");
        }
        int64_t now = esp_timer_get_time();
        if (g_metalio.pair.state == PairState::None) {
            found = false;
        } else if (now >= g_metalio.pair.expires_at_us) {
            expired = true;
            secure_zero(&g_metalio.pair, sizeof(g_metalio.pair));
        } else if (!pdsh_open_device_constant_time_equals(
                       j_secret->valuestring, 32U, g_metalio.pair.pair_secret, 32U)) {
            /* Unknown secret: do NOT clear the active session. */
            found = false;
        } else {
            found = true;
            matched_state = g_metalio.pair.state;
            if (matched_state == PairState::Approved || matched_state == PairState::Denied) {
                /* Immediately wipe the single-use session before releasing the lock so the
                 * credentials or the decision can NEVER be fetched twice. */
                secure_zero(&g_metalio.pair, sizeof(g_metalio.pair));
            }
        }
    }

    if (expired) {
        notify_pair_dismiss();
    }
    if (!found) {
        if (expired) {
            return pdsh_open_device_send_json(req, "200 OK", "{\"ok\":true,\"status\":\"expired\"}");
        }
        return pdsh_open_device_send_error_json(req, "404 Not Found", "pair_not_found",
                                                "pairing session not found");
    }
    if (matched_state == PairState::Pending) {
        return pdsh_open_device_send_json(req, "200 OK", "{\"ok\":true,\"status\":\"pending\"}");
    }
    if (matched_state == PairState::Denied) {
        return pdsh_open_device_send_json(req, "200 OK", "{\"ok\":true,\"status\":\"denied\"}");
    }

    /* Approved: deliver the enrollment bundle ONCE and immediately zero all stack copies.
     * SECURITY: NEVER log `enroll_json` or `resp` (contains the Bearer token). */
    pdsh_open_device_handle_t dev = pdsh_metalio_get_open_device_handle();
    if (!dev) {
        return pdsh_open_device_send_error_json(req, "503 Service Unavailable", "unavailable",
                                                "device service unavailable");
    }

    char enroll_json[PDSH_METALIO_ENROLL_JSON_MAX + 1] = {0};
    esp_err_t err = pdsh_open_device_get_enrollment_json(dev, enroll_json, sizeof(enroll_json));
    if (err != ESP_OK) {
        secure_zero(enroll_json, sizeof(enroll_json));
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error", "internal_error",
                                                "enrollment unavailable");
    }

    char resp[PDSH_METALIO_ENROLL_JSON_MAX + 96] = {0};
    int n = snprintf(resp, sizeof(resp),
                     "{\"ok\":true,\"status\":\"approved\",\"enrollment\":%s}",
                     enroll_json);
    secure_zero(enroll_json, sizeof(enroll_json));
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(resp)) {
        secure_zero(resp, sizeof(resp));
        return pdsh_open_device_send_error_json(req, "500 Internal Server Error", "internal_error",
                                                "response serialization failed");
    }

    esp_err_t send_err = pdsh_open_device_send_json(req, "200 OK", resp);
    secure_zero(resp, sizeof(resp));
    return send_err;
}

/* ---------------- Device instance initialization (caller holds lifecycle_mutex) ---------------- */

static esp_err_t ensure_device_created_lifecycle(pdsh_open_device_handle_t *out_dev) {
    uint16_t port = PDSH_METALIO_DEFAULT_PORT;
    char fw_version[40] = {0};
    char display_title[64] = {0};
    {
        ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return ESP_ERR_TIMEOUT;
        }
        if (g_metalio.device) {
            if (out_dev) *out_dev = g_metalio.device;
            return ESP_OK;
        }
        port = g_metalio.port;
        snprintf(fw_version, sizeof(fw_version), "%s", g_metalio.fw_version);
        snprintf(display_title, sizeof(display_title), "%s", g_metalio.display_title);
    }

    static const char *const kMetalioCaps[] = {"metalio_elf_app"};
    pdsh_open_device_config_t dev_cfg = PDSH_OPEN_DEVICE_CONFIG_DEFAULT();
    dev_cfg.port                = port;
    dev_cfg.hostname_prefix     = "metalio";
    dev_cfg.cert_org            = "Metalio";
    dev_cfg.server_name         = "metalio-open-device";
    dev_cfg.display_title       = display_title;
    dev_cfg.chip                = "esp32s31";
    dev_cfg.fw_version          = fw_version;
    dev_cfg.caps                = kMetalioCaps;
    dev_cfg.caps_count          = 1;
    dev_cfg.logo_json           = kMetalioVectorLogoJson;
    dev_cfg.max_mcp_body_bytes  = kMaxMcpBodyBytes;
    dev_cfg.httpd_stack_size    = 12288;
    dev_cfg.max_open_sockets    = 4;
    dev_cfg.max_uri_handlers    = 8;
    dev_cfg.recv_wait_timeout_s = 5;
    dev_cfg.send_wait_timeout_s = 10;
    dev_cfg.max_req_hdr_len     = 5120U; /* Accommodates 2752-byte X-PDSH-Icon-Base64 + metadata headers */

    pdsh_open_device_handle_t dev = nullptr;
    esp_err_t err = pdsh_open_device_create(&dev_cfg, &dev);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "pdsh_open_device_create failed: %s", esp_err_to_name(err));
        return err;
    }

    const pdsh_open_device_tool_t tools[] = {
        {
            .name              = "metalio.storage",
            .description       = "Return microSD card mount status, total bytes, and free bytes.",
            .input_schema_json = nullptr,
            .handler           = tool_metalio_storage,
            .user_ctx          = nullptr,
        },
        {
            .name              = "metalio.list_apps",
            .description       = "List installed Metalio ELF apps under the SD card apps directory.",
            .input_schema_json = nullptr,
            .handler           = tool_metalio_list_apps,
            .user_ctx          = nullptr,
        },
        {
            .name              = "metalio.install_app",
            .description       = "Install a compiled ESP32-S31 RISC-V ET_DYN ELF app and manifest.json atomically.",
            .input_schema_json = kInstallAppSchemaJson,
            .handler           = tool_metalio_install_app,
            .user_ctx          = nullptr,
        },
        {
            .name              = "metalio.remove_app",
            .description       = "Recursively remove an installed Metalio app directory.",
            .input_schema_json = kRemoveAppSchemaJson,
            .handler           = tool_metalio_remove_app,
            .user_ctx          = nullptr,
        },
    };

    for (size_t i = 0; i < sizeof(tools) / sizeof(tools[0]); ++i) {
        err = pdsh_open_device_register_tool(dev, &tools[i]);
        if (err != ESP_OK) {
            ESP_LOGE(TAG, "Failed registering tool '%s': %s", tools[i].name, esp_err_to_name(err));
            pdsh_open_device_destroy(dev);
            return err;
        }
    }

    const pdsh_open_device_route_t routes[] = {
        {
            .uri              = "/metalio/apps/upload",
            .method           = HTTP_POST,
            .handler          = apps_upload_post_handler,
            .user_ctx         = nullptr,
            .skip_bearer_auth = false,
        },
        {
            .uri              = "/pair/request",
            .method           = HTTP_POST,
            .handler          = pair_request_post_handler,
            .user_ctx         = nullptr,
            .skip_bearer_auth = true,
        },
        {
            .uri              = "/pair/poll",
            .method           = HTTP_POST,
            .handler          = pair_poll_post_handler,
            .user_ctx         = nullptr,
            .skip_bearer_auth = true,
        },
    };
    for (size_t i = 0; i < sizeof(routes) / sizeof(routes[0]); ++i) {
        err = pdsh_open_device_register_route(dev, &routes[i]);
        if (err != ESP_OK) {
            ESP_LOGE(TAG, "Failed registering route '%s': %s", routes[i].uri, esp_err_to_name(err));
            pdsh_open_device_destroy(dev);
            return err;
        }
    }

    {
        ScopedMutex lock(g_metalio.state_mutex, portMAX_DELAY);
        g_metalio.device = dev;
    }
    if (out_dev) *out_dev = dev;
    return ESP_OK;
}

/* ---------------- Public C API ---------------- */

esp_err_t pdsh_metalio_start(const pdsh_metalio_config_t *cfg) {
    if (!ensure_mutexes()) {
        return ESP_ERR_NO_MEM;
    }
    ScopedMutex life_lock(g_metalio.lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }

    pdsh_open_device_handle_t existing = nullptr;
    {
        ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return ESP_ERR_TIMEOUT;
        }
        existing = g_metalio.device;
    }
    if (existing && pdsh_open_device_is_running(existing)) {
        return ESP_OK;
    }

    /* Rebuild device handle cleanly if previously created with different config. */
    if (existing) {
        esp_err_t derr = pdsh_open_device_destroy(existing);
        if (derr != ESP_OK) {
            return derr;
        }
        ScopedMutex lock(g_metalio.state_mutex, portMAX_DELAY);
        g_metalio.device = nullptr;
    }

    pdsh_metalio_config_t defaults = PDSH_METALIO_CONFIG_DEFAULT();
    const pdsh_metalio_config_t *c = cfg ? cfg : &defaults;

    {
        ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return ESP_ERR_TIMEOUT;
        }
        g_metalio.port = (c->port != 0) ? c->port : PDSH_METALIO_DEFAULT_PORT;
        snprintf(g_metalio.apps_root, sizeof(g_metalio.apps_root), "%s",
                 (c->apps_root && c->apps_root[0]) ? c->apps_root : PDSH_METALIO_DEFAULT_APPS_ROOT);
        snprintf(g_metalio.sd_mount, sizeof(g_metalio.sd_mount), "%s",
                 (c->sd_mount_point && c->sd_mount_point[0]) ? c->sd_mount_point : PDSH_METALIO_DEFAULT_SD_MOUNT);
        snprintf(g_metalio.fw_version, sizeof(g_metalio.fw_version), "%s",
                 (c->fw_version && c->fw_version[0]) ? c->fw_version : PDSH_METALIO_DEFAULT_FW_VERSION);
        snprintf(g_metalio.display_title, sizeof(g_metalio.display_title), "%s",
                 (c->display_title && c->display_title[0]) ? c->display_title : PDSH_METALIO_DEFAULT_TITLE);
        g_metalio.on_apps_changed = c->on_apps_changed;
        g_metalio.on_pair_request = c->on_pair_request;
        g_metalio.on_pair_dismiss = c->on_pair_dismiss;
    }

    pdsh_open_device_handle_t dev = nullptr;
    esp_err_t err = ensure_device_created_lifecycle(&dev);
    if (err != ESP_OK) {
        return err;
    }
    return pdsh_open_device_start(dev);
}

esp_err_t pdsh_metalio_stop(void) {
    if (!ensure_mutexes()) {
        return ESP_ERR_NO_MEM;
    }
    ScopedMutex life_lock(g_metalio.lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    pdsh_open_device_handle_t dev = nullptr;
    {
        ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
        if (!lock.locked()) {
            return ESP_ERR_TIMEOUT;
        }
        dev = g_metalio.device;
    }
    if (!dev) {
        clear_active_pair_and_dismiss();
        return ESP_OK;
    }
    esp_err_t err = pdsh_open_device_stop(dev);
    clear_active_pair_and_dismiss();
    return err;
}

esp_err_t pdsh_metalio_get_enrollment_json(char *out_buf, size_t out_len) {
    if (!ensure_mutexes()) {
        return ESP_ERR_NO_MEM;
    }
    ScopedMutex life_lock(g_metalio.lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    pdsh_open_device_handle_t dev = nullptr;
    esp_err_t err = ensure_device_created_lifecycle(&dev);
    if (err != ESP_OK) {
        return err;
    }
    return pdsh_open_device_get_enrollment_json(dev, out_buf, out_len);
}

esp_err_t pdsh_metalio_factory_reset_identity(void) {
    if (!ensure_mutexes()) {
        return ESP_ERR_NO_MEM;
    }
    ScopedMutex life_lock(g_metalio.lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    pdsh_open_device_handle_t dev = nullptr;
    esp_err_t err = ensure_device_created_lifecycle(&dev);
    if (err != ESP_OK) {
        return err;
    }
    clear_active_pair_and_dismiss();
    return pdsh_open_device_factory_reset_identity(dev);
}

esp_err_t pdsh_metalio_get_hostname(char *out_buf, size_t out_len) {
    if (!ensure_mutexes()) {
        return ESP_ERR_NO_MEM;
    }
    ScopedMutex life_lock(g_metalio.lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    pdsh_open_device_handle_t dev = nullptr;
    esp_err_t err = ensure_device_created_lifecycle(&dev);
    if (err != ESP_OK) {
        return err;
    }
    return pdsh_open_device_get_hostname(dev, out_buf, out_len);
}

esp_err_t pdsh_metalio_get_spki_pin(char *out_buf, size_t out_len) {
    if (!ensure_mutexes()) {
        return ESP_ERR_NO_MEM;
    }
    ScopedMutex life_lock(g_metalio.lifecycle_mutex, kStateLockTimeout);
    if (!life_lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    pdsh_open_device_handle_t dev = nullptr;
    esp_err_t err = ensure_device_created_lifecycle(&dev);
    if (err != ESP_OK) {
        return err;
    }
    return pdsh_open_device_get_spki_pin(dev, out_buf, out_len);
}

esp_err_t pdsh_metalio_pair_decide(const char *request_id, bool approved) {
    if (!is_lower_hex_exact(request_id, 16U)) {
        return ESP_ERR_INVALID_ARG;
    }
    if (!ensure_mutexes()) {
        return ESP_ERR_NO_MEM;
    }
    ScopedMutex lock(g_metalio.pair_mutex, kStateLockTimeout);
    if (!lock.locked()) {
        return ESP_ERR_TIMEOUT;
    }
    if (g_metalio.pair.state == PairState::None) {
        return ESP_ERR_NOT_FOUND;
    }
    int64_t now = esp_timer_get_time();
    if (now >= g_metalio.pair.expires_at_us) {
        secure_zero(&g_metalio.pair, sizeof(g_metalio.pair));
        return ESP_ERR_NOT_FOUND;
    }
    if (!pdsh_open_device_constant_time_equals(
            request_id, 16U, g_metalio.pair.request_id, 16U)) {
        return ESP_ERR_NOT_FOUND;
    }
    if (g_metalio.pair.state != PairState::Pending) {
        return ESP_ERR_INVALID_STATE;
    }
    g_metalio.pair.state = approved ? PairState::Approved : PairState::Denied;
    ESP_LOGI(TAG, "LAN pair decided: client=%s approved=%d",
             g_metalio.pair.client_name, approved ? 1 : 0);
    return ESP_OK;
}

pdsh_open_device_handle_t pdsh_metalio_get_open_device_handle(void) {
    if (!ensure_mutexes()) {
        return nullptr;
    }
    ScopedMutex lock(g_metalio.state_mutex, kStateLockTimeout);
    return lock.locked() ? g_metalio.device : nullptr;
}
