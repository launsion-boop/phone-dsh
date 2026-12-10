// SPDX-License-Identifier: MIT
// Shared hardware avatar component for Discover, Bluetooth Devices, and Device Bots.
//
// Official marks & attributions:
// - XiaoZhi Link: official `xiaozhi.me/home-favicon.svg` (78/xiaozhi-esp32, MIT).
// - TONO: official `tonocard.com` responsive wordmark (Tono).
// - Android Bugdroid / Bluetooth / Espressif: official brand vector silhouettes.
// - Monogram fallback: Space Grotesk Bold (SIL Open Font License 1.1).

import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

enum HardwareAvatarBrand: String, Equatable, Hashable {
    case xiaozhiLink
    case androidTV
    case tono
    case espressif
    case bluetooth
    case computer
    case sshHost
    /// Fixed default hardware mark when an external device does not provide a protocol logo.
    case defaultDevice
    case monogram
}

struct HardwareAvatarSpec: Equatable, Hashable {
    let brand: HardwareAvatarBrand
    let label: String
    let monogram: String
    let seedKey: String

    static func forDiscoverDevice(_ device: DiscoverDevice) -> HardwareAvatarSpec {
        switch device {
        case .xiaozhiLink:
            return HardwareAvatarSpec(brand: .xiaozhiLink, label: "小智Link", monogram: "XZ", seedKey: "discover:xiaozhi")
        case .androidTV:
            return HardwareAvatarSpec(brand: .androidTV, label: "Android TV", monogram: "TV", seedKey: "discover:androidtv")
        case .metalioEInk:
            return HardwareAvatarSpec(brand: .espressif, label: "Metalio", monogram: "MT", seedKey: "discover:metalio")
        case .bluetoothPeripherals:
            return HardwareAvatarSpec(brand: .bluetooth, label: "Bluetooth", monogram: "BT", seedKey: "discover:bluetooth")
        case .computer:
            return HardwareAvatarSpec(brand: .computer, label: "Computer", monogram: "PC", seedKey: "discover:computer")
        case .sshHost:
            return HardwareAvatarSpec(brand: .sshHost, label: "SSH", monogram: ">_", seedKey: "discover:ssh")
        }
    }

    static func forDevice(name: String, deviceKey: String? = nil) -> HardwareAvatarSpec {
        let key = (deviceKey ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmedName.lowercased()

        if key.hasPrefix("xiaozhi:") ||
            key.hasPrefix("tonolink:") ||
            lower.hasPrefix("phoneagent") ||
            lower.contains("xiaozhi") ||
            trimmedName.contains("小智") {
            return HardwareAvatarSpec(brand: .xiaozhiLink, label: trimmedName.isEmpty ? "小智Link" : trimmedName, monogram: "XZ", seedKey: key.isEmpty ? lower : key)
        }
        if key.hasPrefix("adb:") ||
            lower.contains("android tv") ||
            lower.contains("androidtv") ||
            lower.contains("android_tv") ||
            trimmedName.contains("电视") {
            return HardwareAvatarSpec(brand: .androidTV, label: trimmedName.isEmpty ? "Android TV" : trimmedName, monogram: "TV", seedKey: key.isEmpty ? lower : key)
        }
        if lower.hasPrefix("tono") || lower.contains("tonocard") || lower.contains("tonoband") {
            return HardwareAvatarSpec(brand: .tono, label: trimmedName, monogram: "TN", seedKey: key.isEmpty ? lower : key)
        }
        if lower.contains("mosaico") ||
            lower.contains("esp32") ||
            lower.contains("esp-") ||
            lower.contains("espressif") {
            return HardwareAvatarSpec(brand: .espressif, label: trimmedName, monogram: "ES", seedKey: key.isEmpty ? lower : key)
        }
        // Any external device without a matched official or protocol-supplied logo
        // uses the single fixed default hardware mark.
        return HardwareAvatarSpec(
            brand: .defaultDevice,
            label: trimmedName.isEmpty ? "Device" : trimmedName,
            monogram: trimmedName.isEmpty ? "HW" : extractMonogram(trimmedName),
            seedKey: key.isEmpty ? (lower.isEmpty ? "default-device" : lower) : key
        )
    }

    #if !PDSH_PROBE_HOSTLESS_TESTS
    @MainActor
    static func forBot(botID: String, botName: String) -> HardwareAvatarSpec? {
        let registry = DeviceBotRegistry.shared
        if let boardName = registry.boardName(forBot: botID) {
            return forDevice(name: boardName, deviceKey: "tonolink:\(boardName)")
        }
        if let device = registry.device(forBot: botID) {
            let key = registry.deviceID(forBot: botID) ?? device.linkDeviceID
            return forDevice(name: device.name.isEmpty ? botName : device.name, deviceKey: key)
        }
        if let key = registry.deviceID(forBot: botID), !key.isEmpty {
            return forDevice(name: botName, deviceKey: key)
        }
        return nil
    }
    #else
    @MainActor
    static func forBot(botID: String, botName: String) -> HardwareAvatarSpec? { nil }
    #endif

    static func extractMonogram(_ rawName: String) -> String {
        let cleaned = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let firstChar = cleaned.first else { return "HW" }

        if isCJK(firstChar) {
            let cjk = String(cleaned.filter(isCJK))
            return cjk.count >= 2 ? String(cjk.prefix(2)) : cjk
        }

        let separators = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "-_/.:"))
        let tokens = cleaned.components(separatedBy: separators).filter { !$0.isEmpty }
        if tokens.count >= 2,
           let c1 = tokens[0].first,
           let c2 = tokens[1].first {
            return "\(String(c1).uppercased())\(String(c2).uppercased())"
        }

