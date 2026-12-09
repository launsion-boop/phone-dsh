// The answer body's renderer: paragraphs, headings, lists, quotes, fenced code,
// GFM tables and DSH's TeX extensions.
// SPDX-License-Identifier: MIT
//
// Mirror: `examples/probe-app/PhoneDSHProbe/NativeMarkdownBody.swift`.
//
// What iOS actually draws, and what this file therefore draws:
//
//   * blocks are a `VStack(spacing: 20)` (`NativeMarkdownBody.swift:27` +
//     `NativeChatTheme.messageParagraphSpacing`, `NativeChatTheme.swift:49`), so the
//     gap between two blocks is 20 pt, not the 5 pt a prose/code split used to leave;
//   * the PR22 message body is 16/24 from `HomeSpec.swift:47-48`;
//   * a table is a real table (`NativeMarkdownTable`, `:132-199`): header row in the
//     selector fill, one hairline under every cell, GFM column alignment;
//   * math is rendered by the native RaTeX span (`:108-111` display, `:285-290` inline); the
//     TeX source remains in the TextView backing text for selection and copying;
//   * raw HTML is literal text (`:293` `Text(value)`), never parsed and never a
//     WebView: `<b>` on screen is exactly the iOS output;
//   * a footnote reference is a small superscript (`:291-292`, 9 pt raised 6 pt).
package com.phonedsh.ui.surface

import android.content.ActivityNotFoundException
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.ChatMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.UiTokens

/** Test tag of the transcript's markdown body (one node per answer). */
internal const val MARKDOWN_BODY_TAG: String = "pdsh.surface.markdown.body"

/** Test tag of a GFM table inside an answer. */
internal const val MARKDOWN_TABLE_TAG: String = "pdsh.surface.markdown.table"

/** Test tag of a display-math block. */
internal const val MARKDOWN_MATH_TAG: String = "pdsh.surface.markdown.math"

/** Test tag of the visible notice shown when an external link cannot be opened. */
internal const val MARKDOWN_LINK_FAILURE_TAG: String = "pdsh.surface.markdown.link.failure"

/**
 * Opens [value] through the platform [uriHandler]. A missing handler activity or
 * a security refusal becomes a visible notice through [onFailure] instead of an
 * exception escaping the link tap.
 *
 * @return `true` when the platform accepted the URI.
 */
internal fun openMarkdownExternalUri(
    uriHandler: androidx.compose.ui.platform.UriHandler,
    value: String,
    onFailure: () -> Unit,
): Boolean = try {
    uriHandler.openUri(value)
    true
} catch (_: ActivityNotFoundException) {
    onFailure()
    false
} catch (_: SecurityException) {
    onFailure()
    false
}

/** The short notice under a block whose external link could not be opened. */
@Composable
internal fun MarkdownLinkFailureNotice(modifier: Modifier = Modifier) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag(MARKDOWN_LINK_FAILURE_TAG)
            .padding(top = tokens.geometry.bannerGap),
    ) {
        BasicText(
            text = UiStrings.MARKDOWN_LINK_OPEN_FAILED,
            style = type.caption.copy(color = tokens.colors.danger),
        )
    }
}

/**
 * Bounded LRU parse cache shared across `LazyColumn` recycling so scrolling a
 * transcript back and forth never re-parses Markdown on the UI thread (mirroring
 * iOS `NativeMarkdownParseCache.shared`).
 */
private object MarkdownParseCache {
    private const val MAX_ENTRIES = 128
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, List<MarkdownBlock>>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MarkdownBlock>>?): Boolean =
            size > MAX_ENTRIES
    }

    fun parse(markdown: String): List<MarkdownBlock> {
        synchronized(lock) {
            cache[markdown]?.let { return it }
        }
        val parsed = parseMarkdownOrPlain(markdown)
        synchronized(lock) {
            cache[markdown] = parsed
        }
        return parsed
    }
}

/**
 * Renders one answer body.
 *
 * @param markdown the projected answer text, parsed once per value (LRU-cached across scroll recycling).
 * @param modifier the row's placement.
 */
