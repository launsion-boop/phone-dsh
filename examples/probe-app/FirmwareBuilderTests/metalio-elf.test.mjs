// SPDX-License-Identifier: MIT
import test from "node:test"
import assert from "node:assert/strict"
import fs from "node:fs"
import zlib from "node:zlib"
import { fileURLToPath } from "node:url"
import path from "node:path"
import {
  buildDefaultIconXzic,
  parsePbmToXzic,
  validateMetalioElf,
  addElfSection,
  compileMetalioElf,
  XZIC_BYTES,
} from "../FirmwareBuilder/metalio-elf.js"

const here = path.dirname(fileURLToPath(import.meta.url))
const llvmGzPath = path.resolve(here, "../Bundle/firmware-builder/llvm.wasm.gz")

function readIconSectionLikeDevice(elf) {
  const dv = new DataView(elf.buffer, elf.byteOffset, elf.byteLength)
  assert.equal(dv.getUint32(0, false), 0x7F454C46)
  assert.equal(elf[4], 1)
  assert.equal(elf[5], 1)
  assert.equal(dv.getUint16(16, true), 3)   // ET_DYN
  assert.equal(dv.getUint16(18, true), 243) // EM_RISCV
  assert.equal(dv.getUint16(46, true), 40)  // sizeof(Elf32_Shdr)
  const shoff = dv.getUint32(32, true)
  const shnum = dv.getUint16(48, true)
  const shstrndx = dv.getUint16(50, true)
  assert.ok(shnum > 0 && shnum <= 512 && shstrndx < shnum)
  const strOff = dv.getUint32(shoff + shstrndx * 40 + 16, true)
  const strSize = dv.getUint32(shoff + shstrndx * 40 + 20, true)
  let found = null
  for (let i = 0; i < shnum; i++) {
    const p = shoff + i * 40
    const nameOff = dv.getUint32(p, true)
    const type = dv.getUint32(p + 4, true)
    const flags = dv.getUint32(p + 8, true)
    const offs = dv.getUint32(p + 16, true)
    const size = dv.getUint32(p + 20, true)
    let end = strOff + nameOff
    while (end < strOff + strSize && elf[end] !== 0) end++
    const name = new TextDecoder().decode(elf.subarray(strOff + nameOff, end))
    if (name === ".xz.app.icon") {
      assert.equal(type, 1)
      assert.equal(flags & (2 | 0x800), 0)
      assert.equal(size, XZIC_BYTES)
      found = elf.subarray(offs, offs + size)
    }
  }
  assert.ok(found, ".xz.app.icon section missing")
  const idv = new DataView(found.buffer, found.byteOffset, found.byteLength)
  assert.equal(new TextDecoder().decode(found.subarray(0, 4)), "XZIC")
  assert.equal(idv.getUint16(4, true), 1)
  assert.equal(idv.getUint16(6, true), 128)
  assert.equal(idv.getUint16(8, true), 128)
  assert.equal(idv.getUint16(10, true), 1)
  assert.equal(idv.getUint32(12, true), 2048)
  return found
}

test("default XZIC icon and P4 PBM parser match Metalio v2.0.89 binary format", () => {
  const def = buildDefaultIconXzic()
  assert.equal(def.length, XZIC_BYTES)
  assert.equal(new TextDecoder().decode(def.subarray(0, 4)), "XZIC")

  const payload = new Uint8Array(2048).fill(0xA5)
  const header = new TextEncoder().encode("P4\n# comment\n128 128\n")
  const pbm = new Uint8Array(header.length + payload.length)
  pbm.set(header, 0)
  pbm.set(payload, header.length)
  const parsed = parsePbmToXzic(pbm)
  assert.equal(parsed.length, XZIC_BYTES)
  assert.deepEqual(parsed.subarray(16), payload)
})

