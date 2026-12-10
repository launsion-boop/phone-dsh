// SPDX-License-Identifier: MIT
// Offline compiler & ELF32 packager for Metalio E-Ink 4 Plus (ESP32-S31, stock v2.0.89+)
// native ELF apps (`XZ_APP_ABI_VERSION == 1`, RISC-V `ilp32f`, `ET_DYN`).
// Runs inside Web Worker or Node.js using the shared `llvm.wasm.gz` WASI module.
import { MemFS, runWasi } from "./wasi-mem.js"
import { sha256, hex } from "./sha256.js"
import { METALIO_SDK_FILES, METALIO_STARTER_SOURCE } from "./metalio-sdk.js"

/** Exact runtime symbol allowlist from Metalio `main/business/app_store/app_runtime_math.def`. */
export const ALLOWED_RUNTIME_MATH = new Set([
  "__eqdf2", "__gtdf2", "__floatsidf", "__ltdf2", "__adddf3",
  "__umoddi3", "__udivdi3", "__divdf3", "__muldf3", "__nedf2",
  "__fixunsdfdi", "__gedf2", "__subdf3",
])

export const XZIC_BYTES = 2064
const XZIC_PIXELS = 2048

/** Builds a clean 128x128 1-bit `XZIC` v1 icon (rounded e-ink frame + center glyph). */
export function buildDefaultIconXzic() {
  const pixels = new Uint8Array(XZIC_PIXELS) // 0 = white, 1 = black in PBM/XZIC (device inverts ^ 255 for LVGL I1)
  const setPx = (x, y) => {
    if (x < 0 || x >= 128 || y < 0 || y >= 128) return
    pixels[(y << 4) + (x >> 3)] |= (0x80 >> (x & 7))
  }
  const fillRect = (x0, y0, w, h) => {
    for (let y = y0; y < y0 + h; y++) {
      for (let x = x0; x < x0 + w; x++) setPx(x, y)
    }
  }
  // Outer border frame (inset 12px, 6px stroke)
  fillRect(16, 12, 96, 6)
  fillRect(16, 110, 96, 6)
  fillRect(12, 16, 6, 96)
  fillRect(110, 16, 6, 96)
  // Rounded corners fill
  fillRect(14, 14, 4, 4)
  fillRect(110, 14, 4, 4)
  fillRect(14, 110, 4, 4)
  fillRect(110, 110, 4, 4)
  // Top header rule
  fillRect(28, 34, 72, 4)
  // Stylized e-ink app grid inside
  fillRect(28, 48, 30, 24)
  fillRect(70, 48, 30, 24)
  fillRect(28, 82, 72, 10)
  return packXzicPixels(pixels)
}

/** Packs 2048 bytes of 128x128 1-bit pixel rows into the 2064-byte `XZIC` v1 binary header. */
export function packXzicPixels(pixels) {
  if (!(pixels instanceof Uint8Array) || pixels.length !== XZIC_PIXELS) {
    throw new Error(`XZIC pixels must be exactly ${XZIC_PIXELS} bytes`)
  }
  const out = new Uint8Array(XZIC_BYTES)
  out[0] = 0x58; out[1] = 0x5A; out[2] = 0x49; out[3] = 0x43 // "XZIC"
  const dv = new DataView(out.buffer)
  dv.setUint16(4, 1, true)       // version = 1
  dv.setUint16(6, 128, true)     // width = 128
  dv.setUint16(8, 128, true)     // height = 128
  dv.setUint16(10, 1, true)      // format = 1 (1-bit)
  dv.setUint32(12, 2048, true)   // data_size = 2048
  out.set(pixels, 16)
  return out
}

