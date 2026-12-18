// PR22 native icon registry. Every mark is vector geometry, never text glyphs.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.icon

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Stable app icon identifiers. [sfSymbol] is the iOS system fallback; [sourceOwner] names a DSH asset when that view uses one. */
public enum class PdshIcon(
    public val sfSymbol: String,
    public val permissionOnly: Boolean = false,
    public val sourceOwner: String? = null,
    /** Explicit Swift font-weight variant when the owning view requests one. */
    public val sourceWeight: FontWeight? = null,
) {
    NEW_CHAT("square.and.pencil"),
    /** The drawer's full-width 新会话 capsule: a conversation bubble with a plus. */
    NEW_CHAT_PLUS("plus.bubble"),
    CLOCK("clock"),
    GEAR("gearshape"),
    FOLDER("folder"),
    SESSIONS("list.dash"),
    ARCHIVE("archivebox"),
    FOLDER_PLUS("folder.badge.plus"),
    CHEVRON_DOWN("chevron.down", sourceOwner = "Assets.xcassets/DSHChevronDown.imageset/DSHChevronDown.svg"),
    CHEVRON_UP("chevron.up"),
    CHEVRON_RIGHT("chevron.right"),
    CHEVRON_LEFT("chevron.left"),
    CLOSE("xmark", sourceOwner = "Assets.xcassets/DSHClose.imageset/DSHClose.svg"),
    CHECK("checkmark", sourceOwner = "Assets.xcassets/DSHCheck.imageset/DSHCheck.svg"),
    COPY("doc.on.doc", sourceOwner = "Assets.xcassets/DSHCopy.imageset/DSHCopy.svg"),
    TEXT_ALIGN_LEFT("text.alignleft"),
    ARROW_LEFT_RIGHT("arrow.left.and.right"),
    PLUS("plus"),
    MORE("ellipsis"),
    REFRESH("arrow.clockwise"),
    CPU("cpu"),
    THINK("brain.head.profile", sourceOwner = "Assets.xcassets/DSHThink.imageset/DSHThink.svg"),
    READ("circle", sourceOwner = "Assets.xcassets/DSHRead.imageset/DSHRead.svg"),
    EDIT("circle", sourceOwner = "Assets.xcassets/DSHEdit.imageset/DSHEdit.svg"),
    CODE("circle", sourceOwner = "Assets.xcassets/DSHCode.imageset/DSHCode.svg"),
    BRANCH("circle", sourceOwner = "Assets.xcassets/DSHBranch.imageset/DSHBranch.svg"),
    DATABASE("circle", sourceOwner = "Assets.xcassets/DSHDatabase.imageset/DSHDatabase.svg"),
    GAUGE("circle", sourceOwner = "Assets.xcassets/DSHGauge.imageset/DSHGauge.svg"),
    PEOPLE("person.2"),
    PUZZLE("puzzlepiece.extension"),
    LOCK_SHIELD("lock.shield"),
    HAND("hand.raised"),
    NETWORK("network"),
    GLOBE("globe"),
    TEXT_SIZE("textformat.size"),
    LIST("list.bullet.rectangle"),
    COMMAND("command"),
    BOLT("bolt.horizontal"),
    WAVEFORM("waveform.path.ecg"),
    INFO("info.circle"),
    DOCUMENT("doc.text"),
    NUMBER("number"),
    /** ChatPage's bold 18pt ellipsis from `ChatPage.swift:329-340`. */
    CHAT_MORE("ellipsis", sourceWeight = FontWeight.Bold),
    MENU("line.3.horizontal"),
    /** ChatPage's two-stroke HomeSpec menu artwork (`ChatPage.swift:207-211`). */
    CHAT_DRAWER("line.2.horizontal"),
    DEVICE("iphone"),
    DEVICE_RADIO("dot.radiowaves.left.and.right"),
    CHAT_BUBBLE("bubble.left"),
    MAIL("envelope.fill"),
    /**
     * 发现 › GitHub tile. GitHub's mark, MIT-licensed by GitHub Inc.
     * (`examples/probe-app/PhoneDSHProbe/GitHubMark-LICENSE.txt`).
     */
    GITHUB_MARK("circle", sourceOwner = "Assets.xcassets/GitHubMark.imageset/GitHubMark.svg"),
    TERMINAL("terminal", sourceOwner = "Assets.xcassets/DSHTerminal.imageset/DSHTerminal.svg"),
    SEND("arrow.up"),
    WARNING("exclamationmark.triangle"),
    TRASH("trash"),
    PENCIL("pencil"),
    SEARCH("circle", sourceOwner = "Assets.xcassets/DSHSearch.imageset/DSHSearch.svg"),
    SPARKLE("circle", sourceOwner = "Assets.xcassets/DSHSparkle.imageset/DSHSparkle.svg"),
    /** Permission artwork only; HomeSpec currently has `showsVoiceInput = false`. */
    MICROPHONE_PERMISSION("mic", permissionOnly = true),
    PERSON_CIRCLE("person.crop.circle"),
    DESKTOP_COMPUTER("desktopcomputer"),
    APPEARANCE_HALF_CIRCLE("circle.lefthalf.filled"),
    SERVER_RACK("server.rack"),
    CALENDAR("calendar"),
    CHECKLIST("checklist"),
    HEART("heart.text.square"),
    PHOTO_LIBRARY("photo.on.rectangle"),
    CAMERA("camera"),
    AUDIO_WAVEFORM("waveform"),
    LOCATION("location"),
    MOTION("figure.walk"),
    BELL("bell"),
    BIOMETRICS("faceid"),
    MOON("moon"),
    SUN("sun.max"),
    BOLT_CIRCLE("bolt.horizontal.circle"),
    GRID_2X2("square.grid.2x2"),
    CLIPBOARD("doc.on.clipboard"),
    HOME("homekit"),
    MUSIC_NOTE("music.note"),
    PHOTO("photo"),
    AT("at"),
    SLASH_SQUARE("slash.square"),
    SPEAKER("speaker.wave.2"),
    SHARE("square.and.arrow.up"),
    BOX("shippingbox"),
    CALENDAR_CLOCK("calendar.badge.clock"),
    BRAIN("brain"),
    REPEAT("repeat"),
    CHECKMARK_SHIELD("checkmark.shield"),
    SLIDERS("slider.horizontal.3"),
    KEY("key"),
    TRAY("tray.full"),
    BOOK("book.closed"),
    DOC_PLUS("doc.badge.plus"),
    ARROW_DOWN("arrow.down"),
    MINUS("minus"),
    CIRCLE_OUTLINE("circle"),
    CIRCLE_HALF("circle.inset.filled"),
    /** Discover / connectors compass entry (`HomeTabBar.swift:29`, `safari`, BUG-AND-730). */
    COMPASS("safari"),
}

