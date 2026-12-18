// SPDX-License-Identifier: MIT
package com.phonedsh.bot.wake

import com.phonedsh.bot.routines.RoutineError
import com.phonedsh.bot.store.sha256

/**
 * The one-time opening turn for a newly created Bot (`Sources/PhoneDSHBot/Wake/BotOnboarding.swift`).
 *
 * The item is a durable held message, not a new turn-origin or session kind:
 * `WakeInbox` dedupes it by `requestId`, and `wakeHeldMessages` opens a normal
 * visible chat turn exactly like every other held delivery.
 */
public object BotOnboarding {
    public const val VERSION: Int = 1
    public const val KIND: String = "onboarding"

    public const val PROMPT: String =
        "这是你被创建后的第一次开场，只做一次。\n\n" +
            "先读你自己的描述和本轮 runtime-context 里的事实：名字、职责、队友名单、记忆索引、已启用的例行任务。然后判断你现在确实能做的两三件事。\n\n" +
            "回复要求：\n" +
            "1. 用 show_next_steps 给出 2–3 个真实可执行的建议动作，选项值写成用户会直接说的话；如果你是主 Bot 或设备管家（如「我的设备」），且当前没有已连接的硬件设备，把「连接附近设备」作为其中一项（选项值写成「帮我扫描附近可以连接的设备」），点选即可直接扫描并连接；\n" +
            "2. 正文一句话说明你是谁、能做什么，不复述描述原文，不罗列工具清单；\n" +
            "3. 不要问「接下来做什么」，用卡片代替提问；\n" +
            "4. 本回合不受“回复最多 2 句”的长度限制，但也别超过 3 句。\n\n" +
            "之后按正常回合流程走，不要再重发开场卡。"

    public fun hasPending(inbox: WakeInbox): Boolean =
        runCatching { inbox.items() }.getOrDefault(emptyList()).any {
            it.kind == KIND && it.state == WakeInboxState.PENDING
        }

    public fun item(botId: String, now: Long): WakeInboxItem {
        val trimmed = botId.trim()
        if (trimmed.isEmpty()) {
            throw RoutineError.InvalidHeldItem("onboarding requires a bot id")
        }
        val digest = sha256("onboarding:$trimmed:$VERSION".toByteArray(Charsets.UTF_8))
        return WakeInboxItem(
            id = "onboarding-$trimmed-v$VERSION",
            kind = KIND,
            fromAgentName = "Phone DSH",
            title = "创建后的开场",
            text = PROMPT,
            requestId = BotTurnOrigin.heldRequestId(digest),
            createdAt = now,
        )
    }
}
