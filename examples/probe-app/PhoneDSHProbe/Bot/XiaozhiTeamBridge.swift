// SPDX-License-Identifier: MIT
// The App side of the Xiaozhi access tools: the team, task hand-off, progress
// and the read-only workspace, all through the one BotRuntimeComposition.
// Contract: docs/protocol-changes/PC-20261213-xiaozhi-mcp-access.md.

import Foundation
import PhoneDSHBot

final class XiaozhiTeamBridge: XiaozhiTeamPort, @unchecked Sendable {
    static let agentID = "xiaozhi"
    static let agentName = "小智"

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

    func assign(botID: String, task: String, title: String?) async throws -> XiaozhiAssignment {
        try await onMain { [weak self] composition in
            guard let self else { throw XiaozhiWorkspaceError("DSH Bot 已关闭。") }
            guard let profile = try await composition.profileStore.profile(id: botID) else {
                throw XiaozhiWorkspaceError("没有找到这个 Bot。")
            }
            let busy = await composition.xiaozhiSnapshots([botID])[botID]?.busy ?? false
            let token = UUID().uuidString.lowercased()
            var assignment = XiaozhiAssignment(
                requestID: BotTurnOrigin.agentRequestId(callId: "xiaozhi-\(token)"),
                botID: botID, task: task, startedAt: Date(),
                state: busy ? .queued : .running)
            self.assignments[botID] = assignment
            let requestID = assignment.requestID
            Task { @MainActor [weak self, weak composition] in
                guard let composition else { return }
                do {
                    let reply = try await composition.xiaozhiDeliver(
                        botID: botID, botName: profile.name, task: task, title: title,
                        requestID: requestID, threadID: "xiaozhi-\(token)")
                    assignment.state = reply.status == "queued" ? .queued : .completed
                    assignment.reply = reply.status == "queued" ? nil : reply.text
                } catch BotTeamHostError.deliveryTimeout {
                    // Still in the Bot's held inbox; its next turn picks it up.
                    assignment.state = .queued
                } catch {
                    assignment.state = .failed(String(describing: error).prefix(160).description)
                }
                // Only the newest task per Bot is reported.
                if self?.assignments[botID]?.requestID == requestID {
                    self?.assignments[botID] = assignment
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
            // A queued task that started shows as running once the Bot is busy.
            if assignment?.state == .queued, snapshot?.busy == true { assignment?.state = .running }
            return XiaozhiBotProgress(
                bot: XiaozhiBotSummary(
                    id: botID, name: profile.name, isMain: botID == roster.mainBotID,
                    busy: snapshot?.busy ?? false,
                    pendingApprovals: snapshot?.pendingApprovals.count ?? 0),
                assignment: assignment,
                approvals: snapshot?.pendingApprovals ?? [],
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
