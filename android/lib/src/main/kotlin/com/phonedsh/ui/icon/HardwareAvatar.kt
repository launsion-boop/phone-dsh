// Shared hardware avatar component for Discover, Bluetooth Devices, and Device Bots.
// SPDX-License-Identifier: MIT
//
// Official marks & attributions:
// - XiaoZhi Link: official home-favicon.svg mark (78/xiaozhi-esp32, MIT).
// - TONO: official TONO responsive wordmark.
// - Android Bugdroid / Bluetooth / Espressif: official brand vector silhouettes.
// - Monogram fallback: Space Grotesk Bold (SIL Open Font License 1.1).
package com.phonedsh.ui.icon

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.lib.R
import com.phonedsh.ui.page.DiscoverDevice
import com.phonedsh.ui.theme.LocalUiDarkTheme

/**
 * Host-supplied resolver mapping a Bot's `(botId, botName)` to its dedicated
 * [HardwareAvatarSpec] when the Bot is bound to a hardware device (`DeviceBotRegistry`).
 * Regular non-hardware Bots return `null` and keep their fish avatar.
 */
public val LocalBotHardwareAvatarResolver: ProvidableCompositionLocal<(botId: String, botName: String) -> HardwareAvatarSpec?> =
    staticCompositionLocalOf { { _, _ -> null } }

/** Resolved visual brand for a hardware avatar. */
public enum class HardwareAvatarBrand {
    XIAOZHI_LINK,
    ANDROID_TV,
    TONO,
    ESPRESSIF,
    BLUETOOTH,
    COMPUTER,
    SSH_HOST,
    /** Fixed default hardware mark when an external device does not provide a protocol logo. */
    DEFAULT_DEVICE,
    MONOGRAM,
}

/**
 * Deterministic visual specification for a hardware avatar across Discover,
 * Bluetooth Devices, and Device Bots (drawer, chat header, empty state, info).
 */