test("compiles starter Metalio ESP32-S31 ELF app and rejects disallowed libc imports", {
  skip: !fs.existsSync(llvmGzPath) ? "llvm.wasm.gz not staged" : false,
}, async () => {
  const llvmMod = await WebAssembly.compile(zlib.gunzipSync(fs.readFileSync(llvmGzPath)))

  // 1. Starter app builds cleanly and embeds a valid .xz.app.icon
  const starter = compileMetalioElf(llvmMod, {})
  assert.equal(starter.ok, true, starter.error)
  assert.match(starter.elfSha256, /^[0-9a-f]{64}$/)
  assert.ok(starter.bytes > 2064)
  assert.equal(validateMetalioElf(starter.elf).ok, true)
  const icon = readIconSectionLikeDevice(starter.elf)
  assert.deepEqual(icon, starter.iconXzic)

  // 2. Disallowed external libc symbol fails validation
  const bad = compileMetalioElf(llvmMod, {
    source: `
#include "app_api.h"
extern int printf(const char*, ...);
int app_main(int argc, char** argv) {
  (void)argc; (void)argv;
  return printf("nope");
}
`,
  })
  assert.equal(bad.ok, false)
  assert.equal(bad.stage, "validate")
  assert.match(bad.error, /printf/)

  // 3. Extra section injection preserves validation
  const withAssets = addElfSection(starter.elf, ".xz.app.assets", new TextEncoder().encode("hello"))
  assert.equal(validateMetalioElf(withAssets).ok, true)
  readIconSectionLikeDevice(withAssets)

  // 4. Networked HTTPS GET ELF app compiles cleanly against app_api.h ABI 1 with zero libc imports
  const netApp = compileMetalioElf(llvmMod, {
    source: `
#include "app_api.h"

static const xz_app_api_t* app;
static void* status_lbl;
static uint32_t net_id;
static uint32_t poll_timer;
static char resp_buf[1024];
static uint32_t resp_len;

static void ZeroBytes(void* p, size_t n) {
  unsigned char* b = (unsigned char*)p;
  for (size_t i = 0; i < n; ++i) b[i] = 0;
}

static void StopNet(void) {
  if (poll_timer && app && app->timer_cancel) {
    app->timer_cancel(app->host_context, poll_timer);
    poll_timer = 0;
  }
  if (net_id && app && app->network_close) {
    app->network_close(app->host_context, net_id);
    net_id = 0;
  }
}

static void OnExit(void* ctx) {
  (void)ctx;
  StopNet();
}

static void OnPoll(void* ctx) {
  (void)ctx;
  if (!net_id) return;
  xz_app_net_status_t st;
  ZeroBytes(&st, sizeof(st));
  st.struct_size = sizeof(st);
  if (app->network_get_status(app->host_context, net_id, &st) != XZ_APP_OK) {
    StopNet();
    app->set_text(status_lbl, "Status error");
    return;
  }
  while (st.queued_messages > 0) {
    uint32_t flags = 0;
    uint32_t cap = (resp_len + 1 < sizeof(resp_buf)) ? (uint32_t)(sizeof(resp_buf) - 1 - resp_len) : 0;
    if (cap == 0) break;
    int got = app->network_read(app->host_context, net_id, resp_buf + resp_len, cap, &flags);
    if (got <= 0) break;
    resp_len += (uint32_t)got;
    resp_buf[resp_len] = 0;
    if (app->network_get_status(app->host_context, net_id, &st) != XZ_APP_OK) break;
  }
  if (st.state == XZ_APP_NET_COMPLETE) {
    char ctype[64];
    ZeroBytes(ctype, sizeof(ctype));
    if (XZ_APP_HAS_FIELD(app, network_get_header) && app->network_get_header) {
      app->network_get_header(app->host_context, net_id, "content-type", ctype, sizeof(ctype));
    }
    StopNet();
    app->set_text(status_lbl, resp_len ? resp_buf : "OK");
  } else if (st.state == XZ_APP_NET_CLOSED || st.state == XZ_APP_NET_ERROR) {
    StopNet();
    app->set_text(status_lbl, "Network error");
  }
}

static void OnFetch(void* ctx) {
  (void)ctx;
  StopNet();
  resp_len = 0;
  resp_buf[0] = 0;
  const xz_app_net_header_t hdrs[1] = {{"Accept", "application/json"}};
  xz_app_net_config_t cfg;
  ZeroBytes(&cfg, sizeof(cfg));
  cfg.struct_size = sizeof(cfg);
  cfg.protocol = XZ_APP_NET_HTTP;
  cfg.address = "https://example.com/status.json";
  cfg.port = 0;
  cfg.timeout_ms = 15000;
  cfg.method = "GET";
  cfg.headers = hdrs;
  cfg.header_count = 1;
  cfg.receive_buffer_size = 8192;
  cfg.response_size_limit = 65536;
  if (app->network_open(app->host_context, &cfg, &net_id) != XZ_APP_OK || !net_id) {
    app->set_text(status_lbl, "Open failed");
    return;
  }
  app->set_text(status_lbl, "Fetching...");
  poll_timer = app->timer_start(app->host_context, 250, 1, OnPoll, 0);
}

int app_main(int argc, char** argv) {
  if (argc != 1 || !argv || !argv[0]) return -1;
  app = (const xz_app_api_t*)argv[0];
  if (app->abi_version != XZ_APP_ABI_VERSION ||
      !XZ_APP_HAS_FIELD(app, network_close) ||
      !(app->capabilities & XZ_APP_CAP_NETWORK) ||
      !(app->capabilities & XZ_APP_CAP_TIMER) ||
      !app->network_open || !app->network_get_status ||
      !app->network_read || !app->network_close || !app->timer_start) return -1;
  if (XZ_APP_HAS_FIELD(app, set_on_exit) && app->set_on_exit) {
    app->set_on_exit(app->host_context, OnExit, 0);
  }
  status_lbl = app->label(app->root, 24, 32, app->width - 48, 240, "Ready");
  void* btn = app->button(app->root, 24, app->height - 108, app->width - 48, 72, "Fetch", OnFetch, 0);
  return (status_lbl && btn) ? 0 : -1;
}
`,
  })
  assert.equal(netApp.ok, true, netApp.error)
  assert.match(netApp.elfSha256, /^[0-9a-f]{64}$/)
  assert.equal(validateMetalioElf(netApp.elf).ok, true)
  readIconSectionLikeDevice(netApp.elf)
})
