// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import java.util.Locale

/**
 * Customer-facing wording of the device-app install/manage journey
 * (`device-app.md` §12). No machine codes, digests, tool names, or host paths
 * leak into user-visible text.
 */
public object DeviceAppCustomerText {
    public const val EXIT_HINT: String = "长按确定键退出。"
    public const val UNKNOWN_DEVICE: String = "你的设备"

    internal const val INTERRUPTED: String = "传输中断，设备上原来的应用没有改变。要重试吗？"
    internal const val NOT_CONNECTED: String = "设备没连上，请靠近设备并确认蓝牙已开"
    internal const val NOT_INSTALL_TARGET: String = "这台设备不支持安装应用，可能需要先升级设备"
    internal const val GENERIC: String = "安装没有成功，设备上原来的应用没有改变。要重试吗？"
    internal const val UNRESOLVED: String =
        "没能确认设备上有没有装好。请靠近设备并确认蓝牙已开，然后让我再装一次；装不上也不会影响设备上原来的应用。"

    public val table: Map<String, String> = mapOf(
        "bad_request" to "设备没能理解这次传输，请稍后再试一次",
        "forbidden_path" to "这个应用里有设备不允许的文件，我改一下再装",
        "too_large" to "这个应用太大，设备放不下，我把它做小一点再装",
        "no_space" to "设备空间不够，请先删掉一个设备应用",
        "no_memory" to "设备现在装不下，请重启设备再试一次；设备上已有的应用都还在",
        "busy" to "设备正在传输另一个应用，稍后再试",
        "bad_session" to INTERRUPTED,
        "offset_mismatch" to INTERRUPTED,
        "hash_mismatch" to "传到设备上的内容和原来的不一致，没有安装，设备上原来的应用没有改变。要重试吗？",
        "digest_mismatch" to "设备上的内容和你确认的不一致，没有安装，设备上原来的应用没有改变。要重试吗？",
        "not_found" to "设备上找不到这个应用",
        "running" to "设备上的应用还开着，没能替换。请在设备上长按确定键退出后再试",
        "host_only" to "这一步只能由手机完成，没有改动设备",
        "declined" to "设备拒绝了这次安装，设备上原来的应用没有改变",
        "device_not_authorized" to "手机还没有获得在这台设备上装应用的许可，没有改动设备",
        "device_not_found" to "没找到这台设备，请到设备页面确认它还在列表里",
        "device_not_connected" to NOT_CONNECTED,
        "device_tools_missing" to NOT_INSTALL_TARGET,
        "device_protocol_mismatch" to NOT_INSTALL_TARGET,
        "device_info_failed" to "读不到设备的状态，请靠近设备并确认蓝牙已开",
        "stop_failed" to "设备上的应用停不下来，请在设备上长按确定键退出后再试",
        "call_failed" to INTERRUPTED,
        "transfer_interrupted" to INTERRUPTED,
        "too_many_resumes" to INTERRUPTED,
        "protocol" to INTERRUPTED,
        "not_executed" to INTERRUPTED,
        "link_busy" to "设备正在传输另一个应用，稍后再试",
        "cancelled" to "安装被取消了，设备上原来的应用没有改变",
        "invalid_bundle" to "应用内容没有通过检查，没有安装，我改一下再装",
        "commit_not_installed" to "没有装上，设备上原来的应用没有改变。要重试吗？",
        "not_installed" to "没有装上，设备上原来的应用没有改变。要重试吗？",
        "outcome_unknown" to UNRESOLVED,
    )

    public fun sentence(forCode: String): String = table[forCode] ?: GENERIC

    internal const val REMOVE_GENERIC: String = "没能删除，设备上的应用没有改变。要重试吗？"
    internal const val REMOVE_BUSY: String = "设备正忙着处理另一个应用，稍后再试"
    internal const val REMOVE_UNRESOLVED: String =
        "没能确认设备上有没有删掉。请靠近设备并确认蓝牙已开，然后让我再看一下；没删掉的话也不会有别的影响。"
    internal const val LIST_GENERIC: String = "读不到设备上的应用，请靠近设备并确认蓝牙已开"
    internal const val NOT_SUPPORTED: String = "这台设备不支持设备应用，可能需要先升级设备"

    public val removeTable: Map<String, String> = mapOf(
        "device_not_found" to table.getValue("device_not_found"),
        "device_not_connected" to NOT_CONNECTED,
        "device_tools_missing" to NOT_SUPPORTED,
        "device_protocol_mismatch" to NOT_SUPPORTED,
        "device_info_failed" to LIST_GENERIC,
        "not_found" to "设备上找不到这个应用，可能已经删掉了",
        "stop_failed" to table.getValue("stop_failed"),
        "running" to table.getValue("stop_failed"),
        "busy" to REMOVE_BUSY,
        "link_busy" to REMOVE_BUSY,
        "bad_request" to "设备没能理解这次操作，请稍后再试一次",
        "host_only" to table.getValue("host_only"),
        "declined" to "设备拒绝了这次删除，设备上的应用没有改变",
        "device_not_authorized" to "手机还没有获得在这台设备上操作应用的许可，没有改动设备",
        "call_failed" to REMOVE_GENERIC,
        "not_executed" to REMOVE_GENERIC,
        "protocol" to REMOVE_GENERIC,
        "transfer_interrupted" to REMOVE_GENERIC,
        "cancelled" to "删除被取消了，设备上的应用没有改变",
        "not_removed" to "没有删掉，设备上的应用没有改变。要重试吗？",
        "outcome_unknown" to REMOVE_UNRESOLVED,
    )

