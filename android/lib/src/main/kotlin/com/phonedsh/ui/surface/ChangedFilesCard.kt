// The "已编辑 N 个文件" card under a closed turn's answer.
// SPDX-License-Identifier: MIT
//
// Mirror: `examples/probe-app/PhoneDSHProbe/NativeChangedFilesCard.swift`.
//
// What iOS draws, and what this card therefore draws:
//
//   * header 60 pt tall on the selector fill (`:44-46`), a 40 x 40 rounded glyph
//     box (`:19-29`), the title "已编辑 N 个文件" or "已编辑 <file>" when the turn
//     touched exactly one file (`:31-32`), and `+N -M` in the success/danger inks
//     (`:36-41`);
//   * a hairline, then the first four files, one row each: path in the tertiary
//     ink at 12 pt, `+n -m` in monospaced 11 pt (`:51-74`);
//   * when the turn touched more than four, one animated body with rows 5..N
//     *above* the toggle (`:12-14`, `:54-90`);
//   * a "全部 N 个文件" toggle whose chevron.down rotates 0°→180° in the same
//     motion.disclosure animation, and whose label becomes 收起 once open;
//   * the card is `colors.input` with a 0.5 pt border and a 12 pt radius (`:93-97`).
//
// The counts are *not* invented here: they come from the same line diff the iOS
// projector runs (`NativeTranscriptProjector.swift:240-254`), ported in
// [lineDelta] and covered by a parity test.
package com.phonedsh.ui.surface

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.ChatMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.disclosure.DisclosureKind
import com.phonedsh.ui.disclosure.DisclosureMotion
import com.phonedsh.ui.disclosure.DisclosureSpec
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType
import com.phonedsh.ui.theme.UiMotion

/** Test tag of the changed-files card. */
internal const val CHANGED_FILES_TAG: String = "pdsh.surface.changedFiles"

/** Test tag of one file row inside the card. */
internal const val CHANGED_FILES_ROW_TAG: String = "pdsh.surface.changedFiles.row"

/** Test tag of the animated body holding rows 5..N above the toggle. */
internal const val CHANGED_FILES_BODY_TAG: String = "pdsh.surface.changedFiles.body"

/** Test tag of the "全部 N 个文件" toggle. */
internal const val CHANGED_FILES_TOGGLE_TAG: String = "pdsh.surface.changedFiles.toggle"

/** Test tag of the toggle's rotating chevron. */
internal const val CHANGED_FILES_CHEVRON_TAG: String = "pdsh.surface.changedFiles.toggle.chevron"

/**
 * One file a closed turn changed (iOS `NativeChangedFile`).
 *
 * @param path the workspace-relative path, used to open the file.
 * @param display the line the card prints (iOS falls back to the path).
 * @param added lines the turn added (`+N`).
 * @param deleted lines the turn removed (`-N`).
 */
public data class ChatFileChange(
    public val path: String,
    public val display: String,
    public val added: Int,
    public val deleted: Int,
) {
    /** The file name shown when the turn touched exactly one file. */
    public val fileName: String get() = display.substringAfterLast('/')
}

/**
 * The card that lists the files a closed turn edited.
 *
 * @param changes the turn's files in projection order; empty hides the card.
 * @param modifier the row's placement.
 * @param onOpenFile the host's router for a path; the card never navigates.
 */
@Composable
public fun ChangedFilesCard(
    changes: List<ChatFileChange>,
    modifier: Modifier = Modifier,
    onOpenFile: (String) -> Unit = {},
) {
    ChangedFilesCardContent(
        changes = changes,
        modifier = modifier,
        onOpenFile = onOpenFile,
        onChevronRotationChanged = null,
    )
}

/**
 * [ChangedFilesCard] with a JVM-observable chevron rotation.
 *
 * The rotation is only a draw transform, so Compose semantics cannot read it.
 * The production overload passes `null`; this is the same observer seam
 * `PdshChevron` offers to hosts.
 */
