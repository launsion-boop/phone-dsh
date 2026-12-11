// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 积分流水（spec/v1/tono-account.md §13.3）。
//
// Newest first, `next_cursor` paged. `kind` is an open set: an unknown value shows
// 其他变动 rather than failing the page. Deltas are signed integer micro-credits.

import PhoneDSH
import SwiftUI

struct TonoWalletLedgerPage: View {
    @State private var entries: [TonoLedgerEntry] = []
    @State private var nextCursor: String?
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var errorText: String?

    var body: some View {
        List {
            if entries.isEmpty {
                Section {
                    Text(statusText)
                        .font(.subheadline)
                        .foregroundStyle(HomeSpec.textSecondary)
                        .accessibilityIdentifier("tonoLedger.empty")
                }
            } else {
                Section {
                    ForEach(entries, id: \.id) { entry in
                        row(entry)
                    }
                }
                if nextCursor != nil {
                    Section {
                        Button(loading ? "正在加载…" : "加载更多") { Task { await load(more: true) } }
                            .disabled(loading)
                            .accessibilityIdentifier("tonoLedger.more")
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("积分流水")
        .navigationBarTitleDisplayMode(.inline)
        .task { if !loadedOnce { await load() } }
        .refreshable { await load() }
        .accessibilityIdentifier("tonoLedger.page")
    }

    private var statusText: String {
        if let errorText { return errorText }
        return loadedOnce ? "当前环境暂无积分流水" : "正在读取积分流水…"
    }

    private func row(_ entry: TonoLedgerEntry) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(entry.kind.label)
                    .font(.body)
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(entry.occurredAtDate.map { $0.formatted(date: .abbreviated, time: .shortened) }
                     ?? entry.occurredAt)
                    .font(.caption)
                    .foregroundStyle(HomeSpec.textTertiary)
            }
            Spacer(minLength: 8)
            Text(entry.displayDelta)
                .font(.body.monospacedDigit())
                .foregroundStyle(entry.deltaMicroCredits.hasPrefix("-") ? Color.red : HomeSpec.success)
        }
        .padding(.vertical, 2)
        .accessibilityIdentifier("tonoLedger.row.\(entry.id)")
    }

    private func load(more: Bool = false) async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        if !more { nextCursor = nil }
        let outcome = TonoLedgerProtocol.classify(
            await TonoTopupTransport.client().get(TonoLedgerProtocol.path,
                                                 query: TonoLedgerProtocol.request(cursor: more ? nextCursor : nil)))
        loadedOnce = true
        switch outcome {
        case .page(let page):
            entries = more ? entries + page.entries : page.entries
            nextCursor = page.nextCursor
            errorText = nil
        case .invalidCursor:
            // §13.3: an invalid cursor restarts from the first page, never retries.
            entries = []
            nextCursor = nil
            errorText = "流水游标已失效，已从第一页重新加载。"
            if more { await load() }
        case .signedOut, .unauthorized:
            entries = []
            nextCursor = nil
            errorText = "登录已失效，请重新登录。"
        case .rejected:
            errorText = "当前账号不能查看积分流水。"
        case .protocolError:
            errorText = "流水格式无法识别，请稍后再试。"
        case .transient:
            errorText = "暂时无法读取积分流水，请稍后再试。"
        }
    }
}
