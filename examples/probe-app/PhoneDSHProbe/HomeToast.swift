// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the one toast style: a short line in a capsule at the
// top that leaves on its own. Pages show it with `HomeToastCenter.shared.show`
// and host it with `.homeToastHost()`.

import Observation
import SwiftUI

@MainActor
@Observable
final class HomeToastCenter {
    static let shared = HomeToastCenter()

    struct Toast: Equatable {
        let id = UUID()
        let text: String
        let failed: Bool
        let busy: Bool
    }

    private(set) var current: Toast?

    /// Shows `text` for two seconds (a busy toast stays until replaced or cleared).
    func show(_ text: String, failed: Bool = false, busy: Bool = false) {
        let toast = Toast(text: text, failed: failed, busy: busy)
        withAnimation(.easeOut(duration: 0.2)) { current = toast }
        guard !busy else { return }
        Task {
            try? await Task.sleep(for: .seconds(2))
            if current?.id == toast.id {
                withAnimation(.easeIn(duration: 0.2)) { current = nil }
            }
        }
    }

    func clear() {
        withAnimation(.easeIn(duration: 0.2)) { current = nil }
    }
}

private struct HomeToastHost: ViewModifier {
    @State private var center = HomeToastCenter.shared

    func body(content: Content) -> some View {
        content.overlay(alignment: .top) {
            if let toast = center.current {
                HStack(spacing: 8) {
                    if toast.busy {
                        ProgressView().controlSize(.small)
                    } else {
                        Image(systemName: toast.failed ? "exclamationmark.circle.fill" : "checkmark.circle.fill")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(toast.failed ? ChatPage.danger : HomeSpec.success)
                    }
                    Text(toast.text)
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(2)
                }
                .padding(.horizontal, 16)
                .frame(minHeight: 40)
                .background(HomeSpec.surface, in: Capsule())
                .overlay(Capsule().strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
                .shadow(color: .black.opacity(0.10), radius: 10, y: 4)
                .padding(.horizontal, 24)
                .padding(.top, 8)
                .transition(.move(edge: .top).combined(with: .opacity))
                .allowsHitTesting(false)
                .accessibilityIdentifier("home.toast")
            }
        }
    }
}

extension View {
    /// Hosts `HomeToastCenter`'s toast over this view.
    func homeToastHost() -> some View { modifier(HomeToastHost()) }
}