@Composable
internal fun ChangedFilesCardWithChevronObserver(
    changes: List<ChatFileChange>,
    modifier: Modifier = Modifier,
    onOpenFile: (String) -> Unit = {},
    onChevronRotationChanged: (Float) -> Unit,
) {
    ChangedFilesCardContent(
        changes = changes,
        modifier = modifier,
        onOpenFile = onOpenFile,
        onChevronRotationChanged = onChevronRotationChanged,
    )
}

@Composable
private fun ChangedFilesCardContent(
    changes: List<ChatFileChange>,
    modifier: Modifier,
    onOpenFile: (String) -> Unit,
    onChevronRotationChanged: ((Float) -> Unit)?,
) {
    val files = mergeChangedFiles(changes)
    if (files.isEmpty()) return
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val shape = RoundedCornerShape(tokens.radius.card)
    // iOS keeps the fold in local state (`@State private var expanded`), so it is
    // screen state, not a projection: `remember` is the same lifetime.
    var expanded by remember { mutableStateOf(false) }
    val single = files.singleOrNull()
    val reducedMotion = rememberPlatformReducedMotion(expanded)
    // `interaction.md` §7 rule 1: the changed-file body folds with motion.disclosure.
    val bodySpec = DisclosureMotion.specFor(DisclosureKind.BODY, reducedMotion)
    val sizeSpec = disclosureAnimationSpec<IntSize>(bodySpec, tokens.motion)
    val fadeSpec = disclosureAnimationSpec<Float>(bodySpec, tokens.motion)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(CHANGED_FILES_TAG)
            .clip(shape)
            .background(tokens.colors.input)
            .border(width = tokens.stroke.hairline, color = tokens.colors.border, shape = shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // iOS header fill = `NativeChatTheme.selector` (#F5F6F7); the
                // approval-card token already carries that value on this side.
                .background(tokens.colors.approvalCard)
                .clickable(role = Role.Button) { onOpenFile(files.first().path) }
                // iOS fixes the header at 60pt with 10pt padding and a 40pt glyph box.
                .height(ChatMetrics.CHANGED_FILES_HEADER_HEIGHT_PT.dp)
                .padding(ChatMetrics.CHANGED_FILES_HEADER_INSET_PT.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ChatMetrics.CHANGED_FILES_HEADER_GAP_PT.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(ChatMetrics.CHANGED_FILES_HEADER_GLYPH_BOX_PT.dp)
                    .clip(RoundedCornerShape(ChatMetrics.CHANGED_FILES_HEADER_GLYPH_RADIUS_PT.dp))
                    .background(tokens.colors.input)
                    .border(
                        width = tokens.stroke.hairline,
                        color = tokens.colors.border,
                        shape = RoundedCornerShape(ChatMetrics.CHANGED_FILES_HEADER_GLYPH_RADIUS_PT.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                FileTypeGlyph(
                    path = single?.path ?: "Sources/code.swift",
                    size = ChatMetrics.CHANGED_FILES_HEADER_GLYPH_SIZE_PT.dp,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(ChatMetrics.CHANGED_FILES_TITLE_STACK_GAP_PT.dp)) {
                BasicText(
                    text = single?.let {
                        UiStrings.CHANGED_FILES_SINGLE.format(it.path.substringAfterLast('/'))
                    } ?: UiStrings.CHANGED_FILES_TITLE.format(files.size),
                    style = type.secondary.copy(
                        color = tokens.colors.primary,
                        fontWeight = FontWeight.Medium,
                        lineHeight = TextUnit.Unspecified,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(ChatMetrics.CHANGED_FILES_DIFF_COUNT_GAP_PT.dp)) {
                    BasicText(
                        text = "+${files.sumOf { it.added }}",
                        style = type.code.copy(
                            color = tokens.colors.success,
                            fontSize = ChatMetrics.CHANGED_FILES_HEADER_COUNT_SIZE_PT.sp,
                        ),
                    )
                    BasicText(
                        text = "-${files.sumOf { it.deleted }}",
                        style = type.code.copy(
                            color = tokens.colors.danger,
                            fontSize = ChatMetrics.CHANGED_FILES_HEADER_COUNT_SIZE_PT.sp,
                        ),
                    )
                }
            }
        }

        if (single == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(tokens.stroke.hairline)
                    .background(tokens.colors.border),
            )
            // The first four rows are always visible (`NativeChangedFilesCard.swift:14`).
            files.take(VISIBLE_FILES).forEach { file ->
                ChangedFileRow(file = file, onOpenFile = onOpenFile)
            }
            if (files.size > VISIBLE_FILES) {
                val toggle = if (expanded) {
                    UiStrings.CHANGED_FILES_COLLAPSE
                } else {
                    UiStrings.CHANGED_FILES_ALL.format(files.size)
                }
                // iOS renders rows 5..N *above* the toggle (`NativeChangedFilesCard.swift:54-90`):
                // one animated body that grows between row 4 and the control, so
                // expanding never moves anything above the toggle except by growing
                // (§7 rule 6).
                val body: @Composable () -> Unit = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(CHANGED_FILES_BODY_TAG),
                    ) {
                        files.drop(VISIBLE_FILES).forEach { file ->
                            ChangedFileRow(file = file, onOpenFile = onOpenFile)
                        }
                    }
                }
                if (bodySpec.snap) {
                    // Rule 5: the platform disabled animations; compose the end
                    // state directly instead of running a zero-duration transition.
                    if (expanded) body()
                } else {
                    AnimatedVisibility(
                        visible = expanded,
                        enter = expandVertically(
                            animationSpec = sizeSpec,
                            expandFrom = Alignment.Top,
                        ) + fadeIn(animationSpec = fadeSpec),
                        exit = shrinkVertically(
                            animationSpec = sizeSpec,
                            shrinkTowards = Alignment.Top,
                        ) + fadeOut(animationSpec = fadeSpec),
                    ) {
                        body()
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(CHANGED_FILES_TOGGLE_TAG)
                        .clickable(role = Role.Button) { expanded = !expanded }
                        .semantics(mergeDescendants = true) {
                            contentDescription = toggle
                            stateDescription = if (expanded) {
                                UiStrings.EXPANDED
                            } else {
                                UiStrings.COLLAPSED
                            }
                        }
                        // iOS toggle: 14 h / 10 v inset inside a 44 pt floor (`:84-86`).
                        .defaultMinSize(minHeight = ChatMetrics.CHANGED_FILES_ROW_MIN_HEIGHT_PT.dp)
                        .padding(horizontal = ChatMetrics.CHANGED_FILES_TOGGLE_INSET_H_PT.dp)
                        .padding(vertical = ChatMetrics.CHANGED_FILES_TOGGLE_INSET_V_PT.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ChatMetrics.CHANGED_FILES_TOGGLE_GAP_PT.dp),
                ) {
                    BasicText(
                        text = toggle,
                        style = type.caption.copy(color = tokens.colors.tertiary),
                    )
                    ChangedFilesChevron(
                        expanded = expanded,
                        spec = bodySpec,
                        tint = tokens.colors.tertiary,
                        onRotationChanged = onChevronRotationChanged,
                    )
                }
            }
        }
    }
}

/**
 * iOS rotates `chevron.down` 0°→180° inside the same `withAnimation` as the
 * body (`NativeChangedFilesCard.swift:77-81`), so it reads the BODY disclosure
 * spec, not `motion.chevron` (that one is the subagent 0°→90° mark).
 */
@Composable
private fun ChangedFilesChevron(
    expanded: Boolean,
    spec: DisclosureSpec,
    tint: Color,
    onRotationChanged: ((Float) -> Unit)?,
) {
    val target = if (expanded) 180f else 0f
    val animated by animateFloatAsState(
        targetValue = target,
        animationSpec = disclosureAnimationSpec<Float>(spec, LocalUiTokens.current.motion),
        label = "pdsh-changed-files-chevron",
    )
    val rotation = if (spec.snap) target else animated
    if (onRotationChanged != null) {
        SideEffect { onRotationChanged(rotation) }
    }
    PdshIconView(
        icon = PdshIcon.CHEVRON_DOWN,
        size = ChatMetrics.CHANGED_FILES_TOGGLE_CHEVRON_SIZE_PT.dp,
        tint = tint,
        contentDescription = null,
        modifier = Modifier
            .testTag(CHANGED_FILES_CHEVRON_TAG)
            .rotate(rotation),
    )
}

/** One file row (iOS `NativeChangedFilesCard` `:67`–`:78`). */
@Composable
private fun ChangedFileRow(file: ChatFileChange, onOpenFile: (String) -> Unit) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { onOpenFile(file.path) }
            .testTag(CHANGED_FILES_ROW_TAG)
            // iOS row: 14 h inset and a 44 pt floor *including* it
            // (`:68-70`), so the floor is outside the padding.
            .defaultMinSize(minHeight = ChatMetrics.CHANGED_FILES_ROW_MIN_HEIGHT_PT.dp)
            .padding(horizontal = ChatMetrics.CHANGED_FILES_ROW_INSET_H_PT.dp)
            .padding(vertical = ChatMetrics.CHANGED_FILES_ROW_INSET_V_PT.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ChatMetrics.CHANGED_FILES_ROW_GAP_PT.dp),
    ) {
        BasicText(
            text = file.display,
            style = type.caption.copy(color = tokens.colors.tertiary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(ChatMetrics.CHANGED_FILES_DIFF_COUNT_GAP_PT.dp)) {
            BasicText(
                text = "+${file.added}",
                style = type.code.copy(
                    color = tokens.colors.success,
                    fontSize = type.codeAction.fontSize,
                ),
            )
            BasicText(
                text = "-${file.deleted}",
                style = type.code.copy(
                    color = tokens.colors.danger,
                    fontSize = type.codeAction.fontSize,
                ),
            )
        }
    }
}

