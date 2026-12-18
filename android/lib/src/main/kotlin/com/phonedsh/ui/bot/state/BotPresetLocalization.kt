// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.state

import com.phonedsh.bot.profile.BotProfile

/**
 * Localizes preset and default hardware Bot names for display when the app is in English,
 * without mutating the underlying persisted Bot profile record (`spec/ui/v1/pages/bot-drawer.md` §2).
 */
public fun localizedBotDisplayName(
    botId: String,
    rawName: String,
    isEnglish: Boolean,
): String {
    if (!isEnglish) return rawName
    val trimmed = rawName.trim()
    if (botId == BotProfile.DEVICE_HUB_PRESET_ID &&
        (trimmed.isEmpty() || trimmed == BotProfile.DEVICE_HUB_DEFAULT_NAME)
    ) {
        return "My Devices"
    }
    return when {
        trimmed == "小智 Bot" -> "XiaoZhi Bot"
        trimmed == "小智" -> "XiaoZhi"
        trimmed == "大肥鱼" -> "Big Fish"
        trimmed == "我的设备" -> "My Devices"
        trimmed == "Metalio 墨水屏" -> "Metalio E-Ink"
        trimmed.startsWith("Metalio 墨水屏") -> trimmed.replaceFirst("Metalio 墨水屏", "Metalio E-Ink")
        trimmed == "Android 电视" -> "Android TV"
        trimmed.startsWith("Android 电视") -> trimmed.replaceFirst("Android 电视", "Android TV")
        trimmed == "小智Link" -> "XiaoZhi Link"
        trimmed.startsWith("小智Link") -> trimmed.replaceFirst("小智Link", "XiaoZhi Link")
        else -> rawName
    }
}

/** Localizes default preset descriptions when the app is in English. */
public fun localizedBotDescription(
    botId: String,
    rawDescription: String,
    isEnglish: Boolean,
): String {
    if (!isEnglish) return rawDescription
    val trimmed = rawDescription.trim()
    if (botId == BotProfile.DEVICE_HUB_PRESET_ID &&
        (trimmed.isEmpty() || trimmed == BotProfile.DEVICE_HUB_DESCRIPTION)
    ) {
        return "Discover, pair, and manage your nearby smart hardware."
    }
    return rawDescription
}

/** Localizes host-generated `device_connect` troubleshooting labels in English mode. */
public fun localizedDeviceTroubleshootingLabel(
    code: String,
    rawLabel: String,
    isEnglish: Boolean,
): String {
    if (!isEnglish) return rawLabel
    return when (code.trim().lowercase()) {
        "permission_required" -> "Bluetooth scan permission required"
        "bluetooth" -> "Make sure the device is powered on and Bluetooth is enabled"
        "same_wifi" -> "Connect to the same Wi-Fi and enable network debugging"
        "manual_ip" -> "Connect manually by IP"
        "rescan" -> "Rescan nearby devices"
        else -> rawLabel
    }
}