private data class IconPath(val data: String, val filled: Boolean = false, val width: Float = 1.6f)

/** One source of truth for rendered vectors, SF Symbol provenance and caller tint. */
public object PdshIcons {
    /** Resolves a real, distinct vector path for [icon], with the requested tint embedded. */
    public fun vector(icon: PdshIcon, tint: Color): ImageVector {
        val builder = ImageVector.Builder(
            name = icon.name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        definitions.getValue(icon).forEach { part ->
            val parsed = PathParser().parsePathString(part.data).toNodes()
            builder.addPath(
                pathData = parsed,
                fill = if (part.filled) SolidColor(tint) else null,
                stroke = if (part.filled) null else SolidColor(tint),
                strokeLineWidth = part.width,
                strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round,
                strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round,
            )
        }
        return builder.build()
    }

    private val definitions: Map<PdshIcon, List<IconPath>> = mapOf(
        PdshIcon.NEW_CHAT to listOf(
            IconPath("M13 4H5.5C4.67 4 4 4.67 4 5.5v13c0 .83.67 1.5 1.5 1.5H18c.83 0 1.5-.67 1.5-1.5V13"),
            IconPath("M11 13l1.1-4.1L19.2 1.8a1.98 1.98 0 0 1 2.8 2.8l-7.1 7.1L11 13Z"),
        ),
        PdshIcon.NEW_CHAT_PLUS to listOf(
            IconPath("M4 5.5c0-1.1.9-2 2-2h12c1.1 0 2 .9 2 2v9c0 1.1-.9 2-2 2h-8l-5 4v-4.2c-.6-.4-1-1-1-1.8v-9Z"),
            IconPath("M12 7.2v5.6M9.2 10h5.6"),
        ),
        PdshIcon.CLOCK to listOf(
            IconPath("M12 3.5a8.5 8.5 0 1 0 0 17 8.5 8.5 0 0 0 0-17Z"),
            IconPath("M12 7v5l3.5 2"),
        ),
        PdshIcon.GEAR to listOf(
            IconPath("M12 3.3 13.2 3.5 14 5.5 15.5 6.1 17.5 5.1 18.9 6.5 17.9 8.5 18.5 10 20.5 10.8 20.7 12 20.5 13.2 18.5 14 17.9 15.5 18.9 17.5 17.5 18.9 15.5 17.9 14 18.5 13.2 20.5 12 20.7 10.8 20.5 10 18.5 8.5 17.9 6.5 18.9 5.1 17.5 6.1 15.5 5.5 14 3.5 13.2 3.3 12 3.5 10.8 5.5 10 6.1 8.5 5.1 6.5 6.5 5.1 8.5 6.1 10 5.5 10.8 3.5Z"),
            IconPath("M15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z"),
        ),
        PdshIcon.FOLDER to listOf(IconPath("M3 6.2c0-.9.7-1.6 1.6-1.6h5l2 2.3h7.8c.9 0 1.6.7 1.6 1.6v9.3c0 .9-.7 1.6-1.6 1.6H4.6c-.9 0-1.6-.7-1.6-1.6V6.2Z")),
        PdshIcon.SESSIONS to listOf(IconPath("M5 7h14M5 12h14M5 17h9", width = 1.5f)),
        PdshIcon.ARCHIVE to listOf(
            IconPath("M3.5 5.2c0-.7.5-1.2 1.2-1.2h14.6c.7 0 1.2.5 1.2 1.2v2.3c0 .7-.5 1.2-1.2 1.2H4.7c-.7 0-1.2-.5-1.2-1.2V5.2Z"),
            IconPath("M5 8.7h14v9.6c0 .9-.7 1.7-1.7 1.7H6.7c-.9 0-1.7-.7-1.7-1.7V8.7Z"),
            IconPath("M9.5 12.8h5"),
        ),
        PdshIcon.FOLDER_PLUS to listOf(IconPath("M2.8 6.1c0-.9.7-1.6 1.6-1.6h5l2 2.3h7.9c.9 0 1.6.7 1.6 1.6v3.3H7c-.8 0-1.5.5-1.8 1.3l-2.4 6.4V6.1Z"), IconPath("M16.5 13v7M13 16.5h7")),
        PdshIcon.CHEVRON_DOWN to listOf(IconPath("M6 9 10.939335 13.939335C11.52513 14.52513 12.47487 14.52513 13.060665 13.939335L18 9", width = 1.5f)),
        PdshIcon.CHEVRON_UP to listOf(IconPath("M5 15l7-7 7 7")),
        PdshIcon.CHEVRON_RIGHT to listOf(IconPath("M9 5l7 7-7 7")),
        PdshIcon.CHEVRON_LEFT to listOf(IconPath("M15 5l-7 7 7 7")),
        // DSHClose.svg and DSHCheck.svg (viewBox 16) scaled to the 24pt registry viewport.
        PdshIcon.CLOSE to listOf(IconPath("M3.75 3.75 20.25 20.25M20.25 3.75 3.75 20.25", width = 1.5f)),
        PdshIcon.CHECK to listOf(IconPath("M3.375 12.75 8.24598 17.62095C8.857785 18.2328 9.858945 18.2016 10.43139 17.5527L20.625 6", width = 1.5f)),
        PdshIcon.COPY to listOf(
            // DSHCopy.svg rect/path scaled from viewBox16 to24.
            IconPath("M5.281125 6.110595H14.870925a3 3 0 0 1 3 3v9.5898a3 3 0 0 1-3 3h-9.5898a3 3 0 0 1-3-3v-9.5898a3 3 0 0 1 3-3Z", width = 1.5f),
            IconPath("M17.9688 2.29944C20.04 2.29944 21.7188 3.978375 21.7188 6.04944V14.142705C21.7188 15.5634 20.92815 16.79805 19.76325 17.4342V15.4947C20.0478 15.11805 20.2188 14.6511 20.2188 14.142705V6.04944C20.2188 4.806795 19.21155 3.79944 17.9688 3.79944H9.87561C9.41949 3.799515 8.99526 3.93525 8.64075 4.168575H6.63537C7.28478 3.051945 8.49084 2.29956 9.87561 2.29944H17.9688Z", filled = true),
        ),
        PdshIcon.TEXT_ALIGN_LEFT to listOf(IconPath("M3.5 5.5h17M3.5 10h12M3.5 14.5h17M3.5 19h12", width = 1.5f)),
        PdshIcon.ARROW_LEFT_RIGHT to listOf(IconPath("M3.5 12h17M7.5 8l-4 4 4 4M16.5 8l4 4-4 4", width = 1.5f)),
        // DSHThink.svg, DSHRead.svg, DSHEdit.svg and DSHCode.svg, scaled from
        // their 16pt source viewBoxes to this registry's 24pt viewport.
        PdshIcon.THINK to listOf(
            IconPath("M15.4281 8.572215C19.45095 12.594945 21.1773 17.3907 19.2843 19.28385C17.3913 21.17685 12.59559 19.45035 8.57277 15.42765C4.549995 11.404845 2.82354 6.60912 4.716615 4.716045C6.60966 2.823 11.4054 4.549455 15.4281 8.572215Z", width = 1.5f),
            IconPath("M15.4281 15.42765C11.4054 19.45035 6.60966 21.17685 4.716615 19.28385C2.82354 17.3907 4.549995 12.594945 8.57277 8.572215C12.59559 4.549455 17.3913 2.823 19.2843 4.716045C21.1773 6.60912 19.45095 11.404845 15.4281 15.42765Z", width = 1.5f),
            IconPath("M13.294365 12.0003C13.294365 12.713235 12.71643 13.291305 12.00336 13.291305C11.29041 13.291305 10.7124 12.713235 10.7124 12.0003C10.7124 11.287275 11.29041 10.709295 12.00336 10.709295C12.71643 10.709295 13.294365 11.287275 13.294365 12.0003Z", filled = true),
        ),
        PdshIcon.READ to listOf(
            IconPath("M7.40625 8.854425H16.59375", width = 1.5f),
            IconPath("M7.40625 13.544865H12.417615", width = 1.5f),
            IconPath("M18.75 1.989255C19.95585 1.989255 21 2.927565 21 4.164555V19.8369C20.9994 21.07335 19.9554 22.0107 18.75 22.0107H5.25C4.044555 22.0107 3.00063 21.07335 3 19.8369V4.164555C3 2.927565 4.044195 1.989255 5.25 1.989255H18.75ZM5.25 3.489255C4.79895 3.489255 4.5 3.82779 4.5 4.164555V19.8369C4.50066 20.17335 4.799445 20.5107 5.25 20.5107H18.75C19.2006 20.5107 19.4994 20.17335 19.5 19.8369V4.164555C19.5 3.82779 19.20105 3.489255 18.75 3.489255H5.25Z", filled = true),
        ),
        PdshIcon.EDIT to listOf(
            IconPath("M13.28394 4.049565H6.299565C5.057115 4.049565 4.04988 5.05719 4.049565 6.299565V17.70045C4.04988 18.94275 5.057115 19.95045 6.299565 19.95045H17.70045C18.94245 19.94985 19.95015 18.94245 19.95045 17.70045V11.848395H21.45045V17.70045C21.45015 19.7709 19.7709 21.44985 17.70045 21.45045H6.299565C4.228695 21.45045 2.54988 19.7712 2.549565 17.70045V6.299565C2.54988 4.22877 4.228695 2.549565 6.299565 2.549565H13.28394V4.049565Z", filled = true),
            IconPath("M11.67735 12.35817 20.832 3.20361", width = 1.5f),
        ),
        PdshIcon.CODE to listOf(
            IconPath("M9.41418 2.25 6.78918 21.75", width = 1.5f),
            IconPath("M17.21085 2.25 14.58582 21.75", width = 1.5f),
            IconPath("M3.59802 8.25H21.10215", width = 1.5f),
            IconPath("M2.89782 15.75H20.40195", width = 1.5f),
        ),
        PdshIcon.SEARCH to listOf(
            IconPath("M9.880905 17.7879C14.325915 17.7879 17.92935 14.184555 17.92935 9.73956C17.92935 5.29455 14.325915 1.69116 9.880905 1.69116C5.43591 1.69116 1.83252 5.29455 1.83252 9.73956C1.83252 14.184555 5.43591 17.7879 9.880905 17.7879Z", width = 1.5f),
            IconPath("M15.44865 15.58995 22.16745 22.30875", width = 1.5f),
        ),
        PdshIcon.TERMINAL to listOf(
            IconPath("M4.5 6 10.5 12 4.5 18", width = 1.5f),
            IconPath("M13.5 18H19.5", width = 1.5f),
        ),
        PdshIcon.SPARKLE to listOf(
            IconPath("M8.8125 4.5C8.8125 9.499995 11.312505 12 16.3125 12C11.312505 12 8.8125 14.500005 8.8125 19.5C8.8125 14.500005 6.312495 12 1.3125 12C6.312495 12 8.8125 9.499995 8.8125 4.5Z", width = 1.5f),
            IconPath("M18.5625 2.337345C18.5625 5.08734 19.93755 6.462345 22.6875 6.462345C19.93755 6.462345 18.5625 7.837335 18.5625 10.587345C18.5625 7.837335 17.18745 6.462345 14.4375 6.462345C17.18745 6.462345 18.5625 5.08734 18.5625 2.337345Z", width = 1.5f),
            IconPath("M18.5625 15.6627C18.5625 17.66265 19.56255 18.6627 21.5625 18.6627C19.56255 18.6627 18.5625 19.6626 18.5625 21.6627C18.5625 19.6626 17.56245 18.6627 15.5625 18.6627C17.56245 18.6627 18.5625 17.66265 18.5625 15.6627Z", width = 1.5f),
        ),
        PdshIcon.BRANCH to listOf(
            IconPath("M1.522545 12.00015L8.5446 12.00015C9.628695 12.00015 10.170735 12.00015 10.681725 11.879265C11.1348 11.77206 11.568495 11.59521 11.967315 11.355C12.417135 11.084085 12.8046 10.705035 13.579545 9.946935L16.99215 6.60846", width = 1.5f),
            IconPath("M1.518315 11.99985L8.5446 11.99985C9.628695 11.99985 10.170735 11.99985 10.681725 12.120735C11.1348 12.22794 11.568495 12.40479 11.967315 12.645C12.417135 12.915915 12.8046 13.294965 13.579545 14.053065L16.99215 17.3916", width = 1.5f),
            IconPath("M21.02973 4.96185C21.02973 6.26216578 19.97561578 7.31628 18.6753 7.31628C17.37498422 7.31628 16.32087 6.26216578 16.32087 4.96185C16.32087 3.66153422 17.37498422 2.60742 18.6753 2.60742C19.97561578 2.60742 21.02973 3.66153422 21.02973 4.96185Z", width = 1.5f),
            IconPath("M21.02973 19.03815C21.02973 20.33846578 19.97561578 21.39258 18.6753 21.39258C17.37498422 21.39258 16.32087 20.33846578 16.32087 19.03815C16.32087 17.73783422 17.37498422 16.68372 18.6753 16.68372C19.97561578 16.68372 21.02973 17.73783422 21.02973 19.03815Z", width = 1.5f),
        ),
        PdshIcon.DATABASE to listOf(
            IconPath("M19.79505 7.78035C20.5848 7.16067 21.00045 6.457755 21.00015 5.742285C21.00045 5.0268 20.5848 4.323885 19.79505 3.704205C19.0053 3.084525 17.8692 2.56992 16.5009 2.212125C15.13275 1.854315 13.580565 1.66593 12.000585 1.6659C10.420605 1.665855 8.86845 1.85418 7.500135 2.211915C6.13113 2.569515 4.99422 3.08406 4.203735 3.703785C3.41325 4.323525 2.997075 5.02659 2.997075 5.742285C2.997075 6.457965 3.41325 7.16103 4.203735 7.78077C4.99422 8.400495 6.13113 8.91504 7.500135 9.27264C8.86845 9.630375 10.420605 9.8187 12.000585 9.81867C13.580565 9.818625 15.13275 9.63024 16.5009 9.272445C17.8692 8.914635 19.0053 8.40003 19.79505 7.78035Z", width = 1.5f),
            IconPath("M3 5.705565V17.6772M21 5.705565V17.6772", width = 1.5f),
            IconPath("M3 17.67705C3 18.91215 3.94821 20.09655 5.63604 20.97C7.32387 21.8433 9.61305 22.33395 12 22.33395C14.38695 22.33395 16.6761 21.8433 18.3639 20.97C20.05185 20.09655 21 18.91215 21 17.67705", width = 1.5f),
        ),
        PdshIcon.GAUGE to listOf(
            IconPath("M5.10615 19.644C3.74271 18.2805 2.81421 16.5432 2.438055 14.65197C2.061885 12.76074 2.254965 10.80042 2.992875 9.018915C3.730785 7.23741 4.980375 5.714715 6.58365 4.643355C8.186925 3.57201 10.07187 3.00012 12.00015 3C13.928445 3.00012 15.81345 3.57201 17.41665 4.643355C19.02 5.714715 20.2695 7.23741 21.0075 9.018915C21.74535 10.80042 21.9384 12.76074 21.5622 14.65197C21.18615 16.5432 20.25765 18.2805 18.89415 19.644", width = 1.5f),
            IconPath("M12 12.74991 17.4171 7.332825", width = 1.5f),
            IconPath("M12 14.625C13.03554 14.625 13.875 13.78554 13.875 12.75C13.875 11.71446 13.03554 10.875 12 10.875C10.96446 10.875 10.125 11.71446 10.125 12.75C10.125 13.78554 10.96446 14.625 12 14.625Z", filled = true),
        ),
        PdshIcon.PLUS to listOf(IconPath("M12 5v14M5 12h14")),
        PdshIcon.MORE to listOf(IconPath("M5 12a1 1 0 1 0 0-.01M12 12a1 1 0 1 0 0-.01M19 12a1 1 0 1 0 0-.01", filled = true)),
        PdshIcon.REFRESH to listOf(IconPath("M20 11a8 8 0 0 0-14-5L4 8"), IconPath("M4 4v4h4"), IconPath("M4 13a8 8 0 0 0 14 5l2-2"), IconPath("M20 20v-4h-4")),
        PdshIcon.CPU to listOf(
            IconPath("M6.8 8.2c0-.8.6-1.4 1.4-1.4h7.6c.8 0 1.4.6 1.4 1.4v7.6c0 .8-.6 1.4-1.4 1.4H8.2c-.8 0-1.4-.6-1.4-1.4V8.2Z"),
            IconPath("M10 10h4v4h-4z"),
            IconPath("M9.5 3.5v3.3M14.5 3.5v3.3M9.5 17.2v3.3M14.5 17.2v3.3M3.5 9.5h3.3M3.5 14.5h3.3M17.2 9.5h3.3M17.2 14.5h3.3"),
        ),
        PdshIcon.PEOPLE to listOf(
            IconPath("M9 11.2a3.1 3.1 0 1 0 0 -6.2a3.1 3.1 0 0 0 0 6.2ZM16.4 10.6a2.5 2.5 0 1 0 0 -5"),
            IconPath("M3.2 19.2c.5-3 2.5-4.8 5.8-4.8s5.3 1.8 5.8 4.8M15.4 14.6c2.7.2 4.6 1.7 5.2 4.4"),
        ),
        PdshIcon.PUZZLE to listOf(IconPath("M9 3.5h2a2.5 2.5 0 1 1 5 0h2.5v5a2.5 2.5 0 1 1 0 5v7H13v-2a2.5 2.5 0 1 0-5 0v2H4v-6.5h2a2.5 2.5 0 1 0 0-5H4v-5h5v-2Z")),
        PdshIcon.LOCK_SHIELD to listOf(
            IconPath("M12 3L4.5 6.2v5.3c0 4.6 3.1 7.9 7.5 9.5 4.4-1.6 7.5-4.9 7.5-9.5V6.2L12 3Z"),
            IconPath("M9.4 11.2V9.6a2.6 2.6 0 0 1 5.2 0v1.6"),
            IconPath("M8.6 11.2h6.8c.5 0 .9.4.9.9v3.3c0 .5-.4.9-.9.9H8.6c-.5 0-.9-.4-.9-.9v-3.3c0-.5.4-.9.9-.9Z"),
        ),
        PdshIcon.HAND to listOf(IconPath("M7.5 11V6.2a1.5 1.5 0 0 1 3 0V10 5.2a1.5 1.5 0 0 1 3 0V10 6.3a1.5 1.5 0 0 1 3 0v5.1l.6-1a1.5 1.5 0 0 1 2.6 1.5l-3.1 5.3a4 4 0 0 1-3.4 1.9h-2.1a5 5 0 0 1-3.8-1.8L5 14.5a1.8 1.8 0 0 1 2.5-2.6l2 1.8")),
        PdshIcon.NETWORK to listOf(
            IconPath("M12 3.5a8.5 8.5 0 1 0 0 17a8.5 8.5 0 0 0 0 -17Z", width = 1.6f),
            IconPath("M4.1 9h15.8M4.1 15h15.8", width = 1.6f),
            IconPath("M12 3.5c2.6 2.3 4 5.3 4 8.5s-1.4 6.2-4 8.5M12 3.5c-2.6 2.3-4 5.3-4 8.5s1.4 6.2 4 8.5", width = 1.6f),
        ),
        PdshIcon.GLOBE to listOf(IconPath("M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18ZM3.5 12h17M12 3c2.2 2.4 3.2 5.4 3.2 9S14.2 18.6 12 21M12 3c-2.2 2.4-3.2 5.4-3.2 9S9.8 18.6 12 21")),
        PdshIcon.TEXT_SIZE to listOf(IconPath("M3.5 7V4.5h12V7M9.5 4.5V19M5.5 19h8M16 11h5M18.5 11v8M16.5 19h4")),
        PdshIcon.LIST to listOf(IconPath("M8 5h12M8 9h12M8 13h12M8 17h12M3.5 5h.1M3.5 9h.1M3.5 13h.1M3.5 17h.1")),
        PdshIcon.COMMAND to listOf(IconPath("M8 8V5.5a2.5 2.5 0 1 0-2.5 2.5H8Zm0 0h8m0 0V5.5A2.5 2.5 0 1 1 18.5 8H16Zm0 0v8m0 0h2.5a2.5 2.5 0 1 1-2.5 2.5V16Zm0 0H8m0 0v2.5A2.5 2.5 0 1 1 5.5 16H8Zm0 0V8")),
        PdshIcon.BOLT to listOf(IconPath("M21.2 13.5 11 5.7v5.5l-8.2-.7L13 18.3v-5.5l8.2.7Z", filled = true)),
        PdshIcon.WAVEFORM to listOf(IconPath("M2.5 12H7l2-6 4 12 2-6h6.5")),
        PdshIcon.INFO to listOf(IconPath("M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18Z"), IconPath("M12 11v5M12 7.5h.01")),
        PdshIcon.DOCUMENT to listOf(
            IconPath("M6 4.8c0-.9.7-1.6 1.6-1.6h6.6L18.5 7.5v11.7c0 .9-.7 1.6-1.6 1.6H7.6c-.9 0-1.6-.7-1.6-1.6V4.8Z"),
            IconPath("M14 3.4V7.5h4.2M9 11.5h6M9 14.8h6M9 18h3.8"),
        ),
        PdshIcon.NUMBER to listOf(IconPath("M8 4 6 20M18 4l-2 16M4 9h16M3 15h16")),
        PdshIcon.CHAT_MORE to listOf(
            IconPath("M7 12a2 2 0 1 1-4 0 2 2 0 0 1 4 0M14 12a2 2 0 1 1-4 0 2 2 0 0 1 4 0M21 12a2 2 0 1 1-4 0 2 2 0 0 1 4 0", filled = true),
        ),
        PdshIcon.MENU to listOf(IconPath("M4 6h16M4 12h16M4 18h16")),
        PdshIcon.CHAT_DRAWER to listOf(
            IconPath("M3 8h18M3 16h12", width = 2.4f),
        ),
        PdshIcon.DEVICE to listOf(IconPath("M7 2.8h10c1 0 1.8.8 1.8 1.8v14.8c0 1-.8 1.8-1.8 1.8H7c-1 0-1.8-.8-1.8-1.8V4.6c0-1 .8-1.8 1.8-1.8ZM10 5.5h4M10.5 18h3")),
        PdshIcon.DEVICE_RADIO to listOf(
            IconPath("M13.75 12a1.75 1.75 0 1 1 -3.5 0a1.75 1.75 0 0 1 3.5 0Z", filled = true),
            IconPath("M8.3 8.3a5.2 5.2 0 0 0 0 7.4M15.7 8.3a5.2 5.2 0 0 1 0 7.4", width = 2.0f),
            IconPath("M5.5 5.5a9.2 9.2 0 0 0 0 13M18.5 5.5a9.2 9.2 0 0 1 0 13", width = 2.0f),
        ),
        PdshIcon.CHAT_BUBBLE to listOf(IconPath("M4 5.5c0-1.1.9-2 2-2h12c1.1 0 2 .9 2 2v9c0 1.1-.9 2-2 2h-8l-5 4v-4.2c-.6-.4-1-1-1-1.8v-9Z")),
        PdshIcon.MAIL to listOf(
            IconPath("M3.2 5.25H20.8L12 11.3Z", filled = true),
            IconPath("M2.25 7.1 12 13.8 21.75 7.1V17.25a1.5 1.5 0 0 1-1.5 1.5H3.75a1.5 1.5 0 0 1-1.5-1.5Z", filled = true),
        ),
        // GitHubMark.svg, scaled from its 16pt viewBox to this registry's 24pt viewport.
        PdshIcon.GITHUB_MARK to listOf(
            IconPath("M 10.149 16.992 c -3.0945 -0.375 -5.274 -2.601 -5.274 -5.484 0 -1.1715 0.4215 -2.4375 1.125 -3.282 -0.3045 -0.7725 -0.258 -2.4135 0.0945 -3.093 0.9375 -0.117 2.202 0.375 2.952 1.0545 0.891 -0.2805 1.8285 -0.4215 2.9775 -0.4215 1.1475 0 2.085 0.141 2.9295 0.3975 0.726 -0.6555 2.016 -1.1475 2.9535 -1.0305 0.327 0.633 0.375 2.2725 0.069 3.0705 0.75 0.8895 1.149 2.085 1.149 3.3045 0 2.883 -2.1795 5.0625 -5.3205 5.46 0.7965 0.516 1.335 1.641 1.335 2.931 v 2.4375 c 0 0.702 0.5865 1.101 1.29 0.8205 C 20.6715 21.5385 24 17.295 24 12.045 24 5.415 18.609 0 11.976 0 5.3445 0 0 5.415 0 12.0465 a 11.82 11.82 0 0 0 7.758 11.133 c 0.633 0.234 1.242 -0.1875 1.242 -0.8205 v -1.875 c -0.3285 0.141 -0.75 0.234 -1.125 0.234 -1.5465 0 -2.46 -0.843 -3.117 -2.4135 -0.258 -0.633 -0.54 -1.008 -1.0785 -1.0785 -0.2805 -0.0225 -0.375 -0.1395 -0.375 -0.2805 0 -0.282 0.4695 -0.492 0.9375 -0.492 0.6795 0 1.266 0.4215 1.875 1.29 0.4695 0.678 0.96 0.9825 1.5465 0.9825 s 0.9615 -0.21 1.5 -0.75 c 0.399 -0.3975 0.705 -0.75 0.9855 -0.984", filled = true),
        ),
        PdshIcon.SEND to listOf(IconPath("M12 19V5M7 10.2 12 5l5 5.2", width = 2.5f)),
        PdshIcon.WARNING to listOf(IconPath("M10.3 4.2 2.8 17.5c-.6 1 .1 2.2 1.3 2.2h15.8c1.2 0 1.9-1.2 1.3-2.2L13.7 4.2a2 2 0 0 0-3.4 0Z"), IconPath("M12 9v4M12 16.5h.01")),
        PdshIcon.TRASH to listOf(IconPath("M4 6.5h16M9 6.5V4h6v2.5M6.5 6.5l1 14h9l1-14M10 10v7M14 10v7")),
        PdshIcon.PENCIL to listOf(
            IconPath("M4.5 16.4V19.5h3.1l10.6-10.6-3.1-3.1L4.5 16.4Z"),
            IconPath("M13.5 7.4l3.1 3.1"),
        ),
        PdshIcon.MICROPHONE_PERMISSION to listOf(IconPath("M12 3.2a3 3 0 0 0-3 3v6.2a3 3 0 0 0 6 0V6.2a3 3 0 0 0-3-3ZM6.5 11.5a5.5 5.5 0 0 0 11 0M12 17v4M8.5 21h7")),
        PdshIcon.PERSON_CIRCLE to listOf(
            IconPath("M12 3a9 9 0 1 0 0 18a9 9 0 0 0 0 -18Z", width = 1.6f),
            IconPath("M12 6.7a2.8 2.8 0 1 0 0 5.6a2.8 2.8 0 0 0 0 -5.6Z", width = 1.6f),
            IconPath("M6.4 18.4c1.3-2.2 3.2-3.4 5.6-3.4s4.3 1.2 5.6 3.4", width = 1.6f),
        ),
        PdshIcon.DESKTOP_COMPUTER to listOf(
            IconPath("M3.5 5.2c0-.9.7-1.7 1.7-1.7h13.6c.9 0 1.7.7 1.7 1.7v9.3c0 .9-.7 1.7-1.7 1.7H5.2c-.9 0-1.7-.7-1.7-1.7V5.2Z", width = 1.6f),
            IconPath("M12 16.2v3.8M8 20h8", width = 1.6f),
        ),
        PdshIcon.APPEARANCE_HALF_CIRCLE to listOf(
            IconPath("M12 3.5a8.5 8.5 0 1 0 0 17a8.5 8.5 0 0 0 0 -17Z", width = 1.6f),
            IconPath("M12 3.5a8.5 8.5 0 0 0 0 17V3.5Z", filled = true),
        ),
        PdshIcon.SERVER_RACK to listOf(
            IconPath("M4 4.2c0-.7.5-1.2 1.2-1.2h13.6c.7 0 1.2.5 1.2 1.2v3c0 .7-.5 1.2-1.2 1.2H5.2c-.7 0-1.2-.5-1.2-1.2v-3Z", width = 1.5f),
            IconPath("M4 10.5c0-.7.5-1.2 1.2-1.2h13.6c.7 0 1.2.5 1.2 1.2v3c0 .7-.5 1.2-1.2 1.2H5.2c-.7 0-1.2-.5-1.2-1.2v-3Z", width = 1.5f),
            IconPath("M4 16.8c0-.7.5-1.2 1.2-1.2h13.6c.7 0 1.2.5 1.2 1.2v3c0 .7-.5 1.2-1.2 1.2H5.2c-.7 0-1.2-.5-1.2-1.2v-3Z", width = 1.5f),
            IconPath("M8 5.7a0.8 0.8 0 1 1 -1.6 0a0.8 0.8 0 0 1 1.6 0ZM8 12a0.8 0.8 0 1 1 -1.6 0a0.8 0.8 0 0 1 1.6 0ZM8 18.3a0.8 0.8 0 1 1 -1.6 0a0.8 0.8 0 0 1 1.6 0Z", filled = true),
        ),
        PdshIcon.CALENDAR to listOf(
            IconPath("M4 6.5c0-1 .8-1.8 1.8-1.8h12.4c1 0 1.8.8 1.8 1.8v12c0 1-.8 1.8-1.8 1.8H5.8c-1 0-1.8-.8-1.8-1.8v-12Z", width = 1.6f),
            IconPath("M8 3v3M16 3v3M4 9.5h16", width = 1.6f),
        ),
        PdshIcon.CHECKLIST to listOf(
            IconPath("M4 7.5l1.6 1.6 3-3M4 15.5l1.6 1.6 3-3", width = 1.6f),
            IconPath("M11.5 8h8.5M11.5 16h8.5", width = 1.6f),
        ),
        PdshIcon.HEART to listOf(
            IconPath("M12 19.6s-6.8-4.4-8.2-8.1c-1.1-2.9.6-6 3.5-6.5 1.8-.3 3.5.5 4.7 2 1.2-1.5 2.9-2.3 4.7-2 2.9.5 4.6 3.6 3.5 6.5-1.4 3.7-8.2 8.1-8.2 8.1Z", width = 1.6f),
        ),
        PdshIcon.PHOTO_LIBRARY to listOf(
            IconPath("M3.5 6.2c0-1 .8-1.7 1.7-1.7h13.6c1 0 1.7.8 1.7 1.7v11.6c0 1-.8 1.7-1.7 1.7H5.2c-1 0-1.7-.8-1.7-1.7V6.2Z", width = 1.6f),
            IconPath("M4 16.5l4.8-4.8 3.6 3.6 2.6-2.6 5 4.8", width = 1.6f),
            IconPath("M9.2 9.2a1.3 1.3 0 1 1 -2.6 0a1.3 1.3 0 0 1 2.6 0Z", filled = true),
        ),
        PdshIcon.CAMERA to listOf(
            IconPath("M3.5 8.5c0-1 .8-1.8 1.8-1.8h2.2l1.3-2h6.4l1.3 2h2.2c1 0 1.8.8 1.8 1.8v9.2c0 1-.8 1.8-1.8 1.8H5.3c-1 0-1.8-.8-1.8-1.8V8.5Z", width = 1.6f),
            IconPath("M12 9.5a3.5 3.5 0 1 0 0 7a3.5 3.5 0 0 0 0 -7Z", width = 1.6f),
        ),
        PdshIcon.AUDIO_WAVEFORM to listOf(
            IconPath("M4 10v4M8 7v10M12 4.5v15M16 7v10M20 10v4", width = 1.7f),
        ),
        PdshIcon.LOCATION to listOf(
            IconPath("M20 4L4.2 10.6l6.7 2.5 2.5 6.7L20 4Z", width = 1.6f),
        ),
        PdshIcon.MOTION to listOf(
            IconPath("M13.5 4.8a1.6 1.6 0 1 1 -3.2 0a1.6 1.6 0 0 1 3.2 0Z", filled = true),
            IconPath("M12 8.2l-1.2 5.2M9.2 11.2l2.8-2.6 3.2 2.2 1.8-.8M10.8 13.4l-2.8 6.4M10.8 13.4l3.4 2.4 1.6 4", width = 1.6f),
        ),
        PdshIcon.BELL to listOf(
            IconPath("M6 15.5V10a6 6 0 0 1 12 0v5.5l1.6 2H4.4l1.6-2Z", width = 1.6f),
            IconPath("M9.8 19.5a2.4 2.4 0 0 0 4.4 0", width = 1.6f),
        ),
        PdshIcon.BIOMETRICS to listOf(
            IconPath("M4 8V5.5C4 4.7 4.7 4 5.5 4H8M16 4h2.5c.8 0 1.5.7 1.5 1.5V8M20 16v2.5c0 .8-.7 1.5-1.5 1.5H16M8 20H5.5c-.8 0-1.5-.7-1.5-1.5V16", width = 1.6f),
            IconPath("M9 9.5v1.6M15 9.5v1.6M12 9.5v3.2h-1M9.2 15.2c.8.9 1.7 1.3 2.8 1.3s2-.4 2.8-1.3", width = 1.6f),
        ),
        PdshIcon.MOON to listOf(
            IconPath("M19.2 14.8A7.6 7.6 0 0 1 9.2 4.8a8 8 0 1 0 10 10Z", width = 1.6f),
        ),
        PdshIcon.SUN to listOf(
            IconPath("M12 7.5a4.5 4.5 0 1 0 0 9a4.5 4.5 0 0 0 0 -9Z", width = 1.6f),
            IconPath("M12 2.8v2.2M12 19v2.2M2.8 12h2.2M19 12h2.2M5.5 5.5l1.6 1.6M16.9 16.9l1.6 1.6M18.5 5.5l-1.6 1.6M7.1 16.9l-1.6 1.6", width = 1.6f),
        ),
        PdshIcon.BOLT_CIRCLE to listOf(
            IconPath("M12 3.2a8.8 8.8 0 1 0 0 17.6a8.8 8.8 0 0 0 0 -17.6Z", width = 1.6f),
            IconPath("M16.5 12.6L11.2 9.4v2.3l-3.7-.3L12.8 14.6v-2.3l3.7.3Z", filled = true),
        ),
        PdshIcon.GRID_2X2 to listOf(
            IconPath("M4.5 4.5h6v6h-6zM13.5 4.5h6v6h-6zM4.5 13.5h6v6h-6zM13.5 13.5h6v6h-6z", width = 1.6f),
        ),
        PdshIcon.CLIPBOARD to listOf(
            IconPath("M9 3.8h6v2.8H9z", width = 1.6f),
            IconPath("M9 5.2H6.5c-.9 0-1.7.7-1.7 1.7v11.8c0 .9.7 1.7 1.7 1.7h11c.9 0 1.7-.7 1.7-1.7V6.9c0-.9-.7-1.7-1.7-1.7H15", width = 1.6f),
        ),
        PdshIcon.HOME to listOf(
            IconPath("M3.5 11.2L12 4l8.5 7.2M5.5 9.8V19c0 .8.6 1.5 1.5 1.5h10c.8 0 1.5-.6 1.5-1.5V9.8", width = 1.6f),
        ),
        PdshIcon.MUSIC_NOTE to listOf(
            IconPath("M10.5 17.5V5.5l8-1.5v11", width = 1.6f),
            IconPath("M10.5 17.5a2.3 2.3 0 1 1 -4.6 0a2.3 2.3 0 0 1 4.6 0ZM18.5 15a2.3 2.3 0 1 1 -4.6 0a2.3 2.3 0 0 1 4.6 0Z", width = 1.6f),
        ),
        PdshIcon.PHOTO to listOf(
            IconPath("M3.8 5.8c0-1 .8-1.8 1.8-1.8h12.8c1 0 1.8.8 1.8 1.8v12.4c0 1-.8 1.8-1.8 1.8H5.6c-1 0-1.8-.8-1.8-1.8V5.8Z", width = 1.6f),
            IconPath("M4.5 17l4.5-4.5 3.2 3.2 2.5-2.5 4.8 4.2", width = 1.6f),
            IconPath("M9.5 9.2a1.4 1.4 0 1 1 -2.8 0a1.4 1.4 0 0 1 2.8 0Z", filled = true),
        ),
        PdshIcon.AT to listOf(
            IconPath("M15.8 12a3.8 3.8 0 1 1 -7.6 0a3.8 3.8 0 0 1 7.6 0Z", width = 1.6f),
            IconPath("M15.8 8.2v5a2.4 2.4 0 0 0 4.7 0V12a8.5 8.5 0 1 0 -3.2 6.7", width = 1.6f),
        ),
        PdshIcon.SLASH_SQUARE to listOf(
            IconPath("M4.5 6.3c0-1 .8-1.8 1.8-1.8h11.4c1 0 1.8.8 1.8 1.8v11.4c0 1-.8 1.8-1.8 1.8H6.3c-1 0-1.8-.8-1.8-1.8V6.3Z", width = 1.6f),
            IconPath("M14.8 7.6l-5.6 8.8", width = 1.7f),
        ),
        PdshIcon.SPEAKER to listOf(
            IconPath("M4 9.5h3.5l4.5-3.8v12.6l-4.5-3.8H4z", width = 1.6f),
            IconPath("M15.2 9.2a4.2 4.2 0 0 1 0 5.6M17.8 6.8a7.4 7.4 0 0 1 0 10.4", width = 1.6f),
        ),
        PdshIcon.SHARE to listOf(
            IconPath("M12 14.5V3.5M8.2 7.3L12 3.5l3.8 3.8", width = 1.6f),
            IconPath("M5.5 10.5v8.2c0 1 .8 1.8 1.8 1.8h9.4c1 0 1.8-.8 1.8-1.8v-8.2", width = 1.6f),
        ),
        PdshIcon.BOX to listOf(
            IconPath("M12 3.2L4.2 7.4v9.2L12 20.8l7.8-4.2V7.4L12 3.2Z", width = 1.6f),
            IconPath("M4.2 7.4L12 11.6l7.8-4.2M12 11.6v9.2", width = 1.6f),
        ),
        PdshIcon.CALENDAR_CLOCK to listOf(
            IconPath("M4 6.5c0-1 .8-1.8 1.8-1.8h11.4c1 0 1.8.8 1.8 1.8V11M8 3v3M15 3v3M4 9.5h15M11.5 19.5H5.8c-1 0-1.8-.8-1.8-1.8V6.5", width = 1.6f),
            IconPath("M16.8 13a4 4 0 1 0 0 8a4 4 0 0 0 0 -8ZM16.8 15v2l1.4 1", width = 1.6f),
        ),
        PdshIcon.BRAIN to listOf(
            IconPath("M12 5.5c-1.1-1.3-3.2-1.4-4.5-.2-.7.6-1 1.5-.9 2.4-1.5.4-2.5 1.8-2.3 3.4.2 1.2.9 2.1 1.9 2.6-.5 1.4.2 3 1.6 3.7 1.3.6 2.8.2 3.7-.8L12 5.5Z", width = 1.6f),
            IconPath("M12 5.5c1.1-1.3 3.2-1.4 4.5-.2.7.6 1 1.5.9 2.4 1.5.4 2.5 1.8 2.3 3.4-.2 1.2-.9 2.1-1.9 2.6.5 1.4-.2 3-1.6 3.7-1.3.6-2.8.2-3.7-.8L12 5.5Z", width = 1.6f),
        ),
        PdshIcon.REPEAT to listOf(
            IconPath("M17 4.5l3 3-3 3M4 11.5V9.5c0-1.1.9-2 2-2h14", width = 1.6f),
            IconPath("M7 19.5l-3-3 3-3M20 12.5v2c0 1.1-.9 2-2 2H4", width = 1.6f),
        ),
        PdshIcon.CHECKMARK_SHIELD to listOf(
            IconPath("M12 3L4.5 6.2v5.3c0 4.6 3.1 7.9 7.5 9.5 4.4-1.6 7.5-4.9 7.5-9.5V6.2L12 3Z", width = 1.6f),
            IconPath("M8.8 12.2l2.2 2.2 4.4-4.6", width = 1.6f),
        ),
        PdshIcon.SLIDERS to listOf(
            IconPath("M4 6.5h4M12 6.5h8M4 12h10M18 12h2M4 17.5h6M14 17.5h6", width = 1.6f),
            IconPath("M10 4.5a2 2 0 1 0 0 4a2 2 0 0 0 0 -4ZM16 10a2 2 0 1 0 0 4a2 2 0 0 0 0 -4ZM12 15.5a2 2 0 1 0 0 4a2 2 0 0 0 0 -4Z", width = 1.6f),
        ),
        PdshIcon.KEY to listOf(
            IconPath("M8.5 15.5a4.5 4.5 0 1 1 3.2 -7.7a4.5 4.5 0 0 1 -3.2 7.7Z", width = 1.6f),
            IconPath("M12.2 11.8L20 4M17 7l2 2M14.8 9.2l1.8 1.8", width = 1.6f),
        ),
        PdshIcon.TRAY to listOf(
            IconPath("M4 13l1.6-7.2c.2-.9 1-1.5 1.9-1.5h9c.9 0 1.7.6 1.9 1.5L20 13v5.2c0 1-.8 1.8-1.8 1.8H5.8c-1 0-1.8-.8-1.8-1.8V13Z", width = 1.6f),
            IconPath("M4 13h4.5l1.5 2.2h4l1.5-2.2H20M8 8h8M7.5 10.5h9", width = 1.6f),
        ),
        PdshIcon.BOOK to listOf(
            IconPath("M6.5 3.5h11c.8 0 1.5.7 1.5 1.5v14.5c0 .8-.7 1.5-1.5 1.5h-11c-1.4 0-2.5-1.1-2.5-2.5V6c0-1.4 1.1-2.5 2.5-2.5Z", width = 1.6f),
            IconPath("M8.5 3.5v17.5M4 17.5c0-1.1.9-2 2-2h13", width = 1.6f),
        ),
        PdshIcon.DOC_PLUS to listOf(
            IconPath("M6 3.5h7.5l4 4V12M13.5 3.5v4h4M12 20H6V3.5", width = 1.6f),
            IconPath("M17 14v6M14 17h6", width = 1.6f),
        ),
        PdshIcon.ARROW_DOWN to listOf(
            IconPath("M12 5v14M6.8 13.8L12 19l5.2-5.2", width = 2.0f),
        ),
        PdshIcon.MINUS to listOf(
            IconPath("M5 12h14", width = 1.8f),
        ),
        PdshIcon.CIRCLE_OUTLINE to listOf(
            IconPath("M12 4.2a7.8 7.8 0 1 0 0 15.6a7.8 7.8 0 0 0 0 -15.6Z", width = 1.6f),
        ),
        PdshIcon.CIRCLE_HALF to listOf(
            IconPath("M12 4.2a7.8 7.8 0 1 0 0 15.6a7.8 7.8 0 0 0 0 -15.6Z", width = 1.6f),
            IconPath("M12 8.2a3.8 3.8 0 1 0 0 7.6a3.8 3.8 0 0 0 0 -7.6Z", filled = true),
        ),
        PdshIcon.COMPASS to listOf(
            IconPath("M12 3.2a8.8 8.8 0 1 0 0 17.6a8.8 8.8 0 0 0 0 -17.6Z", width = 1.7f),
            IconPath("M15.8 8.2L13.6 13.6L8.2 15.8L10.4 10.4Z", width = 1.5f),
        ),
    )
}

/** Caller-owned size, tint and accessibility description for a registered vector icon. */
@Composable
public fun PdshIconView(
    icon: PdshIcon,
    size: Dp,
    tint: Color,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val vector = remember(icon, tint) { PdshIcons.vector(icon, tint) }
    Image(
        imageVector = vector,
        contentDescription = contentDescription,
        modifier = modifier.size(size),
    )
}