/**
 * Keep one row per workspace path, preserving first-touch order and the latest
 * successful write's display and line counts, matching the iOS turn projector.
 */
internal fun mergeChangedFiles(changes: List<ChatFileChange>): List<ChatFileChange> {
    val byPath = LinkedHashMap<String, ChatFileChange>()
    changes.forEach { change -> byPath[change.path] = change }
    return byPath.values.toList()
}

/**
 * The iOS line diff (`NativeTranscriptProjector.swift:240-254`): the longest
 * common subsequence of *lines*, then `added = new - common`, `deleted = old - common`.
 *
 * Ported literally, including its treatment of a missing old text as one empty
 * line (a `write` therefore reports `-1` for the line it replaced), because the
 * card's numbers are only right when they equal the iOS projection's.
 *
 * @param old the tool's `old_string` / `old_str`, or `null` for a create.
 * @param new the tool's `new_string` / `content` / `file_text`.
 * @return added then deleted line counts.
 */
public fun lineDelta(old: String?, new: String): Pair<Int, Int> {
    val oldLines = newlineComponents(old ?: "")
    val newLines = newlineComponents(new)
    if (oldLines.size.toLong() * newLines.size.toLong() > MAX_DIFF_CELLS) {
        // The iOS algorithm is O(n*m) in time and memory; so is this port. A file
        // too large to diff is reported wholesale instead of OOMing the transcript.
        return newLines.size to oldLines.size
    }
    val table = Array(oldLines.size + 1) { IntArray(newLines.size + 1) }
    for (i in oldLines.indices.reversed()) {
        for (j in newLines.indices.reversed()) {
            table[i][j] = if (oldLines[i] == newLines[j]) {
                table[i + 1][j + 1] + 1
            } else {
                maxOf(table[i + 1][j], table[i][j + 1])
            }
        }
    }
    val common = table[0][0]
    return (newLines.size - common) to (oldLines.size - common)
}

