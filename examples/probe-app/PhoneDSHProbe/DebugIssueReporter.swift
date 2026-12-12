// SPDX-License-Identifier: MIT
#if DEBUG
import Foundation
import PhoneDSHADB
import Photos
import SwiftUI
import UIKit

struct DebugIssueContext: Sendable {
    var screen: String
    var activeBot: String
    var panelState: String
    var adbEndpoint: String
}

private enum DebugAnnotationTool: String, CaseIterable, Identifiable, Sendable {
    case freehand
    case rect

    var id: String { rawValue }

    var title: String {
        switch self {
        case .freehand: return "画笔"
        case .rect: return "框选"
        }
    }

    var systemImage: String {
        switch self {
        case .freehand: return "scribble.variable"
        case .rect: return "rectangle"
        }
    }
}

private enum DebugAnnotationColor: String, CaseIterable, Identifiable, Sendable {
    case red
    case yellow
    case cyan

    var id: String { rawValue }

    var accessibilityName: String {
        switch self {
        case .red: return "红色"
        case .yellow: return "黄色"
        case .cyan: return "青色"
        }
    }

    var swiftUIColor: Color {
        switch self {
        case .red: return Color(red: 1.0, green: 0.23, blue: 0.19)
        case .yellow: return Color(red: 1.0, green: 0.80, blue: 0.0)
        case .cyan: return Color(red: 0.19, green: 0.78, blue: 0.96)
        }
    }

    var uiColor: UIColor {
        switch self {
        case .red: return UIColor(red: 1.0, green: 0.23, blue: 0.19, alpha: 1.0)
        case .yellow: return UIColor(red: 1.0, green: 0.80, blue: 0.0, alpha: 1.0)
        case .cyan: return UIColor(red: 0.19, green: 0.78, blue: 0.96, alpha: 1.0)
        }
    }
}

private struct DebugAnnotationStroke: Identifiable, Sendable {
    let id = UUID()
    let tool: DebugAnnotationTool
    let color: DebugAnnotationColor
    /// Normalized points in `[0, 1] x [0, 1]` image space.
    /// For `.freehand`, polyline vertices; for `.rect`, `[start, end]`.
    var points: [CGPoint]
}

private struct CapturedIssuePayload: Identifiable {
    let id = UUID()
    var screenshot: UIImage
    var screenshotSource: String
    let context: DebugIssueContext
    let recentEvents: [[String: Any]]
}

/// Transparent `UIWindow` sitting above all presented sheets and `.fullScreenCover`s
/// (`windowLevel = .normal + 0.5`, below the editor window and system keyboard) that only
/// intercepts touches landing inside the floating Debug FAB's hit rect.
private final class DebugFabPassthroughWindow: UIWindow {
    var fabHitRect: CGRect = .zero

    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        guard !isHidden, fabHitRect.width > 0, fabHitRect.insetBy(dx: -8, dy: -8).contains(point) else {
            return nil
        }
        return super.hitTest(point, with: event)
    }
}

/// Hosts the floating Debug FAB in a dedicated top-most passthrough `UIWindow` so it remains
/// visible and tappable above `.fullScreenCover` (e.g. TV Remote) and `.sheet` modals without
/// ever becoming key window or stealing keyboard focus.
@MainActor
private final class DebugFabWindowHost {
    static let shared = DebugFabWindowHost()
    private(set) var fabWindow: DebugFabPassthroughWindow?
    private var contextProvider: (() -> DebugIssueContext)?
    private var externallyHidden = false
    private var captureHidden = false

    func attach(contextProvider: @escaping () -> DebugIssueContext) {
        self.contextProvider = contextProvider
        if fabWindow != nil {
            updateVisibility()
            return
        }
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        guard let scene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first else {
            return
        }
        let window = DebugFabPassthroughWindow(windowScene: scene)
        window.windowLevel = UIWindow.Level(rawValue: UIWindow.Level.normal.rawValue + 0.5)
        window.backgroundColor = .clear
        let content = DebugFabOverlayContent(
            contextProvider: { [weak self] in
                self?.contextProvider?() ?? DebugIssueContext(screen: "unknown", activeBot: "none", panelState: "", adbEndpoint: "")
            },
            onHitRectChange: { [weak window] rect in
                window?.fabHitRect = rect
            },
            onCaptureHiddenChange: { [weak self] hidden in
                self?.captureHidden = hidden
                self?.updateVisibility()
            }
        )
        let host = UIHostingController(rootView: content)
        host.view.backgroundColor = .clear
        window.rootViewController = host
        fabWindow = window
        updateVisibility()
    }

    func setExternallyHidden(_ hidden: Bool) {
        externallyHidden = hidden
        updateVisibility()
    }

    private func updateVisibility() {
        let shouldHide = externallyHidden || captureHidden
        fabWindow?.isHidden = shouldHide
        if shouldHide {
            fabWindow?.fabHitRect = .zero
        }
    }
}