@Immutable
public data class HardwareAvatarSpec(
    public val brand: HardwareAvatarBrand,
    public val label: String,
    public val monogram: String = "",
    public val seedKey: String = "",
) {
    public companion object {
        /** Maps a Discover device tile to its official hardware logo spec. */
        public fun forDiscoverDevice(device: DiscoverDevice): HardwareAvatarSpec = when (device) {
            DiscoverDevice.XIAOZHI_LINK -> HardwareAvatarSpec(HardwareAvatarBrand.XIAOZHI_LINK, "小智Link", "XZ", "discover:xiaozhi")
            DiscoverDevice.METALIO_EINK -> HardwareAvatarSpec(HardwareAvatarBrand.MONOGRAM, "Metalio", "M", "discover:metalio")
            DiscoverDevice.ANDROID_TV -> HardwareAvatarSpec(HardwareAvatarBrand.ANDROID_TV, "Android TV", "TV", "discover:androidtv")
            DiscoverDevice.BLUETOOTH_PERIPHERALS -> HardwareAvatarSpec(HardwareAvatarBrand.BLUETOOTH, "Bluetooth", "BT", "discover:bluetooth")
            DiscoverDevice.COMPUTER -> HardwareAvatarSpec(HardwareAvatarBrand.COMPUTER, "Computer", "PC", "discover:computer")
            DiscoverDevice.SSH_HOST -> HardwareAvatarSpec(HardwareAvatarBrand.SSH_HOST, "SSH", ">_", "discover:ssh")
        }

        /**
         * Resolves a hardware avatar for a Bluetooth/LAN/Link device by its
         * optional bound [deviceKey] and display [name].
         */
        public fun forDevice(
            name: String,
            deviceKey: String? = null,
        ): HardwareAvatarSpec {
            val key = deviceKey?.trim()?.lowercase().orEmpty()
            val trimmedName = name.trim()
            val lower = trimmedName.lowercase()

            if (key.startsWith("xiaozhi:") ||
                key.startsWith("tonolink:") ||
                lower.startsWith("phoneagent") ||
                lower.contains("xiaozhi") ||
                trimmedName.contains("小智")
            ) {
                return HardwareAvatarSpec(HardwareAvatarBrand.XIAOZHI_LINK, trimmedName.ifEmpty { "小智Link" }, "XZ", key.ifEmpty { lower })
            }
            if (key.startsWith("adb:") ||
                lower.contains("android tv") ||
                lower.contains("androidtv") ||
                lower.contains("android_tv") ||
                trimmedName.contains("电视")
            ) {
                return HardwareAvatarSpec(HardwareAvatarBrand.ANDROID_TV, trimmedName.ifEmpty { "Android TV" }, "TV", key.ifEmpty { lower })
            }
            if (key == "metalio" || key.startsWith("metalio:") || lower.contains("metalio")) {
                return HardwareAvatarSpec(HardwareAvatarBrand.MONOGRAM, trimmedName.ifEmpty { "Metalio" }, "M", key.ifEmpty { "discover:metalio" })
            }
            if (lower.startsWith("tono") || lower.contains("tonocard") || lower.contains("tonoband")) {
                return HardwareAvatarSpec(HardwareAvatarBrand.TONO, trimmedName, "TN", key.ifEmpty { lower })
            }
            if (lower.contains("mosaico") ||
                lower.contains("esp32") ||
                lower.contains("esp-") ||
                lower.contains("espressif")
            ) {
                return HardwareAvatarSpec(HardwareAvatarBrand.ESPRESSIF, trimmedName, "ES", key.ifEmpty { lower })
            }
            // Any external device without a matched official or protocol-supplied logo
            // uses the single fixed default hardware mark.
            return HardwareAvatarSpec(
                brand = HardwareAvatarBrand.DEFAULT_DEVICE,
                label = trimmedName.ifEmpty { "Device" },
                monogram = if (trimmedName.isEmpty()) "HW" else extractMonogram(trimmedName),
                seedKey = key.ifEmpty { lower.ifEmpty { "default-device" } },
            )
        }

        /**
         * Resolves a hardware avatar for a Device Bot (`deviceKey != null`).
         * Regular non-hardware Bots return `null` so they keep their fish avatar.
         */
        public fun forBot(botName: String, deviceKey: String?): HardwareAvatarSpec? {
            if (deviceKey.isNullOrBlank()) return null
            return forDevice(name = botName, deviceKey = deviceKey)
        }

        /** Extracts a crisp 2-char monogram from a hardware name for Space Grotesk Bold badges. */
        internal fun extractMonogram(rawName: String): String {
            val cleaned = rawName.trim()
            if (cleaned.isEmpty()) return "HW"

            // If predominantly CJK (starts with CJK ideograph), take the first 2 CJK chars.
            val firstChar = cleaned.first()
            if (isCjk(firstChar)) {
                val cjkChars = cleaned.filter { isCjk(it) }
                return if (cjkChars.length >= 2) cjkChars.substring(0, 2) else cjkChars
            }

            // Split on whitespace / punctuation (- _ / . :)
            val tokens = cleaned.split(Regex("[\\s\\-_/.:]+")).filter { it.isNotEmpty() }
            if (tokens.size >= 2) {
                val first = tokens[0].first().uppercaseChar()
                val secondToken = tokens[1]
                // Prefer short model tag digits/letters like "A2" / "K2" / "4"
                val second = secondToken.first().uppercaseChar()
                return "$first$second"
            }

            // Single token: check for CamelCase transition (e.g. TonoCard -> TC, SmartLamp -> SL)
            val token = tokens.firstOrNull() ?: cleaned
            val uppers = token.filterIndexed { idx, c -> idx == 0 || c.isUpperCase() }
            if (uppers.length >= 2) {
                return "${uppers[0].uppercaseChar()}${uppers[1].uppercaseChar()}"
            }

            val alnum = token.filter { it.isLetterOrDigit() }
            return when {
                alnum.length >= 2 -> alnum.substring(0, 2).uppercase()
                alnum.length == 1 -> alnum.uppercase()
                else -> "HW"
            }
        }

        private fun isCjk(c: Char): Boolean {
            val code = c.code
            return (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF)
        }
    }
}

private val SpaceGroteskBoldFamily: FontFamily = FontFamily(
    Font(R.font.space_grotesk_bold, FontWeight.Bold),
)

private data class MonogramPalette(
    val bgTop: Color,
    val bgBottom: Color,
    val text: Color,
    val border: Color,
)

