// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: user-facing UI-Venus failure model.
package com.phonedsh.venus

/**
 * A user-facing UI-Venus failure carrying a stable machine [code] and a
 * localized message, mirroring `Sources/PhoneDSHVenus/VenusFailure.swift`.
 */
public class VenusFailure(
    public val code: String,
    public val userMessage: String,
    public val requestId: String? = null,
    cause: Throwable? = null,
) : Exception(formatDescription(userMessage, requestId), cause) {

    public companion object {
        private fun formatDescription(userMessage: String, requestId: String?): String =
            if (requestId.isNullOrEmpty()) userMessage else "$userMessage（请求 $requestId）"
    }
}