@Composable
public fun MarkdownBody(
    markdown: String,
    modifier: Modifier = Modifier,
    onOpenFile: ((String) -> Unit)? = null,
    onOpenResource: ((String) -> Unit)? = null,
    variant: MarkdownVariant = MarkdownVariant.NORMAL,
    imageSource: MarkdownImageSource? = null,
    cacheParse: Boolean = true,
) {
    val blocks = remember(markdown, cacheParse) {
        if (cacheParse) MarkdownParseCache.parse(markdown) else parseMarkdownOrPlain(markdown)
    }
    MarkdownBlocks(
        blocks = blocks,
        modifier = modifier,
        onOpenFile = onOpenFile,
        onOpenResource = onOpenResource,
        variant = variant,
        imageSource = imageSource,
    )
}

/**
 * Renders already-parsed [blocks]; the caller may reuse the parse across a
 * recomposition (the row remembers it).
 */
@Composable
internal fun MarkdownBlocks(
    blocks: List<MarkdownBlock>,
    modifier: Modifier = Modifier,
    onOpenFile: ((String) -> Unit)? = null,
    onOpenResource: ((String) -> Unit)? = null,
    variant: MarkdownVariant = MarkdownVariant.NORMAL,
    imageSource: MarkdownImageSource? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth().testTag(MARKDOWN_BODY_TAG),
    ) {
        blocks.forEachIndexed { index, block ->
            if (index > 0) {
                val prev = blocks[index - 1]
                val gap = when {
                    variant == MarkdownVariant.COMPACT -> ChatMetrics.MARKDOWN_COMPACT_BLOCK_SPACING_PT.dp
                    block is MarkdownBlock.Heading -> 14.dp
                    prev is MarkdownBlock.Paragraph && block is MarkdownBlock.ListBlock -> 7.dp
                    prev is MarkdownBlock.Heading -> 6.dp
                    else -> 10.dp
                }
                Spacer(Modifier.height(gap))
            }
            MarkdownBlockView(
                block = block,
                onOpenFile = onOpenFile,
                onOpenResource = onOpenResource,
                variant = variant,
                imageSource = imageSource,
                listDepth = 0,
            )
        }
    }
}

