// phone-dsh — :engine / com.phonedsh.engine: the navigation whitelist (§15-3).
// SPDX-License-Identifier: MIT
//
// The page may navigate only inside the one loopback origin. Everything else —
// another port on 127.0.0.1, a public host, `file:`, `content:`, `javascript:`,
// `data:` — is blocked in WebViewClient.shouldOverrideUrlLoading. Pure Kotlin so
// the rule is unit-tested on the JVM; WebViewEngine owns the callback.

package com.phonedsh.engine

import com.phonedsh.loopback.normalizeDirectModelOrigin

/**
 * Decides whether one navigation or subresource URL belongs to [origin] (or,
 * for non-main-frame subresource requests when `pdsh.model.proxy=false`, the
 * single explicit [directModelOrigin]).
 *
 * Top-level main-frame navigation (`isForMainFrame == true`) and all frame
 * navigations (`shouldOverrideUrlLoading`) strictly require the loopback
 * [origin] (or `blob:` URLs minted by it); [directModelOrigin] never permits
 * navigating the document off loopback.
 *
 * [origin] is the exact string from LoopbackEndpoint.origin: `http://127.0.0.1`
 * plus the bound port, no trailing slash. Matching is a string boundary check,
 * never a prefix-only match: `http://127.0.0.1:1234.evil.test/` is not the origin
 * `http://127.0.0.1:1234`.
 */
class NavigationPolicy(
    private val origin: String,
    directModelOrigin: String? = null,
) {
    private val allowedDirectModelOrigin: String? = if (directModelOrigin == null) {
        null
    } else {
        requireNotNull(normalizeDirectModelOrigin(directModelOrigin)) {
            "directModelOrigin must be http(s)://host[:port], was '$directModelOrigin'"
        }
    }

    init {
        require(origin.startsWith("http://") && !origin.endsWith("/")) {
            "origin must be http://host:port without a trailing slash, was '$origin'"
        }
    }

    /**
     * True for the loopback [origin] root, any path below it, origin `blob:` URLs,
     * and — strictly when `isForMainFrame == false` — [directModelOrigin] if configured.
     */
    fun isAllowed(url: String?, isForMainFrame: Boolean = true): Boolean {
        if (url.isNullOrEmpty()) return false
        if (matchesOrigin(url, origin)) return true
        // `blob:http://127.0.0.1:PORT/<uuid>` is minted by this origin; the Web UI
        // uses it for document previews. The embedded origin is checked verbatim.
        if (url.startsWith("blob:$origin/")) return true
        if (!isForMainFrame) {
            val direct = allowedDirectModelOrigin
            if (direct != null && normalizeDirectModelOrigin(url) == direct) return true
        }
        return false
    }

    /** The inverse of [isAllowed], for call sites that read better that way. */
    fun isBlocked(url: String?, isForMainFrame: Boolean = true): Boolean =
        !isAllowed(url, isForMainFrame = isForMainFrame)

    /** True only when a document navigation target belongs to the loopback [origin]. */
    fun isNavigationAllowed(url: String?): Boolean = isAllowed(url, isForMainFrame = true)

    /**
     * Evaluates `WebViewClient.shouldOverrideUrlLoading`: returns `true` (block)
     * for every target outside the loopback [origin], including [directModelOrigin].
     *
     * Main-frame and sub-frame navigations share the same loopback-only rule so
     * neither a top-level document nor a sub-frame can navigate off [origin].
     */
    @Suppress("UNUSED_PARAMETER")
    fun shouldOverrideUrlLoading(url: String?, isForMainFrame: Boolean = true): Boolean =
        !isNavigationAllowed(url)

    private fun matchesOrigin(url: String, allowedOrigin: String): Boolean {
        if (url == allowedOrigin) return true
        if (url.length > allowedOrigin.length && url.startsWith(allowedOrigin)) {
            val boundary = url[allowedOrigin.length]
            if (boundary == '/' || boundary == '?' || boundary == '#') return true
        }
        return false
    }
}