        let token = tokens.first ?? cleaned
        let uppers = token.enumerated().compactMap { idx, ch -> Character? in
            (idx == 0 || ch.isUppercase) ? ch : nil
        }
        if uppers.count >= 2 {
            return "\(String(uppers[0]).uppercased())\(String(uppers[1]).uppercased())"
        }

        let alnum = String(token.filter { $0.isLetter || $0.isNumber })
        if alnum.count >= 2 { return String(alnum.prefix(2)).uppercased() }
        if alnum.count == 1 { return alnum.uppercased() }
        return "HW"
    }

    private static func isCJK(_ ch: Character) -> Bool {
        guard let scalar = ch.unicodeScalars.first else { return false }
        let v = scalar.value
        return (0x4E00...0x9FFF).contains(v) || (0x3400...0x4DBF).contains(v)
    }
}

private struct MonogramPalette {
    let top: Color
    let bottom: Color
    let border: Color
}

// Every gradient stop keeps white monogram text at >= 4.5:1 (WCAG AA body text), so the
// avatar stays legible when it shrinks to list size. Mirrors HardwareAvatar.kt.
private let monogramPalettes: [MonogramPalette] = [
    MonogramPalette(top: Color(red: 0.145, green: 0.388, blue: 0.922), bottom: Color(red: 0.114, green: 0.306, blue: 0.847), border: Color(red: 0.576, green: 0.773, blue: 0.992).opacity(0.28)),
    MonogramPalette(top: Color(red: 0.059, green: 0.463, blue: 0.431), bottom: Color(red: 0.067, green: 0.369, blue: 0.349), border: Color(red: 0.369, green: 0.918, blue: 0.831).opacity(0.28)),
    MonogramPalette(top: Color(red: 0.486, green: 0.227, blue: 0.929), bottom: Color(red: 0.357, green: 0.129, blue: 0.714), border: Color(red: 0.769, green: 0.710, blue: 0.992).opacity(0.28)),
    MonogramPalette(top: Color(red: 0.706, green: 0.325, blue: 0.035), bottom: Color(red: 0.573, green: 0.251, blue: 0.055), border: Color(red: 0.988, green: 0.827, blue: 0.302).opacity(0.28)),
    MonogramPalette(top: Color(red: 0.882, green: 0.114, blue: 0.282), bottom: Color(red: 0.745, green: 0.071, blue: 0.235), border: Color(red: 0.992, green: 0.643, blue: 0.686).opacity(0.28)),
    MonogramPalette(top: Color(red: 0.012, green: 0.412, blue: 0.631), bottom: Color(red: 0.027, green: 0.349, blue: 0.522), border: Color(red: 0.490, green: 0.827, blue: 0.988).opacity(0.28)),
    MonogramPalette(top: Color(red: 0.016, green: 0.471, blue: 0.341), bottom: Color(red: 0.024, green: 0.373, blue: 0.275), border: Color(red: 0.431, green: 0.906, blue: 0.718).opacity(0.28)),
    MonogramPalette(top: Color(red: 0.200, green: 0.255, blue: 0.333), bottom: Color(red: 0.118, green: 0.161, blue: 0.231), border: Color(red: 0.580, green: 0.639, blue: 0.722).opacity(0.28)),
]

