// SPDX-License-Identifier: MIT
//
// Intentional dark-only hardware remote palette & localization strings:
// The TV remote & 6-axis motion controller intentionally renders a dark-only matte palette
// (`#0B0C0F` canvas, `#17191E` surface, `#252830` elevated controls) mirroring physical
// living-room remote hardware (Apple TV / DualSense dark aesthetic) and matching iOS
// `.preferredColorScheme(.dark)` to avoid glare in darkened living rooms.
// This full-screen remote overlay is intentionally dark-only rather than a light/dark
// settings form; all user-visible strings resolve through `UiStrings.settingsNativeText`.
package com.phonedsh.probe

import androidx.compose.ui.graphics.Color
import com.phonedsh.ui.UiStrings

internal object TvMotionPalette {
    val Background = Color(0xFF0B0C0F)
    val Surface = Color(0xFF17191E)
    val SurfaceElevated = Color(0xFF252830)
    val Border = Color(0x14FFFFFF)
    val AccentSlate = Color(0xFF323642)
    val AccentBlue = Color(0xFF3A78E0)
    val Green = Color(0xFF30D158)
    val Amber = Color(0xFFD99B26)
    val Red = Color(0xFFE5534B)
    val DangerText = Color(0xFFFF7A7E)
}

internal object TvMotionStrings {
    fun t(languageId: String?, zh: String, en: String): String =
        UiStrings.settingsNativeText(languageId, zh, en)

    // Tabs
    fun tabRemote(languageId: String?): String = t(languageId, "遥控", "Remote")
    fun tabApps(languageId: String?): String = t(languageId, "应用", "Apps")
    fun tabMotion(languageId: String?): String = t(languageId, "体感", "Motion")

    // Top bar & chrome
    fun close(languageId: String?): String = t(languageId, "关闭", "Close")
    fun tvRemoteTitle(languageId: String?): String = t(languageId, "电视遥控", "TV Remote")
    fun power(languageId: String?): String = t(languageId, "电源", "Power")
    fun done(languageId: String?): String = t(languageId, "完成", "Done")
    fun settings(languageId: String?): String = t(languageId, "设置", "Settings")

    // Connection editor & reconnect banner
    fun tvIpLabel(languageId: String?): String = t(languageId, "电视 IP", "TV IP")
    fun adbPortLabel(languageId: String?): String = t(languageId, "ADB 端口", "ADB Port")
    fun gamepadNameLabel(languageId: String?): String = t(languageId, "手柄名", "Name")
    fun applyReconnect(languageId: String?): String = t(languageId, "应用重连", "Reconnect")
    fun connectAdb(languageId: String?): String = t(languageId, "连接 ADB", "Connect ADB")
    fun connect(languageId: String?): String = t(languageId, "连接", "Connect")
    fun disconnectedBanner(languageId: String?, host: String, port: String): String {
        val displayHost = host.ifEmpty { t(languageId, "未填写 IP", "No IP") }
        return t(
            languageId,
            "未连接电视 ADB（$displayHost:$port）",
            "ADB disconnected ($displayHost:$port)",
        )
    }

    // Connection & motion status
    fun disconnected(languageId: String?): String = t(languageId, "未连接", "Disconnected")
    fun connecting(languageId: String?): String = t(languageId, "连接中…", "Connecting…")
    fun slotOnline(languageId: String?, slotIndex: Int): String =
        t(languageId, "${slotIndex + 1}P在线", "P${slotIndex + 1} Online")
    fun enterTvLanIp(languageId: String?): String =
        t(languageId, "请先填写电视局域网 IP 地址", "Enter the TV LAN IP address first")
    fun sensorUnavailable(languageId: String?): String =
        t(languageId, "当前设备不支持加速度/陀螺仪传感器", "Accelerometer/gyroscope unavailable on this device")

    // Remote pad: D-pad & Touchpad
    fun dpadMode(languageId: String?): String = t(languageId, "方向键", "D-Pad")
    fun touchpadMode(languageId: String?): String = t(languageId, "触控板", "Touchpad")
    fun touchpadHint(languageId: String?): String = t(languageId, "滑动导航 · 轻点确认", "Swipe to navigate · Tap OK")
    fun dpadUp(languageId: String?): String = t(languageId, "向上", "Up")
    fun dpadDown(languageId: String?): String = t(languageId, "向下", "Down")
    fun dpadLeft(languageId: String?): String = t(languageId, "向左", "Left")
    fun dpadRight(languageId: String?): String = t(languageId, "向右", "Right")
    fun dpadOk(languageId: String?): String = t(languageId, "确认", "OK")

    // Remote keys & rockers
    fun back(languageId: String?): String = t(languageId, "返回", "Back")
    fun home(languageId: String?): String = t(languageId, "主页", "Home")
    fun menu(languageId: String?): String = t(languageId, "菜单", "Menu")
    fun volumeDown(languageId: String?): String = t(languageId, "音量 -", "Vol -")
    fun mute(languageId: String?): String = t(languageId, "静音", "Mute")
    fun volumeUp(languageId: String?): String = t(languageId, "音量 +", "Vol +")
    fun rewind(languageId: String?): String = t(languageId, "快退", "Rew")
    fun playPause(languageId: String?): String = t(languageId, "播放 / 暂停", "Play / Pause")
    fun fastForward(languageId: String?): String = t(languageId, "快进", "Fwd")

