// phone-dsh — :app: the 网页搜索 page's facts and writes.
// SPDX-License-Identifier: MIT
//
// The page (`android/lib/.../WebSearchSettingsPage.kt`) is a projection of these
// facts; its five write gestures arrive as `PdshHostAction`s and land in
// [WebSearchSettingsStore]. The facts never carry the key: only its state and at
// most four trailing characters. `spec/v1/gateway-independent-search.md` §5.

package com.phonedsh.probe

import com.phonedsh.account.TonoAccountKeySource
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.WebSearchFacts
import com.phonedsh.ui.page.WebSearchFailureReason
import com.phonedsh.ui.page.WebSearchMode

/**
 * Projects the stored settings and this launch's grant into the page facts.
 *
 * @param store the installed settings, or `null` when this host cannot write them.
 * @param officialEnabled whether this launch mounted the official follow-model grant.
 * @param modelConfigured whether the launch names a model service at all.
 * @param proxyRequested whether the launch allows host-injected keys.
 * @param engineStarted whether the engine runs.
 */
internal fun webSearchFacts(
    store: WebSearchSettingsStore?,
    officialEnabled: Boolean,
    modelConfigured: Boolean,
    proxyRequested: Boolean,
    engineStarted: FactState,
): WebSearchFacts {
    val modelSearchSupported = when {
        officialEnabled -> FactState.YES
        modelConfigured -> FactState.NO
        else -> FactState.UNKNOWN
    }
    if (store == null) {
        return WebSearchFacts(
            mode = WebSearchMode.FOLLOW_MODEL,
            modelSearchSupported = modelSearchSupported,
            noModelProfile = !modelConfigured,
            hasCredential = if (officialEnabled) FactState.YES else FactState.UNKNOWN,
            writable = FactState.NO,
            readOnlyReason = WEB_SEARCH_STORE_MISSING,
            engineStarted = engineStarted,
        )
    }
    val read = store.read()
    val searchApi = when (read) {
        WebSearchSettingsRead.Absent -> false
        is WebSearchSettingsRead.Stored -> read.settings.mode == WebSearchSettingsMode.SEARCH_API
        // An unreadable document is shown as the page's own service, so its
        // 删除这个搜索服务 row is there to recover from it.
        WebSearchSettingsRead.Unreadable -> true
    }
    if (!searchApi) {
        return WebSearchFacts(
            mode = WebSearchMode.FOLLOW_MODEL,
            modelSearchSupported = modelSearchSupported,
            noModelProfile = !modelConfigured,
            hasCredential = if (officialEnabled) FactState.YES else FactState.UNKNOWN,
            writable = FactState.YES,
            engineStarted = engineStarted,
        )
    }
    val keyState = store.keyState()
    val plan = WebSearchLaunchPlan.resolve(
        settings = read,
        independentKey = { keyState },
        accountCovers = { base -> TonoAccountKeySource.usesAccount(base, TonoAccountHost.activeSession()) },
        proxyRequested = proxyRequested,
        official = { null },
    )
    return WebSearchFacts(
        mode = WebSearchMode.SEARCH_API,
        modelSearchSupported = modelSearchSupported,
        noModelProfile = !modelConfigured,
        hasCredential = when (keyState) {
            is ApiKeyState.Valid -> FactState.YES
            ApiKeyState.Absent -> FactState.NO
            is ApiKeyState.Invalid, is ApiKeyState.Unreadable -> FactState.UNKNOWN
        },
        keyTail = store.keyTail(),
        launchWarning = (plan as? WebSearchLaunchPlan.Off)?.reason,
        failure = when {
            read == WebSearchSettingsRead.Unreadable -> WebSearchFailureReason.CONFIG_UNREADABLE
            keyState is ApiKeyState.Invalid || keyState is ApiKeyState.Unreadable ->
                WebSearchFailureReason.KEY_UNREADABLE
            else -> null
        },
        writable = FactState.YES,
        engineStarted = engineStarted,
    )
}

/** The UI receives only a confirmed, non-secret address. Null fails closed. */
internal fun webSearchSavedBase(store: WebSearchSettingsStore?): String? = when (val read = store?.read()) {
    WebSearchSettingsRead.Absent -> ""
    is WebSearchSettingsRead.Stored -> read.settings.baseUrl
    WebSearchSettingsRead.Unreadable, null -> null
}

/** Normalizes an address draft per `spec/ui/v1/web-search-address-lifecycle.md`. */
internal fun normalizeWebSearchAddressDraft(raw: String): String =
    WebSearchSettingsStore.normalizeAddressDraft(raw)

/**
 * Atomically updates/keeps the search address and replaces the key in one locked
 * transaction (`GAP-44`), leaving the old address and key untouched on failure.
 */
internal fun commitWebSearchAddressAndKey(
    store: WebSearchSettingsStore?,
    rawAddress: String,
    rawKey: String,
    expectedBase: String?,
): WebSearchWriteResult {
    if (store == null) return WebSearchWriteResult(WEB_SEARCH_STORE_MISSING, false)
    return store.commitAddressAndKey(rawAddress, rawKey, expectedBase)
}

/**
 * Performs one 网页搜索 write, or returns `null` when [action] is not one.
 *
 * The returned line is the note bar's; it never contains the key.
 * When [pendingAddress] is supplied alongside [PdshHostAction.CommitWebSearchKey],
 * the address and key are committed atomically without touching the old slot on failure.
 */
internal fun handleWebSearchAction(
    action: PdshHostAction,
    store: WebSearchSettingsStore?,
    expectedBase: String? = null,
    pendingAddress: String? = null,
): WebSearchWriteResult? {
    val isWrite = action is PdshHostAction.SetWebSearchMode ||
        action is PdshHostAction.CommitWebSearchAddress ||
        action is PdshHostAction.CommitWebSearchKey ||
        action === PdshHostAction.ClearWebSearchKey ||
        action === PdshHostAction.RemoveWebSearchConfiguration
    if (!isWrite) return null
    if (store == null) return WebSearchWriteResult(WEB_SEARCH_STORE_MISSING, false)
    return when (action) {
        is PdshHostAction.SetWebSearchMode -> store.setMode(
            when (action.mode) {
                WebSearchMode.FOLLOW_MODEL -> WebSearchSettingsMode.FOLLOW_MODEL
                WebSearchMode.SEARCH_API -> WebSearchSettingsMode.SEARCH_API
            },
        )
        is PdshHostAction.CommitWebSearchAddress -> store.commitAddress(action.address)
        is PdshHostAction.CommitWebSearchKey -> when {
            pendingAddress != null -> store.commitAddressAndKey(pendingAddress, action.key, expectedBase)
            expectedBase == null -> WebSearchWriteResult("无法确认搜索地址，本次未保存密钥", false)
            else -> store.commitKey(action.key, expectedBase)
        }
        PdshHostAction.ClearWebSearchKey -> store.clearKey()
        PdshHostAction.RemoveWebSearchConfiguration -> store.remove()
        else -> null
    }
}

private const val WEB_SEARCH_STORE_MISSING: String =
    "本宿主没有安装网页搜索配置存储，网页搜索和抓取只能沿用官方 DeepSeek 模型服务的密钥。"