private func hardwarePalette(for seed: String) -> MonogramPalette {
    var hash: UInt64 = 2166136261
    for scalar in seed.unicodeScalars {
        hash = (hash ^ UInt64(scalar.value)) &* 16777619
    }
    return monogramPalettes[Int(hash % UInt64(monogramPalettes.count))]
}

struct HardwareAvatarView: View {
    let spec: HardwareAvatarSpec
    let size: CGFloat
    var circular: Bool = false
    @Environment(\.colorScheme) private var colorScheme

    private var isDark: Bool { colorScheme == .dark }
    private var cornerRadius: CGFloat { circular ? size / 2 : size * 0.24 }

    var body: some View {
        ZStack {
            switch spec.brand {
            case .xiaozhiLink:
                xiaoZhiMark
            case .tono:
                tonoOfficialMark
            case .androidTV:
                officialAssetMark(
                    assetName: "HardwareAndroidMark",
                    fallbackSymbol: "tv",
                    // Light mode uses a darker Android green so the glyph keeps >= 4.5:1 on the pale tile.
                    tint: isDark ? Color(red: 0.239, green: 0.863, blue: 0.518) : Color(red: 0.082, green: 0.502, blue: 0.239),
                    bg: isDark ? Color(red: 0.075, green: 0.149, blue: 0.106) : Color(red: 0.929, green: 0.992, blue: 0.953),
                    border: isDark ? Color(red: 0.239, green: 0.863, blue: 0.518).opacity(0.22) : Color(red: 0.086, green: 0.639, blue: 0.290).opacity(0.18),
                    scale: 0.60
                )
            case .espressif:
                officialAssetMark(
                    assetName: "HardwareEspressifMark",
                    fallbackSymbol: "cpu",
                    tint: Color(red: 0.906, green: 0.208, blue: 0.173),
                    bg: isDark ? Color(red: 0.169, green: 0.078, blue: 0.078) : Color(red: 1.0, green: 0.945, blue: 0.941),
                    border: isDark ? Color(red: 0.906, green: 0.208, blue: 0.173).opacity(0.22) : Color(red: 0.863, green: 0.149, blue: 0.149).opacity(0.18),
                    scale: 0.58
                )
            case .bluetooth:
                officialAssetMark(
                    assetName: "HardwareBluetoothMark",
                    fallbackSymbol: "dot.radiowaves.left.and.right",
                    tint: Color(red: 0.0, green: 0.510, blue: 0.988),
                    bg: isDark ? Color(red: 0.067, green: 0.133, blue: 0.220) : Color(red: 0.929, green: 0.961, blue: 1.0),
                    border: isDark ? Color(red: 0.0, green: 0.510, blue: 0.988).opacity(0.22) : Color(red: 0.0, green: 0.510, blue: 0.988).opacity(0.16),
                    scale: 0.56
                )
            case .computer:
                symbolMark(
                    symbol: "desktopcomputer",
                    tint: isDark ? Color(red: 0.204, green: 0.827, blue: 0.600) : Color(red: 0.020, green: 0.588, blue: 0.412),
                    bg: isDark ? Color(red: 0.071, green: 0.161, blue: 0.133) : Color(red: 0.925, green: 0.992, blue: 0.961),
                    border: isDark ? Color(red: 0.063, green: 0.725, blue: 0.506).opacity(0.22) : Color(red: 0.020, green: 0.588, blue: 0.412).opacity(0.18)
                )
            case .sshHost:
                symbolMark(
                    symbol: "terminal",
                    tint: Color(red: 0.431, green: 0.906, blue: 0.718),
                    bg: Color(red: 0.094, green: 0.110, blue: 0.141),
                    border: Color(red: 0.176, green: 0.200, blue: 0.259)
                )
            case .defaultDevice:
                defaultDeviceMark
            case .monogram:
                monogramMark
            }
        }
        .frame(width: size, height: size)
        .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
        .accessibilityHidden(true)
    }