/// Presents `DebugIssueEditorView` in a dedicated high-level `UIWindow` so system
/// screenshots and FAB captures open immediately even when a SwiftUI `.sheet`,
/// `.fullScreenCover`, or alert is already presented over the root hierarchy.
@MainActor
private final class DebugIssueWindowPresenter {
    static let shared = DebugIssueWindowPresenter()
    private(set) var overlayWindow: UIWindow?
    private weak var previousKeyWindow: UIWindow?

    var isPresenting: Bool { overlayWindow != nil }

    func present(payload: CapturedIssuePayload, onDismiss: @escaping () -> Void) {
        guard overlayWindow == nil else { return }
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        guard let scene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first else {
            onDismiss()
            return
        }
        DebugFabWindowHost.shared.setExternallyHidden(true)
        previousKeyWindow = scene.windows.first(where: { $0.isKeyWindow && $0 !== DebugFabWindowHost.shared.fabWindow })
        let window = UIWindow(windowScene: scene)
        // Stay above the app's normal window (including presented sheets/modals and FAB window)
        // while staying below the system keyboard window so typing notes works cleanly.
        window.windowLevel = .normal + 1
        window.backgroundColor = .clear
        let editor = DebugIssueEditorView(payload: payload) { [weak self] in
            self?.dismiss()
            onDismiss()
        }
        let host = UIHostingController(rootView: editor)
        host.view.backgroundColor = .clear
        window.rootViewController = host
        overlayWindow = window
        window.makeKeyAndVisible()
    }

    func dismiss() {
        overlayWindow?.isHidden = true
        overlayWindow?.rootViewController = nil
        overlayWindow = nil
        DebugFabWindowHost.shared.setExternallyHidden(false)
        previousKeyWindow?.makeKey()
        previousKeyWindow = nil
    }
}

struct DebugIssueReportOverlay: View {
    let contextProvider: () -> DebugIssueContext

    var body: some View {
        Color.clear
            .allowsHitTesting(false)
            .onAppear {
                DebugFabWindowHost.shared.attach(contextProvider: contextProvider)
            }
            .task {
                // Retry once after scene activation in case onAppear ran before foregroundActive.
                try? await Task.sleep(for: .milliseconds(250))
                DebugFabWindowHost.shared.attach(contextProvider: contextProvider)
            }
    }

    fileprivate static func fetchLatestSystemScreenshot(maxAgeSeconds: TimeInterval?, requestAuthIfNeeded: Bool) async -> UIImage? {
        await DebugFabOverlayContent.fetchLatestSystemScreenshot(maxAgeSeconds: maxAgeSeconds, requestAuthIfNeeded: requestAuthIfNeeded)
    }
}

private struct DebugFabOverlayContent: View {
    let contextProvider: () -> DebugIssueContext
    let onHitRectChange: (CGRect) -> Void
    let onCaptureHiddenChange: (Bool) -> Void

    @State private var pinnedTrailing: Bool = true
    /// Rests lower than the settings rows it used to cover: at 0.62 the FAB sat on
    /// the disclosure chevrons of「Tono 账号」and「充值记录」on a 951pt screen.
    @State private var normalizedY: CGFloat = 0.74
    @State private var dragOffset: CGSize = .zero
    @State private var isDragging: Bool = false
    @State private var hiddenForCapture: Bool = false
    @State private var capturing: Bool = false
    @State private var presentingEditor: Bool = false

    private let fabSize: CGFloat = 44
    private let edgeMargin: CGFloat = 12
    private let overlaySpaceName = "DebugIssueReportOverlaySpace"

