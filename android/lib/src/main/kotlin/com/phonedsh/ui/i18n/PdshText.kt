// Localizable text carried by non-Compose code and resolved at render time (i18n v1, README section 3.2).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.platform.LocalContext

/**
 * A piece of UI text that has not been turned into a sentence yet.
 *
 * State builders, hosts and view models produce a [PdshText]; the page calls [resolve] inside
 * composition (or the non-Compose overload for notifications and share text). Arguments of
 * [Res] and [Plural] may themselves be [PdshText] and resolve recursively. All variants are
 * data classes, so state tests can assert which message was chosen instead of comparing strings.
 */
@Immutable
public sealed interface PdshText {
    /** A `<string>` resource; [args] feed `%1$s`-style placeholders. */
    public data class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : PdshText

    /** A `<plurals>` resource selected by [count]; [args] feed placeholders (include [count] if the text shows it). */
    public data class Plural(
        @PluralsRes val id: Int,
        val count: Int,
        val args: List<Any> = emptyList(),
    ) : PdshText

    /** User data or already-localized text. Never translated. */
    public data class Raw(val text: String) : PdshText

    /** Compatibility bridge: a legacy Chinese constant translated through [PdshStrings]. */
    public data class Legacy(val zh: String) : PdshText
}

/** Resolves inside composition using the locale-pinned resources and flag of `PdshTheme`. */
@Composable
public fun PdshText.resolve(): String {
    val resources = LocalLocalizedResources.current
        ?: LocalContext.current.resources
    return resolve(resources, LocalAppLocale.current.isEnglish)
}

/** Resolves outside composition against [resources] already pinned to the wanted locale. */
public fun PdshText.resolve(resources: Resources, isEnglish: Boolean): String = when (this) {
    is PdshText.Raw -> text
    is PdshText.Legacy -> PdshStrings.localize(zh, isEnglish)
    is PdshText.Res -> {
        if (args.isEmpty()) resources.getString(id)
        else resources.getString(id, *resolveArgs(args, resources, isEnglish))
    }
    is PdshText.Plural -> {
        if (args.isEmpty()) resources.getQuantityString(id, count)
        else resources.getQuantityString(id, count, *resolveArgs(args, resources, isEnglish))
    }
}

private fun resolveArgs(args: List<Any>, resources: Resources, isEnglish: Boolean): Array<Any> =
    Array(args.size) { index ->
        when (val arg = args[index]) {
            is PdshText -> arg.resolve(resources, isEnglish)
            else -> arg
        }
    }
