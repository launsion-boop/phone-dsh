// SPDX-License-Identifier: MIT

import UIKit

/// Which Bot's chat page the user is looking at right now (PC-20261215-bot-reply-notifications).
/// Set by the Bot page only while it is the selected tab and the scene is active.
/// The reply-notification source reads it as the contract's "visibility gate".
@MainActor
final class BotVisibleChat {
    static let shared = BotVisibleChat()
    private(set) var botID: String?

    func set(_ botID: String?) { self.botID = botID }

    func clear(_ botID: String) {
        if self.botID == botID { self.botID = nil }
    }

    /// True only when the app is foreground-active and this Bot's chat is shown.
    func isViewing(_ botID: String) -> Bool {
        self.botID == botID && UIApplication.shared.applicationState == .active
    }
}