    private var defaultDeviceMark: some View {
        let bg = isDark
            ? Color(red: 0x1D / 255, green: 0x22 / 255, blue: 0x2B / 255)
            : Color(red: 0xF1 / 255, green: 0xF4 / 255, blue: 0xF8 / 255)
        let border = isDark
            ? Color.white.opacity(0.18)
            : Color(red: 0x11 / 255, green: 0x18 / 255, blue: 0x27 / 255).opacity(0.09)
        let ink = isDark
            ? Color(red: 0xE5 / 255, green: 0xEA / 255, blue: 0xF2 / 255)
            : Color(red: 0x2B / 255, green: 0x34 / 255, blue: 0x42 / 255)
        return symbolMark(symbol: "cpu", tint: ink, bg: bg, border: border)
    }

    private var xiaoZhiMark: some View {
        let bg = isDark ? Color(red: 0.055, green: 0.137, blue: 0.200) : Color(red: 0.961, green: 0.984, blue: 1.0)
        let border = isDark ? Color(red: 0.098, green: 0.776, blue: 0.910).opacity(0.25) : Color(red: 0.078, green: 0.596, blue: 1.0).opacity(0.20)
        return ZStack {
            bg
            Canvas { context, canvasSize in
                let s = min(canvasSize.width, canvasSize.height) / 512.0
                let gradient = Gradient(stops: [
                    .init(color: Color(red: 0.098, green: 0.776, blue: 0.910), location: 0.0),
                    .init(color: Color(red: 0.078, green: 0.596, blue: 1.0), location: 0.48),
                    .init(color: Color(red: 0.090, green: 0.376, blue: 1.0), location: 1.0),
                ])
                let shading = GraphicsContext.Shading.linearGradient(
                    gradient,
                    startPoint: CGPoint(x: 91 * s, y: 361 * s),
                    endPoint: CGPoint(x: 407 * s, y: 135 * s)
                )

                var stem = Path()
                stem.move(to: CGPoint(x: 256 * s, y: 160 * s))
                stem.addLine(to: CGPoint(x: 256 * s, y: 118 * s))
                context.stroke(stem, with: shading, style: StrokeStyle(lineWidth: 30 * s, lineCap: .round))

                let ball = Path(ellipseIn: CGRect(x: (256 - 37) * s, y: (100 - 37) * s, width: 74 * s, height: 74 * s))
                context.fill(ball, with: shading)

                var bubble = Path()
                bubble.move(to: CGPoint(x: 168 * s, y: 160 * s))
                bubble.addLine(to: CGPoint(x: 344 * s, y: 160 * s))
                bubble.addCurve(to: CGPoint(x: 449 * s, y: 265 * s), control1: CGPoint(x: 402 * s, y: 160 * s), control2: CGPoint(x: 449 * s, y: 207 * s))
                bubble.addCurve(to: CGPoint(x: 344 * s, y: 370 * s), control1: CGPoint(x: 449 * s, y: 323 * s), control2: CGPoint(x: 402 * s, y: 370 * s))
                bubble.addLine(to: CGPoint(x: 305 * s, y: 370 * s))
                bubble.addLine(to: CGPoint(x: 250 * s, y: 420 * s))
                bubble.addLine(to: CGPoint(x: 243 * s, y: 370 * s))
                bubble.addLine(to: CGPoint(x: 168 * s, y: 370 * s))
                bubble.addCurve(to: CGPoint(x: 63 * s, y: 265 * s), control1: CGPoint(x: 110 * s, y: 370 * s), control2: CGPoint(x: 63 * s, y: 323 * s))
                bubble.addCurve(to: CGPoint(x: 168 * s, y: 160 * s), control1: CGPoint(x: 63 * s, y: 207 * s), control2: CGPoint(x: 110 * s, y: 160 * s))
                bubble.closeSubpath()

                context.fill(bubble, with: .color(.white))
                context.stroke(bubble, with: shading, style: StrokeStyle(lineWidth: 34 * s, lineCap: .round, lineJoin: .round))

                let leftEye = Path(roundedRect: CGRect(x: 181 * s, y: 229 * s, width: 36 * s, height: 67 * s), cornerRadius: 18 * s)
                let rightEye = Path(roundedRect: CGRect(x: 295 * s, y: 229 * s, width: 36 * s, height: 67 * s), cornerRadius: 18 * s)
                context.fill(leftEye, with: shading)
                context.fill(rightEye, with: shading)
            }
        }
        .overlay(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous).strokeBorder(border, lineWidth: 0.75))
    }

    private var tonoOfficialMark: some View {
        ZStack {
            Color(red: 0.031, green: 0.031, blue: 0.043)
            Canvas { context, canvasSize in
                let s = min(canvasSize.width, canvasSize.height) / 1024.0
                let yOff = 256.0 * s
                let gradient = Gradient(stops: [
                    .init(color: Color(red: 0.973, green: 0.933, blue: 0.384), location: 0.0),
                    .init(color: Color(red: 0.184, green: 0.882, blue: 0.741), location: 0.24),
                    .init(color: Color(red: 0.247, green: 0.514, blue: 1.0), location: 0.52),
                    .init(color: Color(red: 1.0, green: 0.282, blue: 0.498), location: 0.76),
                    .init(color: Color(red: 0.569, green: 0.298, blue: 1.0), location: 1.0),
                ])
                let shading = GraphicsContext.Shading.linearGradient(
                    gradient,
                    startPoint: CGPoint(x: 60 * s, y: yOff + 380 * s),
                    endPoint: CGPoint(x: 940 * s, y: yOff + 120 * s)
                )
                let style = StrokeStyle(lineWidth: 48 * s, lineCap: .round, lineJoin: .round)

                var strokes = Path()
                // T
                strokes.move(to: CGPoint(x: 78 * s, y: yOff + 150 * s))
                strokes.addLine(to: CGPoint(x: 262 * s, y: yOff + 150 * s))
                strokes.move(to: CGPoint(x: 170 * s, y: yOff + 150 * s))
                strokes.addLine(to: CGPoint(x: 170 * s, y: yOff + 366 * s))
                // O1
                strokes.addRoundedRect(in: CGRect(x: 300 * s, y: yOff + 146 * s, width: 166 * s, height: 222 * s), cornerSize: CGSize(width: 66 * s, height: 66 * s))
                // N
                strokes.move(to: CGPoint(x: 532 * s, y: yOff + 366 * s))
                strokes.addLine(to: CGPoint(x: 532 * s, y: yOff + 146 * s))
                strokes.addLine(to: CGPoint(x: 706 * s, y: yOff + 366 * s))
                strokes.addLine(to: CGPoint(x: 706 * s, y: yOff + 146 * s))
                // O2
                strokes.addRoundedRect(in: CGRect(x: 776 * s, y: yOff + 146 * s, width: 166 * s, height: 222 * s), cornerSize: CGSize(width: 66 * s, height: 66 * s))

                context.stroke(strokes, with: shading, style: style)
            }
        }
        .overlay(
            RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                .strokeBorder(Color(red: 0.157, green: 0.169, blue: 0.212), lineWidth: 0.75)
        )
    }

    private func officialAssetMark(
        assetName: String,
        fallbackSymbol: String,
        tint: Color,
        bg: Color,
        border: Color,
        scale: CGFloat
    ) -> some View {
        ZStack {
            bg
            #if canImport(UIKit)
            if UIImage(named: assetName) != nil {
                Image(assetName)
                    .renderingMode(.template)
                    .resizable()
                    .scaledToFit()
                    .frame(width: size * scale, height: size * scale)
                    .foregroundStyle(tint)
            } else {
                Image(systemName: fallbackSymbol)
                    .font(.system(size: size * 0.46, weight: .semibold))
                    .foregroundStyle(tint)
            }
            #else
            Image(systemName: fallbackSymbol)
                .font(.system(size: size * 0.46, weight: .semibold))
                .foregroundStyle(tint)
            #endif
        }
        .overlay(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous).strokeBorder(border, lineWidth: 0.75))
    }

    private func symbolMark(symbol: String, tint: Color, bg: Color, border: Color) -> some View {
        ZStack {
            bg
            Image(systemName: symbol)
                .font(.system(size: size * 0.46, weight: .semibold))
                .foregroundStyle(tint)
        }
        .overlay(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous).strokeBorder(border, lineWidth: 0.75))
    }

    private var monogramMark: some View {
        let palette = hardwarePalette(for: spec.seedKey)
        let fontSize = size * (spec.monogram.count >= 2 ? 0.39 : 0.46)
        return ZStack {
            LinearGradient(colors: [palette.top, palette.bottom], startPoint: .topLeading, endPoint: .bottomTrailing)
            Text(spec.monogram)
                .font(.custom("SpaceGrotesk-Bold", size: fontSize))
                .tracking(-0.4)
                .foregroundStyle(.white)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
        }
        .overlay(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous).strokeBorder(palette.border, lineWidth: 0.75))
    }
}
