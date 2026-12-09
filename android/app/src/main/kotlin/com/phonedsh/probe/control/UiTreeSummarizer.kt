// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.control: pure-Kotlin UI tree summarizer (password-safe).
package com.phonedsh.probe.control

/** Bounds of one accessibility node in screen pixels. */
public data class UiNodeBounds(
    public val left: Int,
    public val top: Int,
    public val right: Int,
    public val bottom: Int,
) {
    public val centerX: Int get() = left + (right - left) / 2
    public val centerY: Int get() = top + (bottom - top) / 2
}

/** Platform-neutral snapshot of an AccessibilityNodeInfo tree for deterministic unit testing. */
public data class UiNodeSnapshot(
    public val className: String = "",
    public val text: String? = null,
    public val contentDescription: String? = null,
    public val viewIdResourceName: String? = null,
    public val clickable: Boolean = false,
    public val editable: Boolean = false,
    public val scrollable: Boolean = false,
    public val enabled: Boolean = true,
    public val visibleToUser: Boolean = true,
    public val isPassword: Boolean = false,
    public val bounds: UiNodeBounds = UiNodeBounds(0, 0, 0, 0),
    public val children: List<UiNodeSnapshot> = emptyList(),
)

/**
 * Produces a bounded, normalized (0..1000) summary of interactive or labeled UI elements.
 * Strictly filters out `isPassword == true` subtrees so secrets never enter model context.
 */
public object UiTreeSummarizer {
    public const val MAX_DEPTH: Int = 20
    public const val MAX_NODES: Int = 40
    public const val MAX_CHARS: Int = 2_000
    private const val MAX_LABEL_CHARS: Int = 64

    public fun summarize(
        root: UiNodeSnapshot?,
        screenWidth: Int,
        screenHeight: Int,
        maxDepth: Int = MAX_DEPTH,
        maxNodes: Int = MAX_NODES,
        maxChars: Int = MAX_CHARS,
    ): String {
        if (root == null || screenWidth <= 0 || screenHeight <= 0 || maxNodes <= 0 || maxChars <= 0) {
            return ""
        }
        val lines = ArrayList<String>()
        var totalChars = 0

        fun visit(node: UiNodeSnapshot, depth: Int) {
            if (depth > maxDepth || lines.size >= maxNodes || totalChars >= maxChars) return
            // Hard privacy boundary: never emit or traverse password fields.
            if (node.isPassword) return

            if (node.visibleToUser) {
                val label = sanitizeLabel(node.text) ?: sanitizeLabel(node.contentDescription)
                val interactive = node.clickable || node.editable || node.scrollable
                if (interactive || label != null) {
                    val shortClass = node.className.substringAfterLast('.').ifBlank { "View" }
                    val nx = ((node.bounds.centerX.toLong() * 1000L) / screenWidth.toLong()).toInt().coerceIn(0, 1000)
                    val ny = ((node.bounds.centerY.toLong() * 1000L) / screenHeight.toLong()).toInt().coerceIn(0, 1000)
                    val flags = buildList {
                        if (node.clickable) add("clickable")
                        if (node.editable) add("editable")
                        if (node.scrollable) add("scrollable")
                        if (!node.enabled) add("disabled")
                    }
                    val idSuffix = node.viewIdResourceName
                        ?.substringAfterLast('/')
                        ?.takeIf { it.isNotBlank() }
                        ?.let { "#${sanitizeLabel(it)?.take(32)}" }
                        .orEmpty()
                    val labelPart = if (label != null) " \"$label\"" else ""
                    val flagPart = if (flags.isNotEmpty()) " [${flags.joinToString(",")}]" else ""
                    val line = "$shortClass$idSuffix$labelPart @ ($nx,$ny)$flagPart"
                    val additional = line.length + if (lines.isEmpty()) 0 else 1
                    if (totalChars + additional <= maxChars) {
                        lines.add(line)
                        totalChars += additional
                    } else {
                        totalChars = maxChars
                        return
                    }
                }
            }
            for (child in node.children) {
                if (lines.size >= maxNodes || totalChars >= maxChars) break
                visit(child, depth + 1)
            }
        }

        visit(root, 0)
        return lines.joinToString("\n")
    }

    private fun sanitizeLabel(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val sb = StringBuilder(minOf(raw.length, MAX_LABEL_CHARS))
        var lastSpace = false
        for (ch in raw) {
            if (sb.length >= MAX_LABEL_CHARS) break
            if (ch.isWhitespace() || ch.isISOControl()) {
                if (!lastSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    lastSpace = true
                }
            } else {
                sb.append(ch)
                lastSpace = false
            }
        }
        val trimmed = sb.toString().trim()
        return trimmed.ifEmpty { null }
    }
}
