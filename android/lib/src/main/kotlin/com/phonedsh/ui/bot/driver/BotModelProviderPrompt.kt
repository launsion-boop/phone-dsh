// The "one step left" Bot prompt shown when an interactive send has no usable model provider.
// SPDX-License-Identifier: MIT
//
// The four constants are the Chinese baseline copy the rest of the app already
// renders; `PdshStrings.localizeBotPrompt` translates them for the English UI
// without changing the constants themselves.
package com.phonedsh.ui.bot.driver

/**
 * User-facing prompt surfaced when the user tries to send a Bot message while
 * no usable model provider is configured (aligned with iOS `BUG-IOS-210` and
 * DSH's 「还差一步：配好模型服务」).
 */
public data class BotModelProviderPrompt(
    public val title: String,
    public val detail: String,
    public val actionTitle: String,
) {
    public companion object {
        public val MISSING_PROVIDER: BotModelProviderPrompt = BotModelProviderPrompt(
            title = "还差一步：配好模型服务",
            detail = "先选一个模型服务并填好 API Key，就能开始和 Bot 对话。",
            actionTitle = "去配置",
        )

        public val MISSING_API_KEY: BotModelProviderPrompt = BotModelProviderPrompt(
            title = "还差一步：填写 API Key",
            detail = "当前选中的模型服务还没有可用的 API Key，配置后即可发送消息。",
            actionTitle = "去配置",
        )

        public val CLOUD_SIGN_IN_OR_PROVIDER: BotModelProviderPrompt = BotModelProviderPrompt(
            title = "还差一步：配好模型服务",
            detail = "请先登录 Tono 账号，或在模型服务中配置可用提供商与 API Key。",
            actionTitle = "去配置",
        )

        public val UNREADABLE_API_KEY: BotModelProviderPrompt = BotModelProviderPrompt(
            title = "无法读取 API Key",
            detail = "请解锁设备后重试，或在模型服务设置中重新填写密钥。",
            actionTitle = "去配置",
        )
    }
}