    public fun removeSentence(forCode: String): String = removeTable[forCode] ?: REMOVE_GENERIC

    public val listTable: Map<String, String> = mapOf(
        "device_not_found" to table.getValue("device_not_found"),
        "device_not_connected" to NOT_CONNECTED,
        "device_tools_missing" to NOT_SUPPORTED,
        "device_protocol_mismatch" to NOT_SUPPORTED,
        "device_info_failed" to LIST_GENERIC,
        "busy" to REMOVE_BUSY,
        "link_busy" to REMOVE_BUSY,
        "call_failed" to LIST_GENERIC,
        "not_executed" to LIST_GENERIC,
        "protocol" to LIST_GENERIC,
    )

    public fun listSentence(forCode: String): String = listTable[forCode] ?: LIST_GENERIC

    internal const val RUN_GENERIC: String = "没能打开，请确认设备在附近后再试一次"
    internal const val STOP_GENERIC: String = "没能停止，请在设备上长按确定键退出后再试"

    public val runTable: Map<String, String> = mapOf(
        "device_not_found" to table.getValue("device_not_found"),
        "device_not_connected" to NOT_CONNECTED,
        "device_tools_missing" to NOT_SUPPORTED,
        "not_found" to "设备上找不到这个应用，可能已经删掉了",
        "busy" to REMOVE_BUSY,
        "link_busy" to REMOVE_BUSY,
        "host_only" to table.getValue("host_only"),
        "run_failed" to RUN_GENERIC,
        "call_failed" to RUN_GENERIC,
        "not_executed" to RUN_GENERIC,
        "outcome_unknown" to "没能确认应用有没有打开，请看一下设备屏幕",
    )

    public fun runSentence(forCode: String): String = runTable[forCode] ?: RUN_GENERIC

    public fun stopSentence(forCode: String): String = when (forCode) {
        "device_not_connected" -> NOT_CONNECTED
        "link_busy", "busy" -> REMOVE_BUSY
        else -> STOP_GENERIC
    }

    public fun opened(title: String): String = "已打开「$title」。$EXIT_HINT"

    public fun stopped(title: String): String = "已停止「$title」。"

    public fun deleted(title: String): String = "已删除「$title」。"

    public const val DELETE_CONFIRMATION: String = "删除后不能恢复，需要的话让 Bot 重新做一个。"
    public const val EMPTY_DEVICE: String = "设备上还没有应用。让 Bot 给你做一个吧。"
    public const val PAGE_NOT_CONNECTED: String = "设备没连上，请靠近设备并确认蓝牙已开"

    public fun removed(title: String, wasRunning: Boolean): String =
        if (wasRunning) "已把「$title」停掉并从设备上删除。" else "已从设备上删除「$title」。"

    public fun listed(titles: List<Pair<String, Boolean>>): String {
        if (titles.isEmpty()) return "设备上现在没有设备应用。"
        val rows = titles.joinToString("\n") { (title, running) ->
            "「$title」" + if (running) "（正在运行）" else ""
        }
        return "设备上现在有 ${titles.size} 个设备应用：\n$rows"
    }

    public fun validation(code: String, path: String, line: Int): String {
        val reason = when (code) {
            "size" -> "文件太大、太多，或缺少 main.py / app.json"
            "lex" -> "有语法问题（引号、括号或缩进）"
            "fstring" -> "用了 f-string"
            "import" -> "导入了不允许的模块"
            "name" -> "用了不允许的名字"
            "underscore" -> "用了不允许的下划线名字"
            "perm" -> "用了没有声明权限的功能"
            "except" -> "except 写法会吞掉用户的退出"
            "exit_path" -> "没有读按键，用户无法退出"
            DeviceAppToolHost.MANIFEST_FAILURE_CODE -> "app.json 缺失或写法不对"
            else -> "没有通过检查"
        }
        val place = if (path.isEmpty()) "" else "（$path${if (line > 0) " 第 $line 行" else ""}）"
        return "检查没通过：$reason$place，改好后再检查一次"
    }

    public fun permission(perm: String): String = when (perm) {
        "audio" -> "喇叭"
        "mic" -> "麦克风"
        "battery" -> "电量"
        else -> perm
    }

    public fun sizeLine(files: Int, bytes: Int): String {
        val size = if (bytes < 1024) "$bytes 字节" else String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        return "共 $files 个文件，$size"
    }

    public fun installed(title: String, opened: Boolean): String =
        if (opened) {
            "已装好「$title」并已在设备上打开。$EXIT_HINT"
        } else {
            "已装好，但没能自动打开，请在设备上选「$title」打开。"
        }
}