/**
 * Foundation's `components(separatedBy: .newlines)`: *every* newline character is
 * its own separator, so `\r\n` yields an empty component (the iOS algorithm sees
 * the same list) and an empty string yields one empty line.
 */
private fun newlineComponents(text: String): List<String> {
    val out = mutableListOf<String>()
    val current = StringBuilder()
    text.forEach { char ->
        if (char in NEWLINES) {
            out.add(current.toString())
            current.clear()
        } else {
            current.append(char)
        }
    }
    out.add(current.toString())
    return out
}

/** Rule 5: the platform animator duration scale is the only reduced-motion input. */
@Composable
private fun rememberPlatformReducedMotion(key: Any?): Boolean {
    val context = LocalContext.current
    return remember(key, context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
}

/** One contract motion for every property, or the contract's reduced-motion snap. */
private fun <T> disclosureAnimationSpec(spec: DisclosureSpec, motion: UiMotion): FiniteAnimationSpec<T> =
    if (spec.snap) {
        snap()
    } else {
        tween(durationMillis = spec.durationMs, easing = motion.easing(spec.curve))
    }

/** The four rows the iOS card shows before its "全部" toggle (`:12`). */
private const val VISIBLE_FILES: Int = 4

/** Largest old x new line pair matrix this port will allocate. */
private const val MAX_DIFF_CELLS: Long = 4_000_000

/** Foundation `CharacterSet.newlines`. */
private val NEWLINES: Set<Char> = setOf('\n', '\r', '\u000B', '\u000C', '\u0085', '\u2028', '\u2029')

// ---------------------------------------------------------------------------
// File-type color glyphs (mirroring iOS `FileTypeGlyph.swift` + DSHFile*/DSHCode*)
// ---------------------------------------------------------------------------

private enum class FileGlyphShape { SWIFT_BIRD, CODE_BADGE, DOCUMENT_PAGE }

private data class FileGlyphSpec(
    val shape: FileGlyphShape,
    val background: Color,
    val foreground: Color = Color.White,
    val label: String = "",
)

private val EXACT_CODE_NAMES: Map<String, String> = mapOf(
    ".bash_profile" to "shell", ".bashrc" to "shell", ".env" to "env",
    ".gitattributes" to "git", ".gitconfig" to "git", ".gitignore" to "git",
    ".gitmodules" to "git", ".mailmap" to "git", ".profile" to "shell",
    ".zprofile" to "shell", ".zshrc" to "shell", "bsdmakefile" to "makefile",
    "cmakelists.txt" to "cmake", "commit_editmsg" to "git",
    "compose.yaml" to "docker", "compose.yml" to "docker",
    "docker-compose.yaml" to "docker", "docker-compose.yml" to "docker",
    "dockerfile" to "docker", "gemfile" to "ruby", "gnumakefile" to "makefile",
    "guardfile" to "ruby", "makefile" to "makefile", "npm-shrinkwrap.json" to "node",
    "package-lock.json" to "node", "package.json" to "node", "podfile" to "ruby",
    "rakefile" to "ruby",
)

private val CODE_EXTENSIONS: Map<String, String> = mapOf(
    "bash" to "shell", "c" to "c", "c++" to "cpp", "cc" to "cpp", "cfg" to "ini",
    "cjs" to "javascript", "clj" to "clojure", "cljc" to "clojure", "cljs" to "clojure",
    "cmake" to "cmake", "cpp" to "cpp", "cs" to "csharp", "csh" to "shell", "css" to "css",
    "csx" to "csharp", "cts" to "typescript", "cxx" to "cpp", "dart" to "dart", "dtd" to "xml",
    "edn" to "clojure", "env" to "env", "erl" to "erlang", "es6" to "javascript",
    "escript" to "erlang", "ex" to "elixir", "exs" to "elixir", "fish" to "shell",
    "gemspec" to "ruby", "go" to "go", "gql" to "graphql", "graphql" to "graphql",
    "h" to "c", "h++" to "cpp", "hh" to "cpp", "hpp" to "cpp", "hrl" to "erlang",
    "hs" to "haskell", "hxx" to "cpp", "ini" to "ini", "ipp" to "cpp", "java" to "java",
    "js" to "javascript", "json" to "json", "json5" to "json", "jsonc" to "json",
    "jsx" to "react", "ksh" to "shell", "kt" to "kotlin", "kts" to "kotlin",
    "lhs" to "haskell", "lua" to "lua", "m" to "objective-c", "mak" to "makefile",
    "mjs" to "javascript", "mk" to "makefile", "mm" to "objective-c", "mts" to "typescript",
    "node" to "node", "pch" to "objective-c", "php" to "php", "php3" to "php",
    "php4" to "php", "php5" to "php", "phps" to "php", "phtml" to "php", "pl" to "perl",
    "plist" to "xml", "pm" to "perl", "pod" to "perl", "proto" to "protobuf",
    "ps1" to "powershell", "psd1" to "powershell", "psm1" to "powershell", "py" to "python",
    "pyi" to "python", "pyw" to "python", "pyx" to "python", "r" to "r", "rake" to "ruby",
    "rb" to "ruby", "rmd" to "r", "rs" to "rust", "sc" to "scala", "scala" to "scala",
    "sh" to "shell", "sol" to "solidity", "sql" to "sql", "svelte" to "svelte",
    "swift" to "swift", "t" to "perl", "tcsh" to "shell", "toml" to "toml", "tpp" to "cpp",
    "ts" to "typescript", "tsx" to "react", "vue" to "vue", "wasm" to "wasm",
    "wast" to "wasm", "wat" to "wasm", "xml" to "xml", "xsd" to "xml", "xsl" to "xml",
    "xslt" to "xml", "yaml" to "yaml", "yml" to "yaml", "zig" to "zig", "zsh" to "shell",
)

private val ANGULAR_SUFFIXES: List<String> = listOf(
    "component.ts", "component.html", "directive.ts", "service.ts",
    "module.ts", "pipe.ts", "guard.ts", "interceptor.ts",
)

private fun codeGlyphSpec(kind: String): FileGlyphSpec = when (kind) {
    "swift" -> FileGlyphSpec(FileGlyphShape.SWIFT_BIRD, Color(0xFFF05138), Color(0xFFFEFEFE))
    "kotlin" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF7F52FF), Color.White, "KT")
    "python" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF3776AB), Color(0xFFFFD43B), "PY")
    "typescript" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF007ACC), Color.White, "TS")
    "javascript" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFF0DB4F), Color(0xFF323330), "JS")
    "react" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF20232A), Color(0xFF61DAFB), "RX")
    "go" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF00ADD8), Color.White, "GO")
    "rust" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF2B2B2B), Color(0xFFF3E6DD), "RS")
    "java" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF0074BD), Color.White, "JV")
    "c" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF659AD2), Color.White, "C")
    "cpp" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF00599C), Color.White, "C+")
    "csharp" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF68217A), Color.White, "C#")
    "css" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF1572B6), Color.White, "CS")
    "shell" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF303642), Color(0xFF7EE787), ">_")
    "json" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF4A5568), Color.White, "{}")
    "yaml" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFCB171E), Color.White, "YM")
    "toml" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF9C4121), Color.White, "TM")
    "xml" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF005FAD), Color.White, "<>")
    "sql" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF336791), Color.White, "SQ")
    "docker" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF2496ED), Color.White, "DK")
    "git" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFF05032), Color.White, "GT")
    "ruby" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFCC342D), Color.White, "RB")
    "php" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF777BB4), Color.White, "PH")
    "vue" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF41B883), Color.White, "V")
    "svelte" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFFF3E00), Color.White, "SV")
    "angular" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFDD0031), Color.White, "NG")
    "dart" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF00C4B3), Color.White, "DT")
    "graphql" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFE10098), Color.White, "GQ")
    "node" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF539E43), Color.White, "ND")
    "wasm" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF654FF0), Color.White, "WA")
    "zig" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFE18A00), Color.White, "ZG")
    "objective-c" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF438EFF), Color.White, "OC")
    "scala" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFDC322F), Color.White, "SC")
    "lua" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF000080), Color.White, "LU")
    "perl" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF0073A1), Color.White, "PL")
    "haskell" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF5E5187), Color.White, "HS")
    "elixir" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF4B275F), Color.White, "EX")
    "clojure" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF63B132), Color.White, "CJ")
    "protobuf" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF4285F4), Color.White, "PB")
    "makefile" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF427819), Color.White, "MK")
    "cmake" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF064F8C), Color.White, "CM")
    "env" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFECD53F), Color(0xFF24292F), "EN")
    "ini" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF6E7781), Color.White, "IN")
    "powershell" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF2671BE), Color.White, "PS")
    "r" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF276DC3), Color.White, "R")
    "solidity" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFF363636), Color.White, "SL")
    "erlang" -> FileGlyphSpec(FileGlyphShape.CODE_BADGE, Color(0xFFA90533), Color.White, "ER")
    else -> FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF66666B), Color.White, "</>")
}