// Every gradient stop keeps white monogram text at >= 4.5:1 (WCAG AA body text), so the
// avatar stays legible when it shrinks to list size. Mirrors HardwareAvatar.swift.
private val MonogramPalettes: List<MonogramPalette> = listOf(
    MonogramPalette(Color(0xFF2563EB), Color(0xFF1D4ED8), Color.White, Color(0x4093C5FD)),
    MonogramPalette(Color(0xFF0F766E), Color(0xFF115E59), Color.White, Color(0x405EEAD4)),
    MonogramPalette(Color(0xFF7C3AED), Color(0xFF5B21B6), Color.White, Color(0x40C4B5FD)),
    MonogramPalette(Color(0xFFB45309), Color(0xFF92400E), Color.White, Color(0x40FCD34D)),
    MonogramPalette(Color(0xFFE11D48), Color(0xFFBE123C), Color.White, Color(0x40FDA4AF)),
    MonogramPalette(Color(0xFF0369A1), Color(0xFF075985), Color.White, Color(0x407DD3FC)),
    MonogramPalette(Color(0xFF047857), Color(0xFF065F46), Color.White, Color(0x406EE7B7)),
    MonogramPalette(Color(0xFF334155), Color(0xFF1E293B), Color.White, Color(0x4094A3B8)),
)

private fun paletteForSeed(seed: String): MonogramPalette {
    var hash = 2166136261L
    for (ch in seed) {
        hash = (hash xor ch.code.toLong()) * 16777619L
    }
    val idx = ((hash % MonogramPalettes.size) + MonogramPalettes.size).toInt() % MonogramPalettes.size
    return MonogramPalettes[idx]
}

/**
 * Renders the dedicated hardware avatar (official brand logo or Space Grotesk Bold
 * text-logo monogram) at [size]. Use [circular] = true when displayed inside circular
 * Bot avatar slots (drawer / chat header / info) and false for rounded-square Discover tiles.
 */
@Composable
public fun HardwareAvatar(
    spec: HardwareAvatarSpec,
    size: Dp,
    modifier: Modifier = Modifier,
    circular: Boolean = false,
) {
    val dark = LocalUiDarkTheme.current
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .testTag("pdsh.hardware.avatar.${spec.brand.name.lowercase()}"),
        contentAlignment = Alignment.Center,
    ) {
        when (spec.brand) {
            HardwareAvatarBrand.XIAOZHI_LINK -> XiaoZhiOfficialMark(dark = dark, circular = circular, size = size)
            HardwareAvatarBrand.TONO -> TonoOfficialMark(circular = circular, size = size)
            HardwareAvatarBrand.ANDROID_TV -> OfficialVectorBadge(
                pathData = ANDROID_BUGDROID_PATH,
                // Light mode uses a darker Android green so the glyph keeps >= 4.5:1 on the pale tile.
                tint = if (dark) Color(0xFF3DDC84) else Color(0xFF15803D),
                bg = if (dark) Color(0xFF13261B) else Color(0xFFEDFDF3),
                border = if (dark) Color(0x333DDC84) else Color(0x2816A34A),
                iconFraction = 0.60f,
                circular = circular,
                size = size,
            )
            HardwareAvatarBrand.ESPRESSIF -> OfficialVectorBadge(
                pathData = ESPRESSIF_PATH,
                tint = Color(0xFFE7352C),
                bg = if (dark) Color(0xFF2B1414) else Color(0xFFFFF1F0),
                border = if (dark) Color(0x33E7352C) else Color(0x28DC2626),
                iconFraction = 0.58f,
                circular = circular,
                size = size,
            )
            HardwareAvatarBrand.BLUETOOTH -> OfficialVectorBadge(
                pathData = BLUETOOTH_PATH,
                tint = Color(0xFF0082FC),
                bg = if (dark) Color(0xFF112238) else Color(0xFFEDF5FF),
                border = if (dark) Color(0x330082FC) else Color(0x260082FC),
                iconFraction = 0.56f,
                circular = circular,
                size = size,
            )
            HardwareAvatarBrand.COMPUTER -> ComputerHardwareBadge(dark = dark, circular = circular, size = size)
            HardwareAvatarBrand.SSH_HOST -> SshTerminalBadge(circular = circular, size = size)
            HardwareAvatarBrand.DEFAULT_DEVICE -> DefaultHardwareDeviceBadge(dark = dark, circular = circular, size = size)
            HardwareAvatarBrand.MONOGRAM -> SpaceGroteskMonogramBadge(
                monogram = spec.monogram,
                seedKey = spec.seedKey,
                circular = circular,
                size = size,
            )
        }
    }
}