    var body: some View {
        GeometryReader { proxy in
            let size = proxy.size
            let topInset = proxy.safeAreaInsets.top
            let bottomInset = proxy.safeAreaInsets.bottom
            let radius = fabSize / 2
            let minX = edgeMargin + radius
            let maxX = max(minX, size.width - edgeMargin - radius)
            let minY = topInset + radius + 8
            let maxY = max(minY, size.height - bottomInset - radius - 12)
            let baseX = pinnedTrailing ? maxX : minX
            let baseY = min(maxY, max(minY, size.height * normalizedY))
            let currentX = min(maxX, max(minX, baseX + dragOffset.width))
            let currentY = min(maxY, max(minY, baseY + dragOffset.height))
            let hitRect = (hiddenForCapture || presentingEditor)
                ? CGRect.zero
                : CGRect(x: currentX - radius, y: currentY - radius, width: fabSize, height: fabSize)

            fabButton
                .position(x: currentX, y: currentY)
                .onAppear { onHitRectChange(hitRect) }
                .onChange(of: hitRect) { _, next in onHitRectChange(next) }
                .gesture(
                    DragGesture(minimumDistance: 0, coordinateSpace: .named(overlaySpaceName))
                        .onChanged { value in
                            let dist = hypot(value.translation.width, value.translation.height)
                            if !isDragging && dist >= 6 {
                                isDragging = true
                            }
                            if isDragging {
                                dragOffset = value.translation
                            }
                        }
                        .onEnded { value in
                            let dist = hypot(value.translation.width, value.translation.height)
                            if !isDragging && dist < 6 {
                                dragOffset = .zero
                                triggerCapture()
                                return
                            }
                            let finalX = min(maxX, max(minX, baseX + value.translation.width))
                            let projectedX = baseX + value.translation.width + (value.predictedEndTranslation.width - value.translation.width) * 0.25
                            let finalY = min(maxY, max(minY, baseY + value.translation.height))
                            let snapTrailing = (projectedX.isFinite ? projectedX : finalX) >= (size.width / 2)
                            withAnimation(.spring(response: 0.34, dampingFraction: 0.78)) {
                                pinnedTrailing = snapTrailing
                                normalizedY = size.height > 0 ? (finalY / size.height) : 0.62
                                dragOffset = .zero
                                isDragging = false
                            }
                        }
                )
        }
        .ignoresSafeArea()
        .coordinateSpace(name: overlaySpaceName)
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.userDidTakeScreenshotNotification)) { _ in
            guard !presentingEditor, !capturing, !DebugIssueWindowPresenter.shared.isPresenting else { return }
            triggerSystemScreenshotCapture()
        }
    }

    private func presentEditor(_ payload: CapturedIssuePayload) {
        presentingEditor = true
        DebugIssueWindowPresenter.shared.present(payload: payload) {
            presentingEditor = false
        }
    }

    private var fabButton: some View {
        ZStack {
            Circle()
                .fill(.ultraThinMaterial)
                .overlay(
                    Circle()
                        .fill(Color(red: 1.0, green: 0.23, blue: 0.19).opacity(0.14))
                )
                .overlay(
                    Circle()
                        .strokeBorder(Color.primary.opacity(0.16), lineWidth: 0.75)
                )
                .shadow(color: Color.black.opacity(0.18), radius: 10, x: 0, y: 4)

            Image(systemName: "ladybug.fill")
                .font(.system(size: 18, weight: .semibold))
                .foregroundStyle(Color(red: 0.92, green: 0.22, blue: 0.18))
        }
        .frame(width: fabSize, height: fabSize)
        .contentShape(Circle())
        .scaleEffect(isDragging ? 1.08 : 1.0)
        .opacity(hiddenForCapture ? 0 : 1)
        .allowsHitTesting(!hiddenForCapture && !capturing)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("问题上报")
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier("debug.issue.report.fab")
        .accessibilityAction {
            triggerCapture()
        }
    }

    private func triggerCapture() {
        guard !capturing, !presentingEditor, !DebugIssueWindowPresenter.shared.isPresenting else { return }
        capturing = true
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        let context = contextProvider()
        let events = ADBTelemetry.recentEventsJSON()
        hiddenForCapture = true
        onCaptureHiddenChange(true)

        Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(60))
            let captured = Self.captureAllVisibleWindowsScreenshot()
            hiddenForCapture = false
            onCaptureHiddenChange(false)
            capturing = false
            guard let captured else { return }
            presentEditor(CapturedIssuePayload(
                screenshot: captured,
                screenshotSource: "in_app_windows",
                context: context,
                recentEvents: events
            ))
        }
    }

    private func triggerSystemScreenshotCapture() {
        capturing = true
        let context = contextProvider()
        let events = ADBTelemetry.recentEventsJSON()
        Task { @MainActor in
            // Allow iOS ~450ms to flush the system screenshot (with status bar Wi-Fi/time/battery) to Photos.
            try? await Task.sleep(for: .milliseconds(450))
            let sysImg = await Self.fetchLatestSystemScreenshot(maxAgeSeconds: 15, requestAuthIfNeeded: true)
            let finalImg = sysImg ?? Self.captureAllVisibleWindowsScreenshot()
            capturing = false
            guard let finalImg else { return }
            presentEditor(CapturedIssuePayload(
                screenshot: finalImg,
                screenshotSource: sysImg != nil ? "system_screenshot" : "in_app_windows",
                context: context,
                recentEvents: events
            ))
        }
    }

    @MainActor
    fileprivate static func activeKeyWindow() -> UIWindow? {
        let scenes = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
        let activeScenes = scenes.filter { $0.activationState == .foregroundActive }
        for scene in activeScenes {
            if let key = scene.windows.first(where: { $0.isKeyWindow && $0 !== DebugFabWindowHost.shared.fabWindow }) {
                return key
            }
        }
        for scene in scenes {
            if let key = scene.windows.first(where: { $0.isKeyWindow && $0 !== DebugFabWindowHost.shared.fabWindow }) {
                return key
            }
        }
        return activeScenes.first?.windows.first(where: { $0 !== DebugFabWindowHost.shared.fabWindow })
            ?? scenes.first?.windows.first(where: { $0 !== DebugFabWindowHost.shared.fabWindow })
    }

    /// Composites ALL visible windows in the active UIWindowScene sorted by `windowLevel`
    /// (base UI + presented sheets + popovers + keyboard window) instead of a single key window.
    @MainActor
    private static func captureAllVisibleWindowsScreenshot() -> UIImage? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let scene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
        guard let scene else { return nil }
        let visibleWindows = scene.windows
            .filter {
                $0 !== DebugIssueWindowPresenter.shared.overlayWindow
                    && $0 !== DebugFabWindowHost.shared.fabWindow
                    && !$0.isHidden && $0.alpha > 0.01 && $0.bounds.width > 0 && $0.bounds.height > 0
            }
            .sorted { $0.windowLevel.rawValue < $1.windowLevel.rawValue }
        guard !visibleWindows.isEmpty else { return nil }
        let bounds = scene.screen.bounds
        guard bounds.width > 0, bounds.height > 0 else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = scene.screen.scale
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(bounds: bounds, format: format)
        return renderer.image { _ in
            for window in visibleWindows {
                window.drawHierarchy(in: window.frame, afterScreenUpdates: true)
            }
        }
    }

    /// Reads the newest iOS system screenshot (which includes real status bar Wi-Fi/signal/battery/Dynamic Island)
    /// from Photos Library (`PHAssetMediaSubtype.photoScreenshot`).
    fileprivate static func fetchLatestSystemScreenshot(maxAgeSeconds: TimeInterval?, requestAuthIfNeeded: Bool) async -> UIImage? {
        var status = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        if status == .notDetermined && requestAuthIfNeeded {
            status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        }
        guard status == .authorized || status == .limited else { return nil }

        let options = PHFetchOptions()
        options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        options.fetchLimit = 1
        if let maxAgeSeconds {
            let cutoff = Date().addingTimeInterval(-maxAgeSeconds)
            options.predicate = NSPredicate(
                format: "(mediaSubtype & %d) != 0 AND creationDate >= %@",
                PHAssetMediaSubtype.photoScreenshot.rawValue,
                cutoff as NSDate
            )
        } else {
            options.predicate = NSPredicate(
                format: "(mediaSubtype & %d) != 0",
                PHAssetMediaSubtype.photoScreenshot.rawValue
            )
        }
        guard let asset = PHAsset.fetchAssets(with: .image, options: options).firstObject else {
            return nil
        }

        return await withCheckedContinuation { cont in
            let req = PHImageRequestOptions()
            req.deliveryMode = .highQualityFormat
            req.isNetworkAccessAllowed = false
            req.isSynchronous = false
            var resumed = false
            PHImageManager.default().requestImage(
                for: asset,
                targetSize: CGSize(width: 1600, height: 3200),
                contentMode: .aspectFit,
                options: req
            ) { image, _ in
                guard !resumed else { return }
                resumed = true
                cont.resume(returning: image)
            }
        }
    }
}