private fun fileGlyphSpecFor(path: String): FileGlyphSpec {
    val name = path.substringAfterLast('/').substringAfterLast('\\').lowercase()
    val ext = name.substringAfterLast('.', missingDelimiterValue = "")
    EXACT_CODE_NAMES[name]?.let { return codeGlyphSpec(it) }
    if (name.startsWith("dockerfile.")) return codeGlyphSpec("docker")
    if (name.startsWith(".env.")) return codeGlyphSpec("env")
    if (ANGULAR_SUFFIXES.any { name.endsWith(it) }) return codeGlyphSpec("angular")
    if (name.endsWith(".dockerfile")) return codeGlyphSpec("docker")
    CODE_EXTENSIONS[ext]?.let { return codeGlyphSpec(it) }
    if (name in setOf("changelog", "contributing", "readme")) {
        return FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF66666B), Color.White, "MD")
    }
    return when (ext) {
        "png", "jpg", "jpeg", "gif", "svg", "webp", "avif", "bmp", "ico", "tif", "tiff", "heic", "heif" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF0EA5E9), Color.White, "IMG")
        "pdf" -> FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFFE53935), Color.White, "PDF")
        "doc", "docx", "rtf", "odt", "pages" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF2B579A), Color.White, "DOC")
        "xls", "xlsx", "xlsm", "xlsb", "xlt", "xltx", "xltm", "ods", "ots", "fods", "numbers", "csv", "tsv" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF217346), Color.White, "XLS")
        "ppt", "pptx", "key" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFFD24726), Color.White, "PPT")
        "mp4", "mov", "m4v", "webm", "mkv", "avi", "mpg", "mpeg" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF8B5CF6), Color.White, "VID")
        "html", "htm" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFFE34F26), Color.White, "HTM")
        "md", "markdown", "mdx" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF66666B), Color.White, "MD")
        "scss", "sass", "less", "astro", "bat", "cmd" ->
            FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF66666B), Color.White, "</>")
        else -> FileGlyphSpec(FileGlyphShape.DOCUMENT_PAGE, Color(0xFF66666B), Color.White, "")
    }
}