/** One block, dispatched with modern mobile typography and spacing. */
@Composable
private fun MarkdownBlockView(
    block: MarkdownBlock,
    onOpenFile: ((String) -> Unit)?,
    onOpenResource: ((String) -> Unit)?,
    variant: MarkdownVariant,
    imageSource: MarkdownImageSource?,
    listDepth: Int = 0,
) {
    val tokens = LocalUiTokens.current
    when (block) {
        is MarkdownBlock.Paragraph -> MarkdownInlineText(
            inlines = block.inlines,
            style = markdownBodyStyle(variant),
            onOpenFile = onOpenFile,
            onOpenResource = onOpenResource,
            variant = variant,
        )

        is MarkdownBlock.Heading -> MarkdownInlineText(
            inlines = block.inlines,
            style = headingStyle(block.level, variant),
            onOpenFile = onOpenFile,
            onOpenResource = onOpenResource,
            variant = variant,
        )

        is MarkdownBlock.Code -> CodeBlock(language = block.language, body = block.body)

        is MarkdownBlock.Math -> DisplayMath(latex = block.latex, variant = variant)

        is MarkdownBlock.Image -> MarkdownImageBlock(
            source = block.source,
            alt = block.alt,
            title = block.title,
            imageSource = imageSource,
            variant = variant,
        )

        is MarkdownBlock.Table -> MarkdownTable(
            header = block.header,
            rows = block.rows,
            alignments = block.alignments,
            onOpenFile = onOpenFile,
            onOpenResource = onOpenResource,
            variant = variant,
        )

        is MarkdownBlock.ListBlock -> {
            val startPad = when {
                variant == MarkdownVariant.COMPACT -> ChatMetrics.MARKDOWN_LIST_COMPACT_INDENT_PT.dp
                listDepth == 0 -> 2.dp
                else -> 14.dp
            }
            val itemGap = if (variant == MarkdownVariant.COMPACT) {
                ChatMetrics.MARKDOWN_COMPACT_LIST_STACK_SPACING_PT.dp
            } else {
                6.dp
            }
            val markerGap = if (variant == MarkdownVariant.COMPACT) 6.dp else 8.dp
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = startPad),
                verticalArrangement = Arrangement.spacedBy(itemGap),
            ) {
                block.items.forEachIndexed { index, item ->
                    Column(verticalArrangement = Arrangement.spacedBy(itemGap)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(markerGap),
                            verticalAlignment = Alignment.Top,
                        ) {
                            when {
                                item.checked != null -> TaskCheckboxMarker(
                                    checked = item.checked,
                                    compact = variant == MarkdownVariant.COMPACT,
                                    accentColor = tokens.colors.accent,
                                    borderColor = tokens.colors.secondary.copy(alpha = 0.45f),
                                )
                                block.ordered -> BasicText(
                                    text = "${block.start + index}.",
                                    style = markdownBodyStyle(variant).copy(
                                        color = tokens.colors.secondary,
                                        fontWeight = FontWeight.Medium,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    modifier = Modifier
                                        .widthIn(min = if (variant == MarkdownVariant.COMPACT) 16.dp else 20.dp)
                                        .wrapContentWidth(Alignment.End),
                                )
                                else -> BulletDotMarker(
                                    depth = listDepth,
                                    compact = variant == MarkdownVariant.COMPACT,
                                    color = tokens.colors.secondary,
                                )
                            }
                            val image = item.imageBlock
                            if (image != null) {
                                MarkdownImageBlock(
                                    source = image.source,
                                    alt = image.alt,
                                    title = image.title,
                                    imageSource = imageSource,
                                    variant = variant,
                                )
                            } else {
                                MarkdownInlineText(
                                    inlines = item.inlines,
                                    style = markdownBodyStyle(variant),
                                    modifier = Modifier.weight(1f),
                                    onOpenFile = onOpenFile,
                                    onOpenResource = onOpenResource,
                                    variant = variant,
                                )
                            }
                        }
                        item.children.forEach { child ->
                            MarkdownBlockView(
                                block = child,
                                onOpenFile = onOpenFile,
                                onOpenResource = onOpenResource,
                                variant = variant,
                                imageSource = imageSource,
                                listDepth = listDepth + 1,
                            )
                        }
                    }
                }
            }
        }

        is MarkdownBlock.Quote -> {
            val quoteShape = RoundedCornerShape(
                topStart = 2.dp,
                bottomStart = 2.dp,
                topEnd = 8.dp,
                bottomEnd = 8.dp,
            )
            val barColor = tokens.colors.secondary.copy(alpha = 0.45f)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(quoteShape)
                    .background(tokens.colors.code)
                    .drawBehind {
                        val width = 3.dp.toPx()
                        drawRoundRect(
                            color = barColor,
                            topLeft = Offset.Zero,
                            size = Size(width, size.height),
                            cornerRadius = CornerRadius(width / 2f, width / 2f),
                        )
                    }
                    .padding(
                        start = if (variant == MarkdownVariant.COMPACT) 10.dp else 13.dp,
                        end = if (variant == MarkdownVariant.COMPACT) 8.dp else 10.dp,
                        top = if (variant == MarkdownVariant.COMPACT) 4.dp else 8.dp,
                        bottom = if (variant == MarkdownVariant.COMPACT) 4.dp else 8.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(
                    if (variant == MarkdownVariant.COMPACT) 4.dp else 6.dp,
                ),
            ) {
                block.blocks.forEach { child ->
                    MarkdownBlockView(
                        block = child,
                        onOpenFile = onOpenFile,
                        onOpenResource = onOpenResource,
                        variant = variant,
                        imageSource = imageSource,
                        listDepth = listDepth,
                    )
                }
            }
        }

        MarkdownBlock.Rule -> Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = if (variant == MarkdownVariant.COMPACT) 3.dp else 4.dp)
                .height(1.dp)
                .background(tokens.colors.border),
        )
    }
}