private struct DebugIssueEditorView: View {
    @State private var payload: CapturedIssuePayload
    let onClose: () -> Void

    init(payload: CapturedIssuePayload, onClose: @escaping () -> Void) {
        _payload = State(initialValue: payload)
        self.onClose = onClose
    }

    private static let categories = ["ADB 问题", "UI / 手势", "对话 / 模型", "其他"]

    @State private var selectedTool: DebugAnnotationTool = .freehand
    @State private var selectedColor: DebugAnnotationColor = .red
    @State private var strokes: [DebugAnnotationStroke] = []
    @State private var activeStroke: DebugAnnotationStroke? = nil
    @State private var selectedCategory: String = "ADB 问题"
    @State private var note: String = ""
    @State private var collectorOriginInput: String = ADBTelemetry.collectorOrigin()
    @State private var showCollectorConfig: Bool = ADBTelemetry.configuredCollectorOrigin() == nil
    @State private var isSubmitting: Bool = false
    @State private var successMessage: String? = nil
    @State private var errorMessage: String? = nil
    @FocusState private var isNoteFocused: Bool

    var body: some View {
        VStack(spacing: 0) {
            topBar
            canvasArea
            drawingToolbar
            reportFormPanel
        }
        .background(Color.black.ignoresSafeArea())
        .preferredColorScheme(.dark)
    }