private val SWIFT_BIRD_VECTOR: ImageVector by lazy {
    val bgPath = PathParser().parsePathString(
        "M126.33 34.06a39.32 39.32 0 0 0 -0.79 -7.83a28.78 28.78 0 0 0 -2.65 -7.58a28.84 28.84 0 0 0 -4.76 -6.32a23.42 23.42 0 0 0 -6.62 -4.55a27.27 27.27 0 0 0 -7.68 -2.53c-2.65 -0.51 -5.56 -0.51 -8.21 -0.76H30.25a45.46 45.46 0 0 0 -6.09 0.51a21.82 21.82 0 0 0 -5.82 1.52c-0.53 0.25 -1.32 0.51 -1.85 0.76a33.82 33.82 0 0 0 -5 3.28c-0.53 0.51 -1.06 0.76 -1.59 1.26a22.41 22.41 0 0 0 -4.76 6.32a23.61 23.61 0 0 0 -2.65 7.58a78.5 78.5 0 0 0 -0.79 7.83v60.39a39.32 39.32 0 0 0 0.79 7.83a28.78 28.78 0 0 0 2.65 7.58a28.84 28.84 0 0 0 4.76 6.32a23.42 23.42 0 0 0 6.62 4.55a27.27 27.27 0 0 0 7.68 2.53c2.65 0.51 5.56 0.51 8.21 0.76h63.22a45.08 45.08 0 0 0 8.21 -0.76a27.27 27.27 0 0 0 7.68 -2.53a30.13 30.13 0 0 0 6.62 -4.55a22.41 22.41 0 0 0 4.76 -6.32a23.61 23.61 0 0 0 2.65 -7.58a78.49 78.49 0 0 0 0.79 -7.83V34.06Z",
    ).toNodes()
    val birdPath = PathParser().parsePathString(
        "M85 96.5c-11.11 6.13 -26.38 6.76 -41.75 0.47A64.53 64.53 0 0 1 13.84 73a50 50 0 0 0 10.85 6.32c15.87 7.1 31.73 6.61 42.9 0c-15.9 -11.66 -29.4 -26.82 -39.46 -39.2a43.47 43.47 0 0 1 -5.29 -6.82c12.16 10.61 31.5 24 38.38 27.79a271.77 271.77 0 0 1 -27 -32.34a266.8 266.8 0 0 0 44.47 34.87c0.71 0.38 1.26 0.7 1.7 1a32.7 32.7 0 0 0 1.21 -3.51c3.71 -12.89 -0.53 -27.54 -9.79 -39.67C93.25 33.81 106 57.05 100.66 76.51c-0.14 0.53 -0.29 1 -0.45 1.55l0.19 0.22c10.59 12.63 7.68 26 6.35 23.5C101 91 90.37 94.33 85 96.5Z",
    ).toNodes()
    ImageVector.Builder(
        name = "DSHCodeSwift",
        defaultWidth = 20.dp,
        defaultHeight = 20.dp,
        viewportWidth = 128f,
        viewportHeight = 128f,
    )
        .addPath(pathData = bgPath, fill = SolidColor(Color(0xFFF05138)))
        .addPath(pathData = birdPath, fill = SolidColor(Color(0xFFFEFEFE)))
        .build()
}