/** Crisp vector bullet dot aligned with the first text line's optical center. */
@Composable
private fun BulletDotMarker(
    depth: Int,
    compact: Boolean,
    color: Color,
) {
    val lineBoxHeight = if (compact) 18.dp else 24.dp
    val slotWidth = if (compact) 8.dp else 10.dp
    val dotDiameter = if (compact) 4.dp else 5.dp
    Canvas(
        modifier = Modifier
            .width(slotWidth)
            .height(lineBoxHeight),
    ) {
        val radius = dotDiameter.toPx() / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        when {
            depth == 0 -> drawCircle(color = color, radius = radius, center = center)
            depth == 1 -> drawCircle(
                color = color,
                radius = radius,
                center = center,
                style = Stroke(width = 1.25.dp.toPx()),
            )
            else -> {
                val side = radius * 1.8f
                drawRoundRect(
                    color = color,
                    topLeft = Offset(center.x - side / 2f, center.y - side / 2f),
                    size = Size(side, side),
                    cornerRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx()),
                )
            }
        }
    }
}

/** Crisp vector checkbox for GFM task list items. */
@Composable
private fun TaskCheckboxMarker(
    checked: Boolean,
    compact: Boolean,
    accentColor: Color,
    borderColor: Color,
) {
    val lineBoxHeight = if (compact) 18.dp else 24.dp
    val boxSize = if (compact) 13.dp else 15.dp
    Box(
        modifier = Modifier
            .width(boxSize)
            .height(lineBoxHeight),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(boxSize)) {
            val corner = 4.dp.toPx()
            if (checked) {
                drawRoundRect(
                    color = accentColor,
                    cornerRadius = CornerRadius(corner, corner),
                )
                val path = Path().apply {
                    moveTo(size.width * 0.24f, size.height * 0.52f)
                    lineTo(size.width * 0.43f, size.height * 0.71f)
                    lineTo(size.width * 0.77f, size.height * 0.31f)
                }
                drawPath(
                    path = path,
                    color = Color.White,
                    style = Stroke(
                        width = 1.8.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            } else {
                val strokePx = 1.25.dp.toPx()
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(strokePx / 2f, strokePx / 2f),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = CornerRadius(corner, corner),
                    style = Stroke(width = strokePx),
                )
            }
        }
    }
}

/** Normal messages use the provider body role; compact thinking uses native 13pt leading. */
@Composable
internal fun markdownBodyStyle(variant: MarkdownVariant = MarkdownVariant.NORMAL): TextStyle {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    return when (variant) {
        MarkdownVariant.NORMAL -> type.homeBody.copy(color = tokens.colors.primary)
        MarkdownVariant.COMPACT -> type.secondary.copy(
            color = tokens.colors.tertiary,
            lineHeight = TextUnit.Unspecified,
        )
    }
}