    // Text input bar
    fun sendTextPlaceholder(languageId: String?): String = t(languageId, "输入文字发送到电视", "Send text to TV")
    fun send(languageId: String?): String = t(languageId, "发送", "Send")
    fun clear(languageId: String?): String = t(languageId, "清空", "Clear")
    fun clearedTvInputToast(languageId: String?): String = t(languageId, "已清空电视输入框", "Cleared TV input")

    // Live screen tab
    fun capturingScreenShort(languageId: String?): String = t(languageId, "截屏中…", "Capturing…")
    fun refreshScreen(languageId: String?): String = t(languageId, "刷新画面", "Refresh")
    fun autoRefreshOn(languageId: String?): String = t(languageId, "自动刷新中", "Auto On")
    fun autoRefresh(languageId: String?): String = t(languageId, "自动刷新", "Auto")
    fun liveScreenContentDesc(languageId: String?): String = t(languageId, "电视实时画面", "Live TV screen")
    fun capturingTvScreen(languageId: String?): String = t(languageId, "正在截取电视画面…", "Capturing TV screen…")
    fun screenConnectedPrompt(languageId: String?): String =
        t(languageId, "点击「刷新画面」查看电视屏幕，可直接在画面上点按与滑动", "Tap Refresh to capture TV screen and tap/swipe directly")
    fun screenDisconnectedPrompt(languageId: String?): String =
        t(languageId, "连接 ADB 后即可查看电视画面并直接点按", "Connect ADB to view and control the TV screen")
    fun screenGestureHint(languageId: String?): String =
        t(languageId, "轻点画面直接点击电视对应位置 · 滑动即远程滑动", "Tap to click TV · Drag to swipe")

    // Apps tab
    fun playOnTvDynamicApps(languageId: String?): String = t(languageId, "PlayOnTV 动态应用", "PlayOnTV Dynamic Apps")
    fun openLobby(languageId: String?): String = t(languageId, "打开大厅", "Open Lobby")
    fun webUrlPlaceholder(languageId: String?): String = t(languageId, "https://… 网页直投电视打开", "https://… open URL on TV")
    fun open(languageId: String?): String = t(languageId, "打开", "Open")
    fun appKindApp(languageId: String?): String = t(languageId, "应用", "App")
    fun appKindGame(languageId: String?): String = t(languageId, "游戏", "Game")
    fun launch(languageId: String?): String = t(languageId, "启动", "Launch")
    fun delete(languageId: String?): String = t(languageId, "删除", "Delete")
    fun cancel(languageId: String?): String = t(languageId, "取消", "Cancel")
    fun deleteAppDialogTitle(languageId: String?): String = t(languageId, "删除动态应用", "Delete Dynamic App")
    fun deleteAppDialogMessage(languageId: String?, appName: String): String =
        t(languageId, "确定要从电视删除「$appName」吗？", "Delete \"$appName\" from the TV?")
    fun searchInstalledApps(languageId: String?): String = t(languageId, "搜索已安装应用", "Search installed apps")
    fun loading(languageId: String?): String = t(languageId, "读取中…", "Loading…")
    fun refresh(languageId: String?): String = t(languageId, "刷新", "Refresh")
    fun loadingApps(languageId: String?): String = t(languageId, "读取应用中…", "Loading apps…")
    fun noMatchingApps(languageId: String?): String = t(languageId, "没有匹配的应用", "No matching apps")
    fun tapRefreshToLoadApps(languageId: String?): String =
        t(languageId, "点击「刷新」读取电视已安装应用", "Tap Refresh to load TV apps")
    fun launchedAppToast(languageId: String?, label: String): String =
        t(languageId, "已启动 $label", "Launched $label")
    fun systemSettings(languageId: String?): String = t(languageId, "系统设置", "Settings")
    fun openedSettingsToast(languageId: String?): String = t(languageId, "已打开系统设置", "Opened settings")
    fun wifiSettings(languageId: String?): String = t(languageId, "Wi-Fi 设置", "Wi-Fi")
    fun openedWifiToast(languageId: String?): String = t(languageId, "已打开 Wi-Fi 设置", "Opened Wi-Fi settings")
    fun wakeScreen(languageId: String?): String = t(languageId, "唤醒屏幕", "Wake")
    fun wokenUpToast(languageId: String?): String = t(languageId, "已唤醒屏幕", "Woken up")
    fun sleepStandby(languageId: String?): String = t(languageId, "熄屏待机", "Sleep")
    fun sleepToast(languageId: String?): String = t(languageId, "已熄屏", "Put to sleep")

    // Motion & Gamepad deck
    fun motionMode(languageId: String?): String = t(languageId, "体感", "Motion")
    fun gamepadMode(languageId: String?): String = t(languageId, "手柄", "Gamepad")
    fun primaryButton(languageId: String?): String = t(languageId, "主按键", "Primary")
    fun secondaryButton(languageId: String?): String = t(languageId, "副按键", "Secondary")
    fun sixAxisBadge(languageId: String?): String = t(languageId, "6轴", "6-Axis")
}
