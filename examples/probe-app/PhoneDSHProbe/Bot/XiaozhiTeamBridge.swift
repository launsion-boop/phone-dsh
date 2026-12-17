// SPDX-License-Identifier: MIT
// The App side of the Xiaozhi access tools: the team, tasks (sent as the
// user's own chat messages), progress, approvals, device scans and the
// read-only workspace, all through the one BotRuntimeComposition.
// Contract: docs/protocol-changes/PC-20261213-xiaozhi-mcp-access.md.

import Foundation
import PhoneDSHBot

final class XiaozhiTeamBridge: XiaozhiTeamPort, @unchecked Sendable {
    static let agentName = "小智"
    /// Chat nonces of messages Xiaozhi sent; the history captions those rows.
    static let noncePrefix = "xiaozhi-"

    static func isFromXiaozhi(nonce: String?) -> Bool {
        nonce?.hasPrefix(noncePrefix) == true
    }

    /// The last task Xiaozhi handed each Bot, in memory only: progress after
    /// an App restart falls back to the Bot's own last reply.
    @MainActor private var assignments: [String: XiaozhiAssignment] = [:]

    func bots() async throws -> [XiaozhiBotSummary] {
        try await onMain { composition in
            let roster = try await composition.profileStore.roster()
            let bots = roster.visibleBots
            let snapshots = await composition.xiaozhiSnapshots(bots.map(\.id))
            return bots.map { bot in
                let snapshot = snapshots[bot.id]
                return XiaozhiBotSummary(
                    id: bot.id, name: bot.name, isMain: bot.id == roster.mainBotID,
                    busy: snapshot?.busy ?? false,
                    pendingApprovals: snapshot?.pendingApprovals.count ?? 0)
            }
        }
    }

    func assign(botID: String, task: String) async throws -> XiaozhiAssignment {
        try await onMain { [weak self] composition in
            guard let self else { throw XiaozhiWorkspaceError("DSH Bot 已关闭。") }
            guard try await composition.profileStore.profile(id: botID) != nil else {
                throw XiaozhiWorkspaceError("没有找到这个 Bot。")
            }
            let busy = await composition.xiaozhiSnapshots([botID])[botID]?.busy ?? false
            let nonce = Self.noncePrefix + UUID().uuidString.lowercased()
            let assignment = XiaozhiAssignment(
                requestID: nonce, botID: botID, task: task, startedAt: Date(),
                state: busy ? .queued : .running)
            self.assignments[botID] = assignment
            // The chat send can last as long as the turn; the voice call
            // returns now and progress is read from the Bot itself.
            Task { @MainActor [weak self, weak composition] in
                guard let composition else { return }
                var failure: String?
                do {
                    switch try await composition.xiaozhiSendAsUser(botID: botID, text: task, nonce: nonce) {
                    case .accepted, .duplicate: break
                    case .stale(let reason), .rejected(let reason): failure = reason
                    }
                } catch {
                    failure = String(describing: error).prefix(160).description
                }
                if let failure, self?.assignments[botID]?.requestID == nonce {
                    self?.assignments[botID]?.state = .failed(failure)
                }
            }
            return assignment
        }
    }

    func progress(botID: String) async throws -> XiaozhiBotProgress {
        try await onMain { [weak self] composition in
            let roster = try await composition.profileStore.roster()
            guard let profile = roster.bots.first(where: { $0.id == botID }) else {
                throw XiaozhiWorkspaceError("没有找到这个 Bot。")
            }
            let snapshot = await composition.xiaozhiSnapshots([botID], detailFor: botID)[botID]
            var assignment = self?.assignments[botID]
            // The task's state is read from the Bot: busy means it is working
            // on it; idle with a reply since the task was sent means done.
            if var current = assignment, current.state != .completed {
                if case .failed = current.state {
                } else if snapshot?.busy == true {
                    current.state = .running
                } else if let at = snapshot?.lastReplyAt,
                          Double(at) / 1000 >= current.startedAt.timeIntervalSince1970 {
                    current.state = .completed
                    current.reply = snapshot?.lastReply
                }
                assignment = current
            }
            return XiaozhiBotProgress(
                bot: XiaozhiBotSummary(
                    id: botID, name: profile.name, isMain: botID == roster.mainBotID,
                    busy: snapshot?.busy ?? false,
                    pendingApprovals: snapshot?.pendingApprovals.count ?? 0),
                assignment: assignment,
                approvals: snapshot?.pendingApprovals.map(\.text) ?? [],
                lastReply: snapshot?.lastReply,
                lastReplyAt: snapshot?.lastReplyAt.map { Date(timeIntervalSince1970: Double($0) / 1000) })
        }
    }

    func workspace(botID: String) async throws -> XiaozhiWorkspaceReader {
        try await onMain { composition in
            XiaozhiWorkspaceReader(
                root: composition.xiaozhiWorkspaceDirectory(for: botID),
                vfsRoot: BotWorkspaceLayout.botRoot(botId: botID))
        }
    }

    func answerApproval(botID: String, index: Int,
                        decision: XiaozhiApprovalDecision) async throws -> String {
        let mapped: BotUIApprovalDecision
        switch decision {
        case .allow: mapped = .allowOnce
        case .always: mapped = .always
        case .deny: mapped = .deny
        }
        return try await onMain { composition in
            try await composition.xiaozhiAnswerApproval(botID: botID, index: index, decision: mapped)
        }
    }

    func scanDevices(categories: [String], query: String?) async throws -> XiaozhiDeviceScan {
        try await onMain { composition in
            let snapshot = try await composition.xiaozhiScanDevices(
                categories: categories.compactMap(BotDeviceDiscoveryCategory.init(rawValue:)),
                query: query)
            return XiaozhiDeviceScan(
                connected: snapshot.connected.map {
                    .init(name: $0.name, category: $0.category, online: $0.online)
                },
                nearby: snapshot.candidates.map {
                    .init(name: $0.name, category: $0.category, online: $0.online ?? true)
                })
        }
    }

    private func onMain<T: Sendable>(
        _ body: @escaping @MainActor (BotRuntimeComposition) async throws -> T
    ) async throws -> T {
        try await Task { @MainActor in
            guard let composition = BotProductionHub.shared.composition else {
                throw XiaozhiWorkspaceError("DSH Bot 还没准备好。请在手机上打开一次 DSH Bot。")
            }
            return try await body(composition)
        }.value
    }
}