/** Balanced mobile heading hierarchy inside chat bubbles and previews. */
@Composable
private fun headingStyle(level: Int, variant: MarkdownVariant): TextStyle {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    if (variant == MarkdownVariant.COMPACT) {
        return type.secondary.copy(
            color = tokens.colors.primary,
            fontWeight = FontWeight.SemiBold,
            lineHeight = TextUnit.Unspecified,
        )
    }
    return when (level) {
        1 -> type.homeBody.copy(
            color = tokens.colors.primary,
            fontSize = 20.sp,
            lineHeight = 27.sp,
            fontWeight = FontWeight.Bold,
        )
        2 -> type.homeBody.copy(
            color = tokens.colors.primary,
            fontSize = 18.sp,
            lineHeight = 25.sp,
            fontWeight = FontWeight.Bold,
        )
        3 -> type.homeBody.copy(
            color = tokens.colors.primary,
            fontSize = 16.5.sp,
            lineHeight = 23.sp,
            fontWeight = FontWeight.SemiBold,
        )
        4 -> type.homeBody.copy(
            color = tokens.colors.primary,
            fontSize = 15.5.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.SemiBold,
        )
        else -> type.homeBody.copy(
            color = tokens.colors.primary,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** One table cell's text, with the GFM column alignment (`:227-241`). */
@Composable
private fun cellStyle(align: MarkdownTableAlign?, header: Boolean, variant: MarkdownVariant): TextStyle {
    val tokens = LocalUiTokens.current
    return markdownBodyStyle(variant).copy(
        fontSize = if (variant == MarkdownVariant.COMPACT) 12.sp else 14.sp,
        lineHeight = if (variant == MarkdownVariant.COMPACT) TextUnit.Unspecified else 20.sp,
        fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
        color = tokens.colors.primary,
        textAlign = when (align) {
            MarkdownTableAlign.CENTER -> TextAlign.Center
            MarkdownTableAlign.RIGHT -> TextAlign.End
            else -> TextAlign.Start
        },
    )
}

/**
 * A crisp rounded GFM table card (`MARKDOWN_TABLE_TAG`): header row on subtle
 * banner tint, hairline dividers, zero-subcomposition layout (smooth inside
 * `LazyColumn`), horizontal scroll when 3+ columns need breathing room.
 */
@Composable
internal fun MarkdownTable(
    header: List<List<MarkdownInline>>,
    rows: List<List<List<MarkdownInline>>>,
    alignments: List<MarkdownTableAlign?>,
    onOpenFile: ((String) -> Unit)? = null,
    onOpenResource: ((String) -> Unit)? = null,
    variant: MarkdownVariant = MarkdownVariant.NORMAL,
) {
    val tokens = LocalUiTokens.current
    val columns = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0)
    if (columns <= 0) return
    val tableShape = RoundedCornerShape(10.dp)
    val cellPadH = if (variant == MarkdownVariant.COMPACT) 8.dp else 12.dp
    val cellPadV = if (variant == MarkdownVariant.COMPACT) 5.dp else 8.dp
    val scrollable = columns >= 3

    @Composable
    fun TableRow(cells: List<List<MarkdownInline>>, isHeader: Boolean, isLast: Boolean) {
        Row(
            modifier = Modifier
                .then(if (scrollable) Modifier.width(IntrinsicSize.Max) else Modifier.fillMaxWidth())
                .background(if (isHeader) tokens.colors.codeBanner else tokens.colors.surface)
                .drawBehind {
                    if (!isLast) {
                        val stroke = tokens.stroke.hairline.toPx()
                        drawLine(
                            color = tokens.colors.border,
                            start = Offset(0f, size.height - stroke / 2f),
                            end = Offset(size.width, size.height - stroke / 2f),
                            strokeWidth = stroke,
                        )
                    }
                },
        ) {
            for (index in 0 until columns) {
                val cellModifier = if (scrollable) {
                    Modifier.widthIn(min = 96.dp, max = 220.dp)
                } else {
                    Modifier.weight(1f)
                }
                Box(
                    modifier = cellModifier.padding(horizontal = cellPadH, vertical = cellPadV),
                ) {
                    MarkdownInlineText(
                        inlines = cells.getOrNull(index).orEmpty(),
                        style = cellStyle(alignments.getOrNull(index), isHeader, variant),
                        onOpenFile = onOpenFile,
                        onOpenResource = onOpenResource,
                        variant = variant,
                    )
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(MARKDOWN_TABLE_TAG)
            .clip(tableShape)
            .border(tokens.stroke.hairline, tokens.colors.border, tableShape),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (scrollable) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
        ) {
            TableRow(header, isHeader = true, isLast = rows.isEmpty())
            rows.forEachIndexed { idx, rowCells ->
                TableRow(rowCells, isHeader = false, isLast = idx == rows.lastIndex)
            }
        }
    }
}

/**
 * Display math: the iOS block is a horizontal `ScrollView` around the typeset
 * label (`NativeMarkdownBody.swift:109-111`), so a long formula scrolls instead of
 * wrapping.
 */
@Composable
private fun DisplayMath(latex: String, variant: MarkdownVariant) {
    val style = markdownBodyStyle(variant)
    val type = LocalUiType.current
    val codeFontFamily = if (variant == MarkdownVariant.COMPACT) FontFamily.Monospace else type.code.fontFamily
    val codeFontSize = if (variant == MarkdownVariant.COMPACT) {
        ChatMetrics.MARKDOWN_COMPACT_INLINE_CODE_SIZE_PT.sp
    } else {
        (type.code.fontSize.value + ChatMetrics.MARKDOWN_INLINE_CODE_SIZE_OFFSET_PT).sp
    }
    MarkdownMathTextView(
        inlines = listOf(MarkdownInline.Math(latex)),
        style = style,
        codeFontFamily = codeFontFamily,
        codeFontSize = codeFontSize,
        displayMode = true,
        testTag = MARKDOWN_MATH_TAG,
    )
}

/** One text run with inline spans; shared by paragraphs, headings, lists and cells. */
@Composable
internal fun MarkdownInlineText(
    inlines: List<MarkdownInline>,
    style: TextStyle,
    modifier: Modifier = Modifier,
    onOpenFile: ((String) -> Unit)? = null,
    onOpenResource: ((String) -> Unit)? = null,
    variant: MarkdownVariant = MarkdownVariant.NORMAL,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val uriHandler = LocalUriHandler.current
    val codeFontFamily = if (variant == MarkdownVariant.COMPACT) {
        FontFamily.Monospace
    } else {
        type.code.fontFamily
    }
    val codeFontSize = if (variant == MarkdownVariant.COMPACT) {
        ChatMetrics.MARKDOWN_COMPACT_INLINE_CODE_SIZE_PT.sp
    } else {
        (type.code.fontSize.value + ChatMetrics.MARKDOWN_INLINE_CODE_SIZE_OFFSET_PT).sp
    }
    if (containsMarkdownMath(inlines)) {
        MarkdownMathTextView(
            inlines = inlines,
            style = style,
            codeFontFamily = codeFontFamily,
            codeFontSize = codeFontSize,
            modifier = modifier,
            onOpenFile = onOpenFile,
            onOpenResource = onOpenResource,
        )
        return
    }
    val linkFailure = remember(inlines) { mutableStateOf(false) }
    val openExternal: (String) -> Unit = { value ->
        openMarkdownExternalUri(uriHandler, value) { linkFailure.value = true }
    }
    val text = remember(
        inlines,
        style,
        codeFontSize,
        codeFontFamily,
        variant,
        tokens,
        uriHandler,
        onOpenFile,
        onOpenResource,
    ) {
        annotatedInlines(
            inlines,
            style,
            codeFontFamily,
            codeFontSize,
            tokens,
            openExternal,
            onOpenFile,
            onOpenResource,
        )
    }
    if (linkFailure.value) {
        Column(modifier = modifier) {
            BasicText(text = text, style = style)
            MarkdownLinkFailureNotice()
        }
    } else {
        BasicText(text = text, style = style, modifier = modifier)
    }
}

/** Builds the annotated string for a run of inline parts. */
private fun annotatedInlines(
    inlines: List<MarkdownInline>,
    style: TextStyle,
    codeFontFamily: FontFamily?,
    codeFontSize: TextUnit,
    tokens: UiTokens,
    openExternal: (String) -> Unit,
    onOpenFile: ((String) -> Unit)?,
    onOpenResource: ((String) -> Unit)?,
): AnnotatedString {
    val builder = AnnotatedString.Builder()
    // The spans must start from the block's own size: the math script and the
    // footnote reference are sized relative to it (an unspecified size would leave
    // both at 100 %).
    val base = SpanStyle(
        color = style.color,
        fontSize = style.fontSize,
        fontWeight = style.fontWeight,
        fontStyle = style.fontStyle,
    )
    builder.appendInlines(
        inlines,
        base,
        codeFontFamily,
        codeFontSize,
        tokens,
        openExternal,
        onOpenFile,
        onOpenResource,
    )
    return builder.toAnnotatedString()
}

private fun AnnotatedString.Builder.appendInlines(
    inlines: List<MarkdownInline>,
    span: SpanStyle,
    codeFontFamily: FontFamily?,
    codeFontSize: TextUnit,
    tokens: UiTokens,
    openExternal: (String) -> Unit,
    onOpenFile: ((String) -> Unit)?,
    onOpenResource: ((String) -> Unit)?,
) {
    inlines.forEach { part ->
        when (part) {
            is MarkdownInline.Text -> withStyle(span) { append(part.text) }
            is MarkdownInline.Strong -> appendInlines(
                part.children,
                span.merge(SpanStyle(fontWeight = FontWeight.Bold)),
                codeFontFamily,
                codeFontSize,
                tokens,
                openExternal,
                onOpenFile,
                onOpenResource,
            )
            is MarkdownInline.Emphasis -> appendInlines(
                part.children,
                span.merge(SpanStyle(fontStyle = FontStyle.Italic)),
                codeFontFamily,
                codeFontSize,
                tokens,
                openExternal,
                onOpenFile,
                onOpenResource,
            )
            is MarkdownInline.Delete -> appendInlines(
                part.children,
                span.merge(SpanStyle(textDecoration = TextDecoration.LineThrough)),
                codeFontFamily,
                codeFontSize,
                tokens,
                openExternal,
                onOpenFile,
                onOpenResource,
            )
            is MarkdownInline.Code -> withStyle(
                span.merge(
                    SpanStyle(
                        fontFamily = codeFontFamily ?: FontFamily.Monospace,
                        fontSize = codeFontSize,
                        background = tokens.colors.inlineCode,
                    ),
                ),
            ) { append(part.code) }
            is MarkdownInline.Link -> {
                val target = markdownLinkTarget(part.destination)
                if (
                    target == null ||
                    (target is MarkdownLinkTarget.WorkspacePath && onOpenFile == null) ||
                    (target is MarkdownLinkTarget.ResourceUri && onOpenResource == null)
                ) {
                    appendInlines(
                        part.children,
                        span,
                        codeFontFamily,
                        codeFontSize,
                        tokens,
                        openExternal,
                        onOpenFile,
                        onOpenResource,
                    )
                } else {
                    val listener = LinkInteractionListener {
                        when (target) {
                            is MarkdownLinkTarget.Uri -> openExternal(target.value)
                            is MarkdownLinkTarget.WorkspacePath -> onOpenFile?.invoke(target.value)
                            is MarkdownLinkTarget.ResourceUri -> onOpenResource?.invoke(target.value)
                        }
                    }
                    pushLink(
                        LinkAnnotation.Url(
                            part.destination,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = tokens.colors.accent,
                                    textDecoration = TextDecoration.Underline,
                                ),
                            ),
                            linkInteractionListener = listener,
                        ),
                    )
                    appendInlines(
                        part.children,
                        span,
                        codeFontFamily,
                        codeFontSize,
                        tokens,
                        openExternal,
                        onOpenFile,
                        onOpenResource,
                    )
                    pop()
                }
            }
            is MarkdownInline.Image -> withStyle(
                span.merge(SpanStyle(color = tokens.colors.tertiary, fontStyle = FontStyle.Italic)),
            ) { append(part.alt) }
            is MarkdownInline.Footnote -> withStyle(
                span.merge(
                    SpanStyle(
                        fontSize = ChatMetrics.MARKDOWN_FOOTNOTE_SIZE_PT.sp,
                        baselineShift = BaselineShift(
                            ChatMetrics.MARKDOWN_FOOTNOTE_BASELINE_OFFSET_PT / span.fontSize.value,
                        ),
                    ),
                ),
            ) { append("[${part.id}]") }
            // Math-containing paragraphs are dispatched to MarkdownMathTextView.
            // Keep TeX source as a literal fallback if this builder is reused directly.
            is MarkdownInline.Math -> withStyle(span) { append(part.latex) }
        }
    }
}
