import SwiftUI

/// 沉浸式浮层与全屏阅读器统一顶栏组件（遵循 Apple HIG 与 iOS 27 原生 `Glass.clear` 高透液态玻璃规范）
public struct PlayerOverlayBar<TrailingContent: View>: View {
    public let title: String
    public let subtitle: String?
    public let customTopPadding: CGFloat?
    public let onDismiss: () -> Void
    public let trailingContent: TrailingContent

    public init(
        title: String,
        subtitle: String? = nil,
        customTopPadding: CGFloat? = nil,
        onDismiss: @escaping () -> Void,
        @ViewBuilder trailingContent: () -> TrailingContent
    ) {
        self.title = title
        self.subtitle = subtitle
        self.customTopPadding = customTopPadding
        self.onDismiss = onDismiss
        self.trailingContent = trailingContent()
    }

    public var body: some View {
        let topPadding = customTopPadding ?? (DeviceLayout.safeAreaTop + 6)

        ZStack(alignment: .top) {
            // 高对比度可读性暗角渐变（确保纯白漫画页与深色视频上标题、副标题均清晰可读）
            LinearGradient(
                stops: [
                    .init(color: Color.black.opacity(0.88), location: 0.0),
                    .init(color: Color.black.opacity(0.72), location: 0.65),
                    .init(color: Color.clear, location: 1.0),
                ],
                startPoint: .top,
                endPoint: .bottom
            )
            .frame(height: max(topPadding + 92, 152))
            .allowsHitTesting(false)

            GlassEffectContainer(spacing: AuroraMetrics.spacingM) {
                HStack(spacing: AuroraMetrics.spacingM) {
                    PlayerGlassIconButton(
                        systemName: "chevron.left",
                        accessibilityTitle: "common.back".localized,
                        visualDiameter: 40,
                        symbolSize: 16,
                        symbolWeight: .bold
                    ) {
                        AuroraHaptics.medium()
                        onDismiss()
                    }
                    .background(Color.black.opacity(0.55), in: Circle())

                    VStack(alignment: .leading, spacing: 2) {
                        Text(title)
                            .font(.headline)
                            .foregroundStyle(.white)
                            .shadow(color: .black.opacity(0.45), radius: 3, y: 1)
                            .lineLimit(1)

                        if let subtitle, !subtitle.isEmpty {
                            Text(subtitle)
                                .font(.caption)
                                .foregroundStyle(Color.white.opacity(0.82))
                                .shadow(color: .black.opacity(0.45), radius: 2, y: 1)
                                .lineLimit(1)
                        }
                    }
                    .layoutPriority(1)

                    Spacer()

                    trailingContent
                }
            }
            .environment(\.colorScheme, .dark)
            .padding(.horizontal, AuroraMetrics.contentInset)
            .padding(.top, topPadding)
        }
    }
}

public extension PlayerOverlayBar where TrailingContent == EmptyView {
    init(
        title: String,
        subtitle: String? = nil,
        customTopPadding: CGFloat? = nil,
        onDismiss: @escaping () -> Void
    ) {
        self.init(title: title, subtitle: subtitle, customTopPadding: customTopPadding, onDismiss: onDismiss, trailingContent: { EmptyView() })
    }
}