@Composable
private fun XiaoZhiOfficialMark(dark: Boolean, circular: Boolean, size: Dp) {
    val bg = if (dark) Color(0xFF0E2333) else Color(0xFFF5FBFF)
    val border = if (dark) Color(0x3819C6E8) else Color(0x2E1498FF)
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .border(0.75.dp, border, shape),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val s = this.size.minDimension / 512f
            val grad = Brush.linearGradient(
                colorStops = arrayOf(
                    0f to Color(0xFF19C6E8),
                    0.48f to Color(0xFF1498FF),
                    1f to Color(0xFF1760FF),
                ),
                start = Offset(91f * s, 361f * s),
                end = Offset(407f * s, 135f * s),
            )
            // Antenna stem
            drawLine(
                brush = grad,
                start = Offset(256f * s, 160f * s),
                end = Offset(256f * s, 118f * s),
                strokeWidth = 30f * s,
                cap = StrokeCap.Round,
            )
            // Antenna ball
            drawCircle(
                brush = grad,
                radius = 37f * s,
                center = Offset(256f * s, 100f * s),
            )
            // Speech-bubble robot head (exact home-favicon.svg vector path)
            val bubble = Path().apply {
                moveTo(168f * s, 160f * s)
                lineTo(344f * s, 160f * s)
                cubicTo(402f * s, 160f * s, 449f * s, 207f * s, 449f * s, 265f * s)
                cubicTo(449f * s, 323f * s, 402f * s, 370f * s, 344f * s, 370f * s)
                lineTo(305f * s, 370f * s)
                lineTo(250f * s, 420f * s)
                lineTo(243f * s, 370f * s)
                lineTo(168f * s, 370f * s)
                cubicTo(110f * s, 370f * s, 63f * s, 323f * s, 63f * s, 265f * s)
                cubicTo(63f * s, 207f * s, 110f * s, 160f * s, 168f * s, 160f * s)
                close()
            }
            drawPath(path = bubble, color = Color.White)
            drawPath(
                path = bubble,
                brush = grad,
                style = Stroke(width = 34f * s, join = StrokeJoin.Round, cap = StrokeCap.Round),
            )
            // Twin pill eyes
            drawRoundRect(
                brush = grad,
                topLeft = Offset(181f * s, 229f * s),
                size = Size(36f * s, 67f * s),
                cornerRadius = CornerRadius(18f * s, 18f * s),
            )
            drawRoundRect(
                brush = grad,
                topLeft = Offset(295f * s, 229f * s),
                size = Size(36f * s, 67f * s),
                cornerRadius = CornerRadius(18f * s, 18f * s),
            )
        }
    }
}

@Composable
private fun TonoOfficialMark(circular: Boolean, size: Dp) {
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF08080B))
            .border(0.75.dp, Color(0xFF282B36), shape),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val s = this.size.minDimension / 1024f
            val yOff = 256f * s
            val spectrum = Brush.linearGradient(
                colorStops = arrayOf(
                    0f to Color(0xFFF8EE62),
                    0.24f to Color(0xFF2FE1BD),
                    0.52f to Color(0xFF3F83FF),
                    0.76f to Color(0xFFFF487F),
                    1f to Color(0xFF914CFF),
                ),
                start = Offset(60f * s, yOff + 380f * s),
                end = Offset(940f * s, yOff + 120f * s),
            )
            val stroke = Stroke(width = 48f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
            // T
            drawLine(spectrum, Offset(78f * s, yOff + 150f * s), Offset(262f * s, yOff + 150f * s), strokeWidth = 48f * s, cap = StrokeCap.Round)
            drawLine(spectrum, Offset(170f * s, yOff + 150f * s), Offset(170f * s, yOff + 366f * s), strokeWidth = 48f * s, cap = StrokeCap.Round)
            // O1
            drawRoundRect(
                brush = spectrum,
                topLeft = Offset(300f * s, yOff + 146f * s),
                size = Size(166f * s, 222f * s),
                cornerRadius = CornerRadius(66f * s, 66f * s),
                style = stroke,
            )
            // N
            drawLine(spectrum, Offset(532f * s, yOff + 366f * s), Offset(532f * s, yOff + 146f * s), strokeWidth = 48f * s, cap = StrokeCap.Round)
            drawLine(spectrum, Offset(706f * s, yOff + 146f * s), Offset(706f * s, yOff + 366f * s), strokeWidth = 48f * s, cap = StrokeCap.Round)
            drawLine(spectrum, Offset(532f * s, yOff + 146f * s), Offset(706f * s, yOff + 366f * s), strokeWidth = 48f * s, cap = StrokeCap.Round)
            // O2
            drawRoundRect(
                brush = spectrum,
                topLeft = Offset(776f * s, yOff + 146f * s),
                size = Size(166f * s, 222f * s),
                cornerRadius = CornerRadius(66f * s, 66f * s),
                style = stroke,
            )
        }
    }
}