    private var topBar: some View {
        HStack(spacing: 12) {
            Button("取消") {
                onClose()
            }
            .font(.system(size: 16, weight: .regular))
            .foregroundStyle(.white)
            .disabled(isSubmitting)

            Spacer()

            Button {
                Task {
                    if let sysImg = await DebugIssueReportOverlay.fetchLatestSystemScreenshot(maxAgeSeconds: nil, requestAuthIfNeeded: true) {
                        payload.screenshot = sysImg
                        payload.screenshotSource = "system_screenshot"
                        strokes.removeAll()
                        activeStroke = nil
                        errorMessage = nil
                    } else {
                        errorMessage = "未读取到系统截图：请先按电源+音量上截屏（含顶栏 Wi-Fi/电量），并允许相册权限。"
                    }
                }
            } label: {
                Label("系统全屏图", systemImage: "photo.on.rectangle")
                    .font(.system(size: 12.5, weight: .semibold))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Capsule().fill(Color.white.opacity(0.14)))
                    .foregroundStyle(.white)
            }
            .buttonStyle(.plain)
            .disabled(isSubmitting)

            Spacer()

            HStack(spacing: 14) {
                Button {
                    if !strokes.isEmpty {
                        strokes.removeLast()
                    }
                } label: {
                    Label("撤销", systemImage: "arrow.uturn.backward")
                        .labelStyle(.titleAndIcon)
                        .font(.system(size: 14, weight: .medium))
                }
                .foregroundStyle(strokes.isEmpty ? Color.white.opacity(0.32) : Color.white)
                .disabled(strokes.isEmpty || isSubmitting)

                Button {
                    strokes.removeAll()
                    activeStroke = nil
                } label: {
                    Text("清空")
                        .font(.system(size: 14, weight: .medium))
                }
                .foregroundStyle(strokes.isEmpty ? Color.white.opacity(0.32) : Color(red: 1.0, green: 0.42, blue: 0.38))
                .disabled(strokes.isEmpty || isSubmitting)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .background(Color(white: 0.08))
    }

    private var canvasArea: some View {
        GeometryReader { geo in
            let fitted = Self.aspectFitRect(imageSize: payload.screenshot.size, in: geo.size)
            ZStack {
                Image(uiImage: payload.screenshot)
                    .resizable()
                    .interpolation(.high)
                    .frame(width: fitted.width, height: fitted.height)

                Canvas { context, size in
                    for stroke in strokes {
                        Self.draw(stroke: stroke, in: &context, canvasSize: size)
                    }
                    if let activeStroke {
                        Self.draw(stroke: activeStroke, in: &context, canvasSize: size)
                    }
                }
                .frame(width: fitted.width, height: fitted.height)
            }
            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay {
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(Color.white.opacity(0.22), lineWidth: 1)
            }
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        guard fitted.width > 1, fitted.height > 1, !isSubmitting else { return }
                        if isNoteFocused {
                            isNoteFocused = false
                        }
                        let pt = CGPoint(
                            x: min(1, max(0, value.location.x / fitted.width)),
                            y: min(1, max(0, value.location.y / fitted.height))
                        )
                        if activeStroke == nil {
                            let startPt = CGPoint(
                                x: min(1, max(0, value.startLocation.x / fitted.width)),
                                y: min(1, max(0, value.startLocation.y / fitted.height))
                            )
                            activeStroke = DebugAnnotationStroke(
                                tool: selectedTool,
                                color: selectedColor,
                                points: [startPt, pt]
                            )
                        } else {
                            switch selectedTool {
                            case .freehand:
                                activeStroke?.points.append(pt)
                            case .rect:
                                if (activeStroke?.points.count ?? 0) >= 2 {
                                    activeStroke?.points[1] = pt
                                } else {
                                    activeStroke?.points.append(pt)
                                }
                            }
                        }
                    }
                    .onEnded { _ in
                        if let finished = activeStroke {
                            strokes.append(finished)
                            activeStroke = nil
                        }
                    }
            )
            .position(x: geo.size.width / 2, y: geo.size.height / 2)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .frame(minHeight: 140)
    }

