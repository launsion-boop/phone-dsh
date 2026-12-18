// phone-dsh — :net / com.phonedsh.account: the two tono deployments, switched as one value.
// SPDX-License-Identifier: MIT
//
// Kotlin end of spec/v1/tono-account.md §12 (P05, P18), mirroring
// `Sources/PhoneDSH/TonoAccount/TonoEnvironment.swift`. Account origin and cloud
// origin derive from one enumeration, and each deployment owns a distinct session
// secret key so credentials never cross environments.

package com.phonedsh.account

import com.phonedsh.gateway.TonoCloudResponsePolicy

/** The two tono deployments switched atomically per spec/v1/tono-account.md §12. */
enum class TonoEnvironment(
    val wire: String,
    val accountOrigin: String,
    val cloudOrigin: String,
    val sessionStoreKey: String,
    val zhTitle: String,
    val enTitle: String,
) {
    /** Release default and fallback for any unreadable preference (§12.3). */
    PRODUCTION(
        wire = "production",
        accountOrigin = TonoAccountProtocol.ACCOUNT_ORIGIN,
        cloudOrigin = TonoCloudResponsePolicy.CLOUD_ORIGIN,
        // Keeps the legacy Android key so existing installs stay signed in across upgrades (§12.2).
        sessionStoreKey = "tono-account.session",
        zhTitle = "生产环境",
        enTitle = "Production",
    ),

    /** Debug-only staging deployment (§12.5). */
    DEV(
        wire = "dev",
        accountOrigin = "https://account.dev.tonolive.cn",
        cloudOrigin = "https://pdsh.dev.tonolive.cn",
        sessionStoreKey = "tono-account.session.dev",
        zhTitle = "测试联调",
        enTitle = "Dev staging",
    ),
    ;

    val isDevelopment: Boolean get() = this == DEV

    companion object {
        const val PREFERENCE_KEY: String = "phone-dsh.tono.environment.v1"

        /** Required §12.5 warning when running against the dev deployment. */
        const val DEVELOPMENT_WARNING: String =
            "联调测试环境：仅账号/钱包/内购可用，模型与语音请切回生产"

        val DEFAULT: TonoEnvironment = PRODUCTION

        /** §12.3: absent or unrecognized preference falls back to production. */
        fun stored(raw: String?): TonoEnvironment =
            entries.firstOrNull { it.wire == raw } ?: DEFAULT
    }
}