@Composable
private fun OfficialVectorBadge(
    pathData: String,
    tint: Color,
    bg: Color,
    border: Color,
    iconFraction: Float,
    circular: Boolean,
    size: Dp,
) {
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    val vector = remember(pathData, tint) {
        ImageVector.Builder(
            name = "HardwareOfficialVector",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            addPath(
                pathData = PathParser().parsePathString(pathData).toNodes(),
                fill = SolidColor(tint),
            )
        }.build()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .border(0.75.dp, border, shape),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            imageVector = vector,
            contentDescription = null,
            modifier = Modifier.size((size.value * iconFraction).dp),
        )
    }
}

@Composable
private fun ComputerHardwareBadge(dark: Boolean, circular: Boolean, size: Dp) {
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    val bg = if (dark) Color(0xFF122922) else Color(0xFFECFDF5)
    val border = if (dark) Color(0x3310B981) else Color(0x28059669)
    val ink = if (dark) Color(0xFF34D399) else Color(0xFF059669)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .border(0.75.dp, border, shape),
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(
            icon = PdshIcon.DESKTOP_COMPUTER,
            size = (size.value * 0.54f).dp,
            tint = ink,
            contentDescription = null,
        )
    }
}

@Composable
private fun SshTerminalBadge(circular: Boolean, size: Dp) {
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF181C24))
            .border(0.75.dp, Color(0xFF2D3342), shape),
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(
            icon = PdshIcon.TERMINAL,
            size = (size.value * 0.54f).dp,
            tint = Color(0xFF6EE7B7),
            contentDescription = null,
        )
    }
}

@Composable
private fun DefaultHardwareDeviceBadge(dark: Boolean, circular: Boolean, size: Dp) {
    val bg = if (dark) Color(0xFF1D222B) else Color(0xFFF1F4F8)
    val border = if (dark) Color(0x2EFFFFFF) else Color(0x18111827)
    val ink = if (dark) Color(0xFFE5EAF2) else Color(0xFF2B3442)
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .border(width = 0.75.dp, color = border, shape = shape),
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(
            icon = PdshIcon.CPU,
            size = (size.value * 0.54f).dp,
            tint = ink,
            contentDescription = null,
        )
    }
}

@Composable
private fun SpaceGroteskMonogramBadge(
    monogram: String,
    seedKey: String,
    circular: Boolean,
    size: Dp,
) {
    val palette = remember(seedKey) { paletteForSeed(seedKey) }
    val shape = if (circular) CircleShape else RoundedCornerShape((size.value * 0.24f).dp)
    val fontSize = (size.value * if (monogram.length >= 2) 0.39f else 0.46f).sp
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.linearGradient(colors = listOf(palette.bgTop, palette.bgBottom)))
            .border(0.75.dp, palette.border, shape),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = monogram,
            style = TextStyle(
                fontFamily = SpaceGroteskBoldFamily,
                fontWeight = FontWeight.Bold,
                fontSize = fontSize,
                letterSpacing = (-0.4).sp,
                color = palette.text,
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
        )
    }
}