@Composable
private fun FileTypeGlyph(
    path: String,
    size: Dp,
) {
    val spec = remember(path) { fileGlyphSpecFor(path) }
    when (spec.shape) {
        FileGlyphShape.SWIFT_BIRD -> {
            Image(
                imageVector = SWIFT_BIRD_VECTOR,
                contentDescription = null,
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(4.dp)),
            )
        }
        FileGlyphShape.CODE_BADGE -> {
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(4.dp))
                    .background(spec.background),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = spec.label,
                    style = TextStyle(
                        color = spec.foreground,
                        fontSize = if (spec.label.length <= 2) 8.sp else 7.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
            }
        }
        FileGlyphShape.DOCUMENT_PAGE -> {
            Box(
                modifier = Modifier.size(size),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(size)) {
                    val w = this.size.width
                    val h = this.size.height
                    val left = w * 0.12f
                    val right = w * 0.88f
                    val fold = w * 0.26f
                    val body = Path().apply {
                        moveTo(left, h * 0.08f)
                        lineTo(right - fold, h * 0.08f)
                        lineTo(right, h * 0.08f + fold)
                        lineTo(right, h * 0.92f)
                        lineTo(left, h * 0.92f)
                        close()
                    }
                    drawPath(body, spec.background)
                    val dogEar = Path().apply {
                        moveTo(right - fold, h * 0.08f)
                        lineTo(right, h * 0.08f + fold)
                        lineTo(right - fold, h * 0.08f + fold)
                        close()
                    }
                    drawPath(dogEar, Color.White.copy(alpha = 0.7f))
                }
                if (spec.label.isNotEmpty()) {
                    BasicText(
                        text = spec.label,
                        style = TextStyle(
                            color = spec.foreground,
                            fontSize = if (spec.label.length <= 2) 6.5.sp else 5.5.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}
