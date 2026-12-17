// Unified app-level locale authority and Compose resource context wrapper (BUG-AND-711).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.i18n

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.util.Locale

/**
 * Resolved UI locale carried down the Compose tree by `PdshTheme`.
 *
 * - `languageId == "en"` forces English (`values/strings.xml`).
 * - `languageId == "zh"` forces Simplified Chinese (`values-zh-rCN/strings.xml`).
 * - `languageId == "system"` follows the device/system locale (Chinese for `zh*`, English otherwise).
 * - `languageId == null` keeps the established Chinese baseline for standalone tests that mount
 *   a component without a host preference, eliminating the `drawerNativeText(null)` vs
 *   `settingsNativeText(null)` split.
 */
@Immutable
public data class PdshAppLocale(
    public val languageId: String? = null,
    public val isEnglish: Boolean = false,
    public val locale: Locale = Locale.SIMPLIFIED_CHINESE,
)

/** Active resolved app locale inside `PdshTheme`. */
public val LocalAppLocale: ProvidableCompositionLocal<PdshAppLocale> =
    compositionLocalOf { PdshAppLocale() }

/**
 * Locale-pinned Android [Resources] provided by `PdshTheme`.
 *
 * Unlike `LocalContext`, a custom `CompositionLocal` is never overwritten by
 * Material `Popup` / `DropdownMenu` / `AlertDialog` sub-windows, so [pdshString]
 * resolves the active app locale consistently inside menus and dialogs too.
 */
public val LocalLocalizedResources: ProvidableCompositionLocal<Resources?> =
    compositionLocalOf { null }

/**
 * Resolves [languageId] (`"en"`, `"zh"`, `"system"`, or `null`) against [systemLocale]
 * into one canonical [PdshAppLocale].
 */
public fun resolvePdshAppLocale(
    languageId: String?,
    systemLocale: Locale = Locale.getDefault(),
): PdshAppLocale {
    val isEnglish = when (languageId?.lowercase(Locale.ROOT)) {
        "en" -> true
        "zh" -> false
        "system" -> !systemLocale.language.equals("zh", ignoreCase = true)
        else -> false
    }
    val targetLocale = if (isEnglish) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE
    return PdshAppLocale(
        languageId = languageId,
        isEnglish = isEnglish,
        locale = targetLocale,
    )
}

/**
 * Pure non-Composable helper: determines whether [languageId] resolves to English.
 *
 * When [languageId] is `"system"`, follows [systemLocale] (`zh*` -> Chinese, anything else -> English).
 * When [languageId] is `null`, falls back to [defaultToSystem]:
 * - `false` (default) preserves the deterministic Chinese baseline for standalone unit tests;
 * - `true` follows [systemLocale] for APIs like `UiStrings.settingsNativeText(null, ...)`
 *   when called outside a composition.
 */
public fun pdshIsEnglishForLanguage(
    languageId: String?,
    systemLocale: Locale = Locale.getDefault(),
    defaultToSystem: Boolean = false,
): Boolean = when (languageId?.lowercase(Locale.ROOT)) {
    "en" -> true
    "zh" -> false
    "system" -> !systemLocale.language.equals("zh", ignoreCase = true)
    null -> if (defaultToSystem) !systemLocale.language.equals("zh", ignoreCase = true) else false
    else -> !systemLocale.language.equals("zh", ignoreCase = true)
}

/**
 * Wraps [base] so `stringResource(...)` reads from [localizedContext]'s locale-pinned
 * `Resources` while preserving `baseContext` (so `Context.findActivity()` keeps walking
 * straight to the hosting `Activity`).
 */
public class LocalizedContextWrapper(
    base: Context,
    private val localizedContext: Context,
) : ContextWrapper(base) {
    override fun getResources(): Resources = localizedContext.resources

    override fun getAssets(): AssetManager = localizedContext.assets
}

/** Creates a locale-pinned [Configuration] copy without mutating the source. */
public fun Configuration.withPdshLocale(locale: Locale): Configuration =
    Configuration(this).apply { setLocale(locale) }

/**
 * Effective English flag inside a Composable.
 *
 * An explicit non-null [languageId] (`"en"`, `"zh"`, `"system"`) takes precedence;
 * otherwise reads [LocalAppLocale] provided by `PdshTheme`.
 */
@Composable
@ReadOnlyComposable
public fun pdshIsEnglish(languageId: String? = null): Boolean {
    if (languageId != null) {
        return pdshIsEnglishForLanguage(languageId, systemLocale = Locale.getDefault())
    }
    return LocalAppLocale.current.isEnglish
}

/** Returns [en] or [zh] according to the active [LocalAppLocale] (or explicit [languageId]). */
@Composable
@ReadOnlyComposable
public fun pdshText(
    zh: String,
    en: String,
    languageId: String? = null,
): String = if (pdshIsEnglish(languageId)) en else zh

/** Reads a standard Android string resource from the locale-pinned `PdshTheme` resources. */
@Composable
public fun pdshString(@StringRes resId: Int, vararg formatArgs: Any): String {
    val resources = LocalLocalizedResources.current
    if (resources != null) {
        return if (formatArgs.isEmpty()) resources.getString(resId)
        else resources.getString(resId, *formatArgs)
    }
    return if (formatArgs.isEmpty()) stringResource(resId) else stringResource(resId, *formatArgs)
}

/** Reads a `<plurals>` resource for [count] from the locale-pinned `PdshTheme` resources. */
@Composable
public fun pdshPlural(@PluralsRes id: Int, count: Int, vararg args: Any): String {
    val resources = LocalLocalizedResources.current ?: LocalContext.current.resources
    return if (args.isEmpty()) resources.getQuantityString(id, count)
    else resources.getQuantityString(id, count, *args)
}