// Official Android Bugdroid silhouette (24x24 viewBox).
private const val ANDROID_BUGDROID_PATH: String =
    "M18.4395 5.5586c-.675 1.1664-1.352 2.3318-2.0274 3.498-.0366-.0155-.0742-.0286-.1113-.043" +
    "-1.8249-.6957-3.484-.8-4.42-.787-1.8551.0185-3.3544.4643-4.2597.8203-.084-.1494-1.7526-3.021" +
    "-2.0215-3.4864a1.1451 1.1451 0 0 0-.1406-.1914c-.3312-.364-.9054-.4859-1.379-.203-.475.282" +
    "-.7136.9361-.3886 1.5019 1.9466 3.3696-.0966-.2158 1.9473 3.3593.0172.031-.4946.2642-1.3926 1.0177" +
    "C2.8987 12.176.452 14.772 0 18.9902h24c-.119-1.1108-.3686-2.099-.7461-3.0683-.7438-1.9118" +
    "-1.8435-3.2928-2.7402-4.1836a12.1048 12.1048 0 0 0-2.1309-1.6875c.6594-1.122 1.312-2.2559" +
    " 1.9649-3.3848.2077-.3615.1886-.7956-.0079-1.1191a1.1001 1.1001 0 0 0-.8515-.5332" +
    "c-.5225-.0536-.9392.3128-1.0488.5449z" +
    "m-.0391 8.461c.3944.5926.324 1.3306-.1563 1.6503-.4799.3197-1.188.0985-1.582-.4941" +
    "-.3944-.5927-.324-1.3307.1563-1.6504.4727-.315 1.1812-.1086 1.582.4941z" +
    "M7.207 13.5273c.4803.3197.5506 1.0577.1563 1.6504-.394.5926-1.1038.8138-1.584.4941" +
    "-.48-.3197-.5503-1.0577-.1563-1.6504.4008-.6021 1.1087-.8106 1.584-.4941z"

// Official Espressif silhouette (24x24 viewBox).
private const val ESPRESSIF_PATH: String =
    "M12.926 19.324a7.6 7.6 0 00-2.983-6.754 7.44 7.44 0 00-3.828-1.554.697.697 0 01-.606-.731" +
    ".674.674 0 01.743-.617 8.97 8.97 0 018 9.805 7.828 7.828 0 01-.298 1.542l1.989.56" +
    "a11.039 11.039 0 001.714-.651 12.159 12.159 0 00.217-2.343A12.57 12.57 0 007.212 6.171" +
    "a5.53 5.53 0 00-2 0 4.354 4.354 0 00-2.16 1.337 4.274 4.274 0 001.909 6.856" +
    " 9.896 9.896 0 001.074.195 4.011 4.011 0 013.337 3.954 3.965 3.965 0 01-.64 2.16l1.371.88" +
    "a10.182 10.182 0 002.057.342 7.52 7.52 0 00.754-2.628" +
    "m.16 4.73A13.073 13.073 0 01.001 10.983 12.982 12.982 0 013.83 1.737l.743.697" +
    "a12.067 12.067 0 000 17.141 12.067 12.067 0 0017.141 0l.697.697a12.97 12.97 0 01-9.336 3.726" +
    "M24 10.993A10.993 10.993 0 0012.949 0c-.389 0-.766 0-1.143.057l-.252.732" +
    "a18.912 18.912 0 0111.588 11.576l.731-.263c0-.366.069-.732.069-1.143" +
    "m-1.269 5.165A17.53 17.53 0 007.818 1.27a11.119 11.119 0 00-2.457 1.77v1.635" +
    "A13.919 13.919 0 0119.268 18.57h1.634a11.713 11.713 0 001.771-2.446" +
    "M7.92 17.884a1.691 1.691 0 11-1.69-1.691 1.691 1.691 0 011.69 1.691"

// Official Bluetooth rune badge (24x24 viewBox).
private const val BLUETOOTH_PATH: String =
    "M12 0C6.76 0 3.1484 2.4895 3.1484 12S6.76 24 12 24c5.24 0 8.8516-2.4895 8.8516-12S17.24 0 12 0z" +
    "m-.7773 1.6816l6.2148 6.2149L13.334 12l4.1035 4.1035-6.2148 6.2149V14.125l-3.418 3.42" +
    "-1.2422-1.2442L10.8515 12l-4.289-4.3008 1.2422-1.2441 3.418 3.4199V1.6816z" +
    "m1.748 4.2442v3.9687l1.9844-1.9843-1.9844-1.9844z" +
    "m0 8.1816v3.9668l1.9844-1.9844-1.9844-1.9824Z"