    private var drawingToolbar: some View {
        HStack(spacing: 12) {
            HStack(spacing: 6) {
                ForEach(DebugAnnotationTool.allCases) { tool in
                    let isSelected = selectedTool == tool
                    Button {
                        selectedTool = tool
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: tool.systemImage)
                                .font(.system(size: 13, weight: .semibold))
                            Text(tool.title)
                                .font(.system(size: 13, weight: .semibold))
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(
                            Capsule().fill(isSelected ? Color.white : Color.white.opacity(0.12))
                        )
                        .foregroundStyle(isSelected ? Color.black : Color.white)
                    }
                    .buttonStyle(.plain)
                }
            }

            Spacer()

            HStack(spacing: 10) {
                ForEach(DebugAnnotationColor.allCases) { color in
                    let isSelected = selectedColor == color
                    Button {
                        selectedColor = color
                    } label: {
                        Circle()
                            .fill(color.swiftUIColor)
                            .frame(width: 24, height: 24)
                            .overlay(
                                Circle()
                                    .strokeBorder(Color.white, lineWidth: isSelected ? 2.5 : 0)
                            )
                            .padding(2)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(color.accessibilityName)
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .background(Color(white: 0.08))
    }

    private var reportFormPanel: some View {
        VStack(alignment: .leading, spacing: 10) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(Self.categories, id: \.self) { category in
                        let isSelected = selectedCategory == category
                        Button {
                            selectedCategory = category
                        } label: {
                            Text(category)
                                .font(.system(size: 13, weight: isSelected ? .semibold : .medium))
                                .padding(.horizontal, 12)
                                .padding(.vertical, 7)
                                .background(
                                    Capsule().fill(
                                        isSelected
                                            ? Color(red: 0.92, green: 0.25, blue: 0.20)
                                            : Color.white.opacity(0.10)
                                    )
                                )
                                .foregroundStyle(.white)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            TextField("补充现象、复现步骤或期望行为（可选）", text: $note, axis: .vertical)
                .lineLimit(2...4)
                .font(.system(size: 14))
                .foregroundStyle(.white)
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(Color.white.opacity(0.09))
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.14), lineWidth: 0.75)
                )
                .focused($isNoteFocused)

            HStack(spacing: 6) {
                Image(systemName: "info.circle")
                    .font(.system(size: 12))
                    .foregroundStyle(Color.white.opacity(0.6))
                Text("\(payload.screenshotSource == "system_screenshot" ? "系统全屏图（含顶栏）" : "应用多窗口图") · 已附带最近 \(payload.recentEvents.count) 条 ADB 埋点")
                    .font(.system(size: 12))
                    .foregroundStyle(Color.white.opacity(0.65))
                    .lineLimit(1)
                Spacer(minLength: 4)
                Button {
                    showCollectorConfig.toggle()
                } label: {
                    Text(collectorOriginInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "配置地址" : "上报地址")
                        .font(.system(size: 11, weight: .medium))
                        .foregroundStyle(Color(red: 0.45, green: 0.78, blue: 1.0))
                }
                .buttonStyle(.plain)
            }

            if showCollectorConfig {
                TextField(
                    "",
                    text: $collectorOriginInput,
                    prompt: Text(verbatim: "http://<电脑IP>:18923").foregroundColor(Color.white.opacity(0.4))
                )
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
                .font(.system(size: 13, design: .monospaced))
                .foregroundStyle(.white)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(Color.white.opacity(0.09))
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.18), lineWidth: 0.75)
                )
            }