/** Parses a 128x128 binary PBM (P4) or ASCII PBM (P1) into a 2064-byte `XZIC` v1 resource. */
export function parsePbmToXzic(input) {
  const bytes = input instanceof Uint8Array ? input : new TextEncoder().encode(String(input))
  if (bytes.length >= 2 && bytes[0] === 0x50 && bytes[1] === 0x34) { // P4 binary
    // Walk tokens: P4 <ws/comments> 128 <ws/comments> 128 <single ws> <2048 bytes>
    let i = 2
    const skipWsComments = () => {
      while (i < bytes.length) {
        const b = bytes[i]
        if (b === 0x23) { // '#'
          while (i < bytes.length && bytes[i] !== 0x0A && bytes[i] !== 0x0D) i++
        } else if (b === 0x20 || b === 0x09 || b === 0x0A || b === 0x0D) {
          i++
        } else break
      }
    }
    const readInt = () => {
      skipWsComments()
      const start = i
      while (i < bytes.length && bytes[i] >= 0x30 && bytes[i] <= 0x39) i++
      if (i === start) return -1
      return Number(new TextDecoder().decode(bytes.subarray(start, i)))
    }
    const w = readInt(), h = readInt()
    if (w !== 128 || h !== 128) throw new Error("PBM icon must be 128x128")
    if (i < bytes.length && bytes[i] === 0x0D && bytes[i + 1] === 0x0A) i += 2
    else if (i < bytes.length && (bytes[i] === 0x20 || bytes[i] === 0x09 || bytes[i] === 0x0A || bytes[i] === 0x0D)) i++
    else throw new Error("Invalid PBM P4 header delimiter")
    if (bytes.length - i !== XZIC_PIXELS) {
      throw new Error(`PBM P4 pixel payload must be ${XZIC_PIXELS} bytes, got ${bytes.length - i}`)
    }
    return packXzicPixels(bytes.subarray(i, i + XZIC_PIXELS))
  }
  if (bytes.length >= 2 && bytes[0] === 0x50 && bytes[1] === 0x31) { // P1 ASCII
    const text = new TextDecoder().decode(bytes).replace(/#[^\r\n]*/g, " ")
    const tokens = text.trim().split(/\s+/)
    if (tokens[0] !== "P1" || tokens[1] !== "128" || tokens[2] !== "128") {
      throw new Error("PBM P1 icon must start with 'P1 128 128'")
    }
    const bits = tokens.slice(3).join("")
    if (bits.length !== 128 * 128) {
      throw new Error(`PBM P1 must contain 16384 bits, got ${bits.length}`)
    }
    const pixels = new Uint8Array(XZIC_PIXELS)
    for (let idx = 0; idx < 16384; idx++) {
      const ch = bits[idx]
      if (ch !== "0" && ch !== "1") throw new Error("PBM P1 may only contain 0 and 1")
      if (ch === "1") pixels[idx >> 3] |= (0x80 >> (idx & 7))
    }
    return packXzicPixels(pixels)
  }
  throw new Error("Unsupported icon format; expected 128x128 PBM (P4 or P1)")
}

/** Validates ELF32 LE ET_DYN EM_RISCV header and `.dynsym` undefined symbols against `ALLOWED_RUNTIME_MATH`. */
export function validateMetalioElf(elf) {
  if (!(elf instanceof Uint8Array) || elf.length < 52) {
    return { ok: false, error: "output is not a valid 32-bit ELF", undefinedSymbols: [], disallowedSymbols: [] }
  }
  const dv = new DataView(elf.buffer, elf.byteOffset, elf.byteLength)
  if (dv.getUint32(0, false) !== 0x7F454C46 || elf[4] !== 1 || elf[5] !== 1) {
    return { ok: false, error: "not a 32-bit little-endian ELF", undefinedSymbols: [], disallowedSymbols: [] }
  }
  const type = dv.getUint16(16, true)
  const machine = dv.getUint16(18, true)
  const entry = dv.getUint32(24, true)
  const shoff = dv.getUint32(32, true)
  const shentsize = dv.getUint16(46, true)
  const shnum = dv.getUint16(48, true)
  const shstrndx = dv.getUint16(50, true)
  if (type !== 3 || machine !== 243) {
    return { ok: false, error: `unexpected ELF type=${type} machine=${machine} (expected ET_DYN=3 EM_RISCV=243)`, undefinedSymbols: [], disallowedSymbols: [] }
  }
  if (shentsize !== 40 || shnum === 0 || shnum > 512 || shstrndx >= shnum || shoff + shnum * 40 > elf.length) {
    return { ok: false, error: "invalid ELF section header table", undefinedSymbols: [], disallowedSymbols: [] }
  }
  const sh = i => {
    const p = shoff + i * 40
    return {
      name: dv.getUint32(p, true),
      type: dv.getUint32(p + 4, true),
      flags: dv.getUint32(p + 8, true),
      offs: dv.getUint32(p + 16, true),
      size: dv.getUint32(p + 20, true),
      link: dv.getUint32(p + 24, true),
    }
  }
  const undefinedSymbols = []
  for (let i = 0; i < shnum; i++) {
    const s = sh(i)
    if (s.type !== 11) continue // SHT_DYNSYM
    const str = sh(s.link)
    for (let off = 0; off + 16 <= s.size; off += 16) {
      const stName = dv.getUint32(s.offs + off, true)
      const stShndx = dv.getUint16(s.offs + off + 14, true)
      if (stName !== 0 && stShndx === 0) {
        let end = str.offs + stName
        while (end < elf.length && elf[end] !== 0) end++
        undefinedSymbols.push(new TextDecoder().decode(elf.subarray(str.offs + stName, end)))
      }
    }
  }
  const disallowedSymbols = undefinedSymbols.filter(sym => !ALLOWED_RUNTIME_MATH.has(sym))
  if (disallowedSymbols.length > 0) {
    return {
      ok: false,
      error: `Unsupported runtime symbol(s): ${disallowedSymbols.join(", ")} (freestanding Metalio apps cannot import libc/stdlib functions; implement helpers locally or avoid unsupported operations)`,
      undefinedSymbols,
      disallowedSymbols,
    }
  }
  return { ok: true, entry, undefinedSymbols, disallowedSymbols: [] }
}

/**
 * Appends a non-ALLOC readonly `SHT_PROGBITS` section (e.g. `.xz.app.icon` or `.xz.app.assets`)
 * to an ELF32 little-endian binary without disturbing existing program headers or loadable offsets.
 */
export function addElfSection(elf, sectionName, payload) {
  if (!(elf instanceof Uint8Array) || elf.length < 52) throw new Error("invalid ELF32 input")
  if (!(payload instanceof Uint8Array) || payload.length === 0) throw new Error("empty ELF section payload")
  const dv = new DataView(elf.buffer, elf.byteOffset, elf.byteLength)
  const oldShoff = dv.getUint32(32, true)
  const shentsize = dv.getUint16(46, true)
  const oldShnum = dv.getUint16(48, true)
  const shstrndx = dv.getUint16(50, true)
  if (shentsize !== 40 || oldShnum === 0 || oldShnum >= 512 || shstrndx >= oldShnum) {
    throw new Error("invalid ELF32 section headers")
  }
  const strHdrOff = oldShoff + shstrndx * 40
  const oldStrOff = dv.getUint32(strHdrOff + 16, true)
  const oldStrSize = dv.getUint32(strHdrOff + 20, true)
  const oldShstrtab = elf.subarray(oldStrOff, oldStrOff + oldStrSize)
  const nameBytes = new TextEncoder().encode(sectionName + "\0")
  const newNameOffset = oldShstrtab.length
  const newShstrtab = new Uint8Array(oldShstrtab.length + nameBytes.length)
  newShstrtab.set(oldShstrtab, 0)
  newShstrtab.set(nameBytes, oldShstrtab.length)

  const align4 = n => (n + 3) & ~3
  const payloadOff = align4(elf.length)
  const shstrOff = align4(payloadOff + payload.length)
  const newShoff = align4(shstrOff + newShstrtab.length)
  const newShnum = oldShnum + 1
  const totalLen = newShoff + newShnum * 40

  const out = new Uint8Array(totalLen)
  out.set(elf, 0)
  out.set(payload, payloadOff)
  out.set(newShstrtab, shstrOff)

  // Copy old section headers to newShoff
  const oldTable = elf.subarray(oldShoff, oldShoff + oldShnum * 40)
  out.set(oldTable, newShoff)

  const odv = new DataView(out.buffer)
  // Update ELF header e_shoff & e_shnum
  odv.setUint32(32, newShoff, true)
  odv.setUint16(48, newShnum, true)
  // Point shstrndx header to the extended .shstrtab
  const newStrHdrOff = newShoff + shstrndx * 40
  odv.setUint32(newStrHdrOff + 16, shstrOff, true)
  odv.setUint32(newStrHdrOff + 20, newShstrtab.length, true)
  // Write the appended section header
  const addedOff = newShoff + oldShnum * 40
  odv.setUint32(addedOff + 0, newNameOffset, true)   // sh_name
  odv.setUint32(addedOff + 4, 1, true)               // sh_type = SHT_PROGBITS
  odv.setUint32(addedOff + 8, 0, true)               // sh_flags = 0 (non-ALLOC, readonly contents)
  odv.setUint32(addedOff + 12, 0, true)              // sh_addr = 0
  odv.setUint32(addedOff + 16, payloadOff, true)     // sh_offset
  odv.setUint32(addedOff + 20, payload.length, true) // sh_size
  odv.setUint32(addedOff + 24, 0, true)              // sh_link
  odv.setUint32(addedOff + 28, 0, true)              // sh_info
  odv.setUint32(addedOff + 32, 4, true)              // sh_addralign
  odv.setUint32(addedOff + 36, 0, true)              // sh_entsize
  return out
}

/**
 * Compiles & links a Metalio E-Ink 4 Plus (ESP32-S31, RISC-V `ilp32f`, `ET_DYN`) ELF app.
 *
 * @param {WebAssembly.Module} llvmModule compiled `llvm.wasm` (clang + ld.lld)
 * @param {{ source?: string, iconPbm?: Uint8Array | string, extraFiles?: Record<string, Uint8Array | string> }} opts
 */
export function compileMetalioElf(llvmModule, opts = {}) {
  const t0 = performance.now()
  const source = (opts.source && String(opts.source).trim().length > 0)
    ? String(opts.source)
    : METALIO_STARTER_SOURCE
  const iconXzic = opts.iconPbm ? parsePbmToXzic(opts.iconPbm) : buildDefaultIconXzic()

  const fs = new MemFS()
  fs.mkdirp("/sdk")
  fs.mkdirp("/common")
  fs.mkdirp("/app")
  fs.mkdirp("/out")

  const enc = new TextEncoder()
  for (const [path, text] of Object.entries(METALIO_SDK_FILES)) {
    fs.put(path, enc.encode(text))
  }
  if (opts.extraFiles) {
    for (const [name, content] of Object.entries(opts.extraFiles)) {
      const clean = String(name).replace(/^\/+/, "")
      const full = `/app/${clean}`
      const parent = full.slice(0, full.lastIndexOf("/"))
      if (parent) fs.mkdirp(parent)
      fs.put(full, content instanceof Uint8Array ? content : enc.encode(String(content)))
    }
  }
  fs.put("/app/main.c", enc.encode(source))

  const cc = runWasi(llvmModule, fs, [
    "clang", "-cc1",
    "-triple", "riscv32-unknown-unknown-elf",
    "-emit-obj",
    "-target-feature", "+m,+a,+f,+c,+zicsr,+zifencei",
    "-target-abi", "ilp32f",
    "-mrelocation-model", "pic",
    "-pic-level", "2",
    "-ffreestanding",
    "-fvisibility=hidden",
    "-fdata-sections",
    "-ffunction-sections",
    "-Os",
    "-I/sdk", "-I/common", "-I/app",
    "-o", "/out/main.o",
    "/app/main.c",
  ], { PWD: "/" })
  const t1 = performance.now()
  if (cc.code !== 0) {
    return {
      ok: false,
      stage: "compile",
      compileMs: Math.round(t1 - t0),
      linkMs: 0,
      totalMs: Math.round(t1 - t0),
      error: (cc.stderr || cc.trap || `clang exited with code ${cc.code}`).slice(0, 4000),
    }
  }
  if (!fs.get("/out/main.o")) {
    return {
      ok: false,
      stage: "compile",
      compileMs: Math.round(t1 - t0),
      linkMs: 0,
      totalMs: Math.round(t1 - t0),
      error: "clang produced no object file",
    }
  }

  const ld = runWasi(llvmModule, fs, [
    "ld.lld",
    "-shared",
    "--gc-sections",
    "-e", "app_main",
    "--strip-all",
    "-o", "/out/app.elf",
    "/out/main.o",
  ], { PWD: "/" })
  const t2 = performance.now()
  if (ld.code !== 0) {
    return {
      ok: false,
      stage: "link",
      compileMs: Math.round(t1 - t0),
      linkMs: Math.round(t2 - t1),
      totalMs: Math.round(t2 - t0),
      error: (ld.stderr || ld.trap || `ld.lld exited with code ${ld.code}`).slice(0, 4000),
    }
  }
  const rawElf = fs.get("/out/app.elf")
  if (!rawElf) {
    return {
      ok: false,
      stage: "link",
      compileMs: Math.round(t1 - t0),
      linkMs: Math.round(t2 - t1),
      totalMs: Math.round(t2 - t0),
      error: "ld.lld produced no ELF output",
    }
  }

  const check = validateMetalioElf(rawElf)
  if (!check.ok) {
    return {
      ok: false,
      stage: "validate",
      compileMs: Math.round(t1 - t0),
      linkMs: Math.round(t2 - t1),
      totalMs: Math.round(performance.now() - t0),
      error: check.error,
    }
  }

  const finalElf = addElfSection(rawElf, ".xz.app.icon", iconXzic)
  const elfSha256 = hex(sha256(finalElf))
  const t3 = performance.now()
  return {
    ok: true,
    elf: finalElf,
    elfSha256,
    bytes: finalElf.length,
    iconXzic,
    compileMs: Math.round(t1 - t0),
    linkMs: Math.round(t2 - t1),
    totalMs: Math.round(t3 - t0),
    undefinedSymbols: check.undefinedSymbols,
  }
}