            if let successMessage {
                HStack(spacing: 6) {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(Color.green)
                    Text(successMessage)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(Color.green)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }

            if let errorMessage {
                Text(errorMessage)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(Color(red: 1.0, green: 0.42, blue: 0.38))
                    .fixedSize(horizontal: false, vertical: true)
            }

            Button {
                submitReport()
            } label: {
                HStack(spacing: 8) {
                    if isSubmitting {
                        ProgressView()
                            .tint(.white)
                            .scaleEffect(0.85)
                    } else {
                        Image(systemName: "paperplane.fill")
                            .font(.system(size: 14, weight: .semibold))
                    }
                    Text(isSubmitting ? "正在上报…" : "上报到电脑")
                        .font(.system(size: 15, weight: .semibold))
                }
                .foregroundStyle(.white)
                .frame(maxWidth: .infinity)
                .frame(height: 44)
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(
                            (isSubmitting || successMessage != nil)
                                ? Color(red: 0.92, green: 0.25, blue: 0.20).opacity(0.55)
                                : Color(red: 0.92, green: 0.25, blue: 0.20)
                        )
                )
            }
            .buttonStyle(.plain)
            .disabled(isSubmitting || successMessage != nil)
        }
        .padding(.horizontal, 16)
        .padding(.top, 12)
        .padding(.bottom, 16)
        .background(Color(white: 0.11))
    }

    private func submitReport() {
        guard !isSubmitting, successMessage == nil else { return }
        isNoteFocused = false
        isSubmitting = true
        errorMessage = nil

        var origin = collectorOriginInput.trimmingCharacters(in: .whitespacesAndNewlines)
        if origin.isEmpty {
            origin = ADBTelemetry.collectorOrigin()
        }
        if !origin.isEmpty && !origin.contains("://") {
            origin = "http://\(origin)"
        }
        while origin.hasSuffix("/") {
            origin.removeLast()
        }
        guard !origin.isEmpty,
              let originURL = URL(string: origin),
              let scheme = originURL.scheme?.lowercased(),
              (scheme == "http" || scheme == "https"),
              originURL.host != nil else {
            isSubmitting = false
            showCollectorConfig = true
            errorMessage = origin.isEmpty
                ? "请先填写电脑采集器地址（例如 http://<Mac IP>:18923）"
                : "上报地址无效：\(origin)"
            return
        }
        let endpointString = "\(origin)/report"
        guard let url = URL(string: endpointString) else {
            isSubmitting = false
            showCollectorConfig = true
            errorMessage = "上报地址无效：\(endpointString)"
            return
        }
        collectorOriginInput = origin
        ADBTelemetry.setCollectorOrigin(origin)

        let screenshot = payload.screenshot
        let finalStrokes = strokes
        let context = payload.context
        let category = selectedCategory
        let noteText = note.trimmingCharacters(in: .whitespacesAndNewlines)
        let recentEvents = payload.recentEvents
        let device = Self.deviceDescription()
        let os = "\(UIDevice.current.systemName) \(UIDevice.current.systemVersion)"

        Task {
            do {
                let screenshotBase64: String = try await Task.detached(priority: .userInitiated) {
                    guard let pngData = Self.renderAnnotatedPNG(
                        screenshot: screenshot,
                        strokes: finalStrokes,
                        maxDimension: 1440
                    ) else {
                        throw NSError(
                            domain: "DebugIssueReporter",
                            code: -1,
                            userInfo: [NSLocalizedDescriptionKey: "截图编码失败"]
                        )
                    }
                    return pngData.base64EncodedString()
                }.value

                let body: [String: Any] = [
                    "app_id": "phone-dsh",
                    "platform": "ios",
                    "device": device,
                    "os": os,
                    "screen": context.screen,
                    "active_bot": context.activeBot,
                    "panel_state": context.panelState,
                    "adb_endpoint": context.adbEndpoint,
                    "screenshot_source": payload.screenshotSource,
                    "category": category,
                    "note": noteText,
                    "recent_adb_events": Self.sanitizeJSONArray(recentEvents),
                    "screenshot_base64": screenshotBase64
                ]
                let bodyData = try JSONSerialization.data(withJSONObject: body, options: [])

                let config = URLSessionConfiguration.ephemeral
                config.timeoutIntervalForRequest = 10
                config.timeoutIntervalForResource = 15
                config.waitsForConnectivity = false
                let session = URLSession(configuration: config)
                defer { session.finishTasksAndInvalidate() }

                var request = URLRequest(url: url)
                request.httpMethod = "POST"
                request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
                request.httpBody = bodyData

                let (responseData, response) = try await session.data(for: request)
                let statusCode = (response as? HTTPURLResponse)?.statusCode ?? -1
                guard (200..<300).contains(statusCode) else {
                    let serverSnippet = String(data: responseData, encoding: .utf8)?
                        .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    let detail = serverSnippet.isEmpty ? "HTTP \(statusCode)" : "HTTP \(statusCode): \(serverSnippet.prefix(120))"
                    throw NSError(
                        domain: "DebugIssueReporter",
                        code: statusCode,
                        userInfo: [NSLocalizedDescriptionKey: detail]
                    )
                }

                let reportID: String = {
                    if let obj = try? JSONSerialization.jsonObject(with: responseData) as? [String: Any] {
                        if let id = obj["report_id"] as? String, !id.isEmpty { return id }
                        if let id = obj["id"] as? String, !id.isEmpty { return id }
                    }
                    return "OK"
                }()

                await MainActor.run {
                    isSubmitting = false
                    successMessage = "已上报：\(reportID)"
                    UINotificationFeedbackGenerator().notificationOccurred(.success)
                }

                try? await Task.sleep(for: .milliseconds(900))
                await MainActor.run {
                    onClose()
                }
            } catch {
                await MainActor.run {
                    isSubmitting = false
                    errorMessage = "上报失败（\(endpointString)）：\(error.localizedDescription)"
                    UINotificationFeedbackGenerator().notificationOccurred(.error)
                }
            }
        }
    }

    private static func aspectFitRect(imageSize: CGSize, in containerSize: CGSize) -> CGRect {
        guard imageSize.width > 0, imageSize.height > 0,
              containerSize.width > 0, containerSize.height > 0 else {
            return .zero
        }
        let scale = min(containerSize.width / imageSize.width, containerSize.height / imageSize.height)
        let w = imageSize.width * scale
        let h = imageSize.height * scale
        return CGRect(
            x: (containerSize.width - w) / 2,
            y: (containerSize.height - h) / 2,
            width: w,
            height: h
        )
    }

    private static func draw(stroke: DebugAnnotationStroke, in context: inout GraphicsContext, canvasSize: CGSize) {
        guard !stroke.points.isEmpty else { return }
        let lineWidth = max(2.5, min(canvasSize.width, canvasSize.height) * 0.009)
        let scaled = stroke.points.map {
            CGPoint(x: $0.x * canvasSize.width, y: $0.y * canvasSize.height)
        }
        switch stroke.tool {
        case .freehand:
            if scaled.count == 1 || (scaled.count == 2 && scaled[0] == scaled[1]) {
                let p = scaled[0]
                let dot = Path(ellipseIn: CGRect(x: p.x - lineWidth / 2, y: p.y - lineWidth / 2, width: lineWidth, height: lineWidth))
                context.fill(dot, with: .color(stroke.color.swiftUIColor))
            } else {
                var path = Path()
                path.move(to: scaled[0])
                for p in scaled.dropFirst() {
                    path.addLine(to: p)
                }
                context.stroke(
                    path,
                    with: .color(stroke.color.swiftUIColor),
                    style: StrokeStyle(lineWidth: lineWidth, lineCap: .round, lineJoin: .round)
                )
            }
        case .rect:
            guard let first = scaled.first, let last = scaled.last else { return }
            let rect = CGRect(
                x: min(first.x, last.x),
                y: min(first.y, last.y),
                width: abs(last.x - first.x),
                height: abs(last.y - first.y)
            )
            let cornerRadius = min(6.0, min(rect.width, rect.height) * 0.15)
            let path = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous).path(in: rect)
            context.fill(path, with: .color(stroke.color.swiftUIColor.opacity(0.10)))
            context.stroke(
                path,
                with: .color(stroke.color.swiftUIColor),
                style: StrokeStyle(lineWidth: lineWidth, lineCap: .round, lineJoin: .round)
            )
        }
    }

    nonisolated private static func renderAnnotatedPNG(
        screenshot: UIImage,
        strokes: [DebugAnnotationStroke],
        maxDimension: CGFloat = 1440
    ) -> Data? {
        let pixelWidth = screenshot.size.width * screenshot.scale
        let pixelHeight = screenshot.size.height * screenshot.scale
        guard pixelWidth > 0, pixelHeight > 0 else { return nil }

        let maxSide = max(pixelWidth, pixelHeight)
        let downscale = maxSide > maxDimension ? (maxDimension / maxSide) : 1.0
        let outputSize = CGSize(
            width: max(1, (pixelWidth * downscale).rounded()),
            height: max(1, (pixelHeight * downscale).rounded())
        )

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: outputSize, format: format)
        let composited = renderer.image { ctx in
            let cg = ctx.cgContext
            screenshot.draw(in: CGRect(origin: .zero, size: outputSize))

            let lineWidth = max(3.0, min(outputSize.width, outputSize.height) * 0.009)
            cg.setLineCap(.round)
            cg.setLineJoin(.round)
            cg.setLineWidth(lineWidth)

            for stroke in strokes where !stroke.points.isEmpty {
                let scaled = stroke.points.map {
                    CGPoint(x: $0.x * outputSize.width, y: $0.y * outputSize.height)
                }
                cg.setStrokeColor(stroke.color.uiColor.cgColor)
                switch stroke.tool {
                case .freehand:
                    if scaled.count == 1 || (scaled.count == 2 && scaled[0] == scaled[1]) {
                        let p = scaled[0]
                        cg.setFillColor(stroke.color.uiColor.cgColor)
                        cg.fillEllipse(in: CGRect(x: p.x - lineWidth / 2, y: p.y - lineWidth / 2, width: lineWidth, height: lineWidth))
                    } else {
                        cg.beginPath()
                        cg.move(to: scaled[0])
                        for p in scaled.dropFirst() {
                            cg.addLine(to: p)
                        }
                        cg.strokePath()
                    }
                case .rect:
                    guard let first = scaled.first, let last = scaled.last else { continue }
                    let rect = CGRect(
                        x: min(first.x, last.x),
                        y: min(first.y, last.y),
                        width: abs(last.x - first.x),
                        height: abs(last.y - first.y)
                    )
                    let cornerRadius = min(8.0, min(rect.width, rect.height) * 0.15)
                    let path = UIBezierPath(roundedRect: rect, cornerRadius: cornerRadius)
                    cg.setFillColor(stroke.color.uiColor.withAlphaComponent(0.10).cgColor)
                    cg.addPath(path.cgPath)
                    cg.fillPath()
                    cg.addPath(path.cgPath)
                    cg.strokePath()
                }
            }
        }
        return composited.pngData()
    }

    @MainActor
    private static func deviceDescription() -> String {
        var systemInfo = utsname()
        uname(&systemInfo)
        let machine = withUnsafePointer(to: &systemInfo.machine) {
            $0.withMemoryRebound(to: CChar.self, capacity: Int(_SYS_NAMELEN)) {
                String(cString: $0)
            }
        }
        let model = UIDevice.current.model
        let name = UIDevice.current.name
        if !name.isEmpty && name != model {
            return "\(name) (\(machine))"
        }
        return "\(model) (\(machine))"
    }

    private static func sanitizeJSONArray(_ events: [[String: Any]]) -> [[String: Any]] {
        events.map { sanitizeJSONDict($0) }
    }

    private static func sanitizeJSONDict(_ dict: [String: Any]) -> [String: Any] {
        var out: [String: Any] = [:]
        out.reserveCapacity(dict.count)
        for (k, v) in dict {
            out[k] = sanitizeJSONValue(v)
        }
        return out
    }

    private static func sanitizeJSONValue(_ value: Any) -> Any {
        switch value {
        case let s as String: return s
        case let b as Bool: return b
        case let i as Int: return i
        case let i as Int64: return i
        case let u as UInt64: return u
        case let d as Double: return d.isFinite ? d : String(d)
        case let f as Float: return f.isFinite ? Double(f) : String(f)
        case let n as NSNumber: return n
        case is NSNull: return NSNull()
        case let arr as [Any]: return arr.map { sanitizeJSONValue($0) }
        case let dict as [String: Any]: return sanitizeJSONDict(dict)
        default: return String(describing: value)
        }
    }
}
#endif
