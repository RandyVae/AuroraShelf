import SwiftUI

/// Apple TV 风格直播二级页：单播放源原位全屏无缝展开、主播信息、动作工具栏与原生实时评论联动
public struct LiveDetailView: View {
    public let stream: LiveStreamItem
    public let relatedStreams: [LiveStreamItem]
    public let onSelectStream: ((LiveStreamItem) -> Void)?
    public let onDismiss: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var coordinator: PlayerCoordinator { PlayerCoordinator.shared }
    @AppStorage private var isBookmarked: Bool
    @AppStorage private var localLikes: Int
    @State private var showChat = false
    @State private var isCommentsExpanded = true

    @State private var isFullScreen: Bool = false
    @State private var isLandscape: Bool = false
    @State private var isFillMode: Bool = false
    @State private var hudMessage: String?
    @State private var hudTask: DispatchWorkItem?
    @State private var stripchatComments: [LiveComment] = []
    @State private var isCommentBridgeActive: Bool = false

    public init(
        stream: LiveStreamItem,
        relatedStreams: [LiveStreamItem] = [],
        onSelectStream: ((LiveStreamItem) -> Void)? = nil,
        onDismiss: @escaping () -> Void
    ) {
        self.stream = stream
        self.relatedStreams = relatedStreams
        self.onSelectStream = onSelectStream
        self.onDismiss = onDismiss
        _isBookmarked = AppStorage(wrappedValue: false, "live.bookmarked.\(stream.id)")
        _localLikes = AppStorage(wrappedValue: 0, "live.likes.\(stream.id)")
    }

    public var body: some View {
        GeometryReader { screenGeo in
            let isPad = UIDevice.current.userInterfaceIdiom == .pad
            let layoutMode = VideoDetailLayout.mode(size: screenGeo.size, idiom: UIDevice.current.userInterfaceIdiom)
            let isSplitMode = layoutMode == .padLandscapeSplit && !isFullScreen
            let columns = VideoDetailLayout.columns(for: screenGeo.size, idiom: UIDevice.current.userInterfaceIdiom)
            let playerWidth = columns.playerWidth(for: screenGeo.size.width)
            let recommendationWidth = columns.recommendationWidth(for: screenGeo.size.width)
            let isPhysicallyLandscape = screenGeo.size.width > screenGeo.size.height
            let isRotated = !isPad && isFullScreen && isLandscape && !isPhysicallyLandscape
                && PlayerOrientationCoordinator.shared.needsViewRotationFallback
            let containerWidth = isSplitMode ? playerWidth : screenGeo.size.width
            let targetWidth = isRotated ? screenGeo.size.height : containerWidth
            let safeTop = DeviceLayout.safeAreaTop(in: screenGeo.size)
            let targetHeight: CGFloat = {
                if isFullScreen {
                    return isRotated ? screenGeo.size.width : screenGeo.size.height
                }
                if isSplitMode {
                    return min(playerWidth * 9.0 / 16.0, screenGeo.size.height * 0.62) + safeTop
                }
                if isPad {
                    return min((screenGeo.size.width * 9.0 / 16.0), screenGeo.size.height * 0.50) + safeTop
                }
                return (screenGeo.size.width * 9.0 / 16.0) + safeTop
            }()

            ZStack(alignment: .topLeading) {
                AuroraColor.canvas.ignoresSafeArea()

                if !isFullScreen {
                    if isSplitMode {
                        HStack(alignment: .top, spacing: 0) {
                            ScrollView(.vertical, showsIndicators: false) {
                                VStack(alignment: .leading, spacing: AuroraMetrics.spacingXL) {
                                    headerInfoSection
                                        .padding(.top, AuroraMetrics.spacingM)

                                    actionButtonsSection

                                    Spacer().frame(height: 48)
                                }
                                .padding(.horizontal, AuroraMetrics.contentInset)
                            }
                            .padding(.top, targetHeight)
                            .frame(width: playerWidth, height: screenGeo.size.height)

                            Rectangle()
                                .fill(AuroraColor.hairline)
                                .frame(width: 1, height: screenGeo.size.height)

                            landscapeRightRail(
                                width: recommendationWidth,
                                safeTop: safeTop,
                                screenHeight: screenGeo.size.height
                            )
                            .frame(width: recommendationWidth, height: screenGeo.size.height)
                        }
                        .transition(.opacity)
                    } else {
                        ScrollView(.vertical, showsIndicators: false) {
                            VStack(alignment: .leading, spacing: AuroraMetrics.spacingXL) {
                                headerInfoSection
                                    .padding(.top, AuroraMetrics.spacingM)

                                actionButtonsSection

                                LiveInlineCommentsView(
                                    stream: stream,
                                    externalComments: stripchatComments,
                                    isLivePlaying: true,
                                    isCommentBridgeActive: isCommentBridgeActive,
                                    isExpanded: $isCommentsExpanded,
                                    maxBodyHeight: 240
                                )

                                if !relatedStreams.isEmpty {
                                    stackedRelatedSection
                                }

                                Spacer().frame(height: 48)
                            }
                            .padding(.horizontal, AuroraMetrics.contentInset)
                        }
                        .padding(.top, targetHeight)
                        .frame(width: screenGeo.size.width, height: screenGeo.size.height)
                        .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                    }
                }

                livePlayerContainer(
                    in: screenGeo,
                    isRotated: isRotated,
                    containerWidth: containerWidth,
                    targetWidth: targetWidth,
                    targetHeight: targetHeight
                )
                .zIndex(10)

                if let hud = hudMessage {
                    PlayerLiquidGlassHUD(icon: nil, message: hud)
                        .environment(\.colorScheme, .dark)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .center)
                        .transition(reduceMotion ? .opacity : .scale(scale: 0.9).combined(with: .opacity))
                        .zIndex(30)
                }
            }
        }
        .ignoresSafeArea()
        .toolbar(.hidden, for: .navigationBar)
        .statusBarHidden(isFullScreen)
        .persistentSystemOverlays(isFullScreen ? .hidden : .automatic)
        .onChange(of: coordinator.latestKeyEvent?.id) { _, _ in
            guard let action = coordinator.latestKeyEvent?.action, !showChat else { return }
            switch action {
            case .toggleFullScreen:
                AuroraMotion.perform(AuroraMotion.cinema, reduceMotion: reduceMotion) {
                    isFullScreen.toggle()
                    if !isFullScreen {
                        isLandscape = false
                        PlayerOrientationCoordinator.shared.applyPhoneOrientation(landscape: false)
                    }
                }
            case .toggleFillMode:
                isFillMode.toggle()
                showHUD(isFillMode ? "player.fill_screen".localized : "player.original_ratio".localized)
            case .exitFullscreenOrDismiss:
                if isFullScreen {
                    PlayerOrientationCoordinator.shared.applyPhoneOrientation(landscape: false)
                    AuroraMotion.perform(AuroraMotion.cinema, reduceMotion: reduceMotion) {
                        isFullScreen = false
                        isLandscape = false
                    }
                } else {
                    PlayerOrientationCoordinator.shared.resetToPortraitIfNeeded()
                    onDismiss()
                }
            default:
                break
            }
        }
        .onAppear {
            let args = CommandLine.arguments
            if args.contains("--live-fullscreen") {
                isFullScreen = true
            }
            if args.contains("--live-landscape") {
                isFullScreen = true
                isLandscape = true
                PlayerOrientationCoordinator.shared.applyPhoneOrientation(landscape: true)
            }
            if args.contains("--live-fill") {
                isFillMode = true
            }
        }
        .onDisappear {
            PlayerOrientationCoordinator.shared.resetToPortraitIfNeeded()
        }
        .sheet(isPresented: $showChat) {
            LiveChatSheet(stream: stream)
        }
        .enableSwipeBack(isEnabled: !isFullScreen) {
            PlayerOrientationCoordinator.shared.resetToPortraitIfNeeded()
            onDismiss()
        }
    }

    // MARK: - 1. 顶部直播播放器视口（内嵌 / 分栏 / 全屏自适应）

    @ViewBuilder
    private func livePlayerContainer(
        in screenGeo: GeometryProxy,
        isRotated: Bool,
        containerWidth: CGFloat,
        targetWidth: CGFloat,
        targetHeight: CGFloat
    ) -> some View {
        let effectiveContainerWidth = isFullScreen ? screenGeo.size.width : containerWidth
        let effectiveContainerHeight = isFullScreen ? screenGeo.size.height : targetHeight
        LivePlayerView(
            stream: stream,
            isFullScreen: $isFullScreen,
            isLandscape: $isLandscape,
            isFillMode: $isFillMode,
            topSafeArea: DeviceLayout.safeAreaTop(in: screenGeo.size),
            isChatPresented: $showChat,
            onDismiss: {
                onDismiss()
            },
            onToggleHUD: { message in
                showHUD(message)
            },
            onComment: { comment in
                stripchatComments = Array((stripchatComments + [comment]).suffix(50))
            },
            onCommentBridgeStateChange: { active in
                isCommentBridgeActive = active
            }
        )
        .id(stream.id)
        .frame(width: targetWidth, height: targetHeight)
        .clipped()
        .rotationEffect(isRotated ? .degrees(90) : .zero)
        .position(
            x: effectiveContainerWidth / 2,
            y: isFullScreen ? screenGeo.size.height / 2 : targetHeight / 2
        )
        .frame(
            width: effectiveContainerWidth,
            height: effectiveContainerHeight
        )
        .ignoresSafeArea()
        .clipped()
        .animation(reduceMotion ? nil : AuroraMotion.cinema, value: isFullScreen)
        .animation(reduceMotion ? nil : AuroraMotion.cinema, value: isLandscape)
    }

    // MARK: - iPad 横屏右侧栏（可折叠实时评论 + 更多直播推荐）

    private func landscapeRightRail(width: CGFloat, safeTop: CGFloat, screenHeight: CGFloat) -> some View {
        let horizontalPadding: CGFloat = 14
        let thumbWidth = min(148, max(112, (width - horizontalPadding * 2 - 10) * 0.43))
        let thumbHeight = (thumbWidth * 9.0 / 16.0).rounded()

        return VStack(alignment: .leading, spacing: AuroraMetrics.spacingM) {
            LiveInlineCommentsView(
                stream: stream,
                externalComments: stripchatComments,
                isLivePlaying: true,
                isCommentBridgeActive: isCommentBridgeActive,
                isExpanded: $isCommentsExpanded,
                maxBodyHeight: min(240, max(120, screenHeight * 0.28))
            )

            if !relatedStreams.isEmpty {
                Text("live.more_streams".localized)
                    .font(.title3.bold())
                    .foregroundStyle(AuroraColor.textPrimary)
                    .accessibilityAddTraits(.isHeader)

                ScrollView(.vertical, showsIndicators: false) {
                    LazyVStack(alignment: .leading, spacing: AuroraMetrics.spacingM) {
                        ForEach(relatedStreams.prefix(20)) { related in
                            relatedStreamRow(
                                related,
                                thumbWidth: thumbWidth,
                                thumbHeight: thumbHeight
                            )
                        }
                    }
                    .padding(.bottom, 48)
                }
            } else {
                Spacer(minLength: 0)
            }
        }
        .padding(.horizontal, horizontalPadding)
        .padding(.top, max(20, safeTop + 8))
    }

    private var stackedRelatedSection: some View {
        VStack(alignment: .leading, spacing: AuroraMetrics.spacingM) {
            Text("live.more_streams".localized)
                .font(.title3.bold())
                .foregroundStyle(AuroraColor.textPrimary)
                .accessibilityAddTraits(.isHeader)

            LazyVStack(alignment: .leading, spacing: AuroraMetrics.spacingM) {
                ForEach(relatedStreams.prefix(12)) { related in
                    relatedStreamRow(related, thumbWidth: 140, thumbHeight: 79)
                }
            }
        }
    }

    @ViewBuilder
    private func relatedStreamRow(_ related: LiveStreamItem, thumbWidth: CGFloat, thumbHeight: CGFloat) -> some View {
        Button {
            onSelectStream?(related)
        } label: {
            HStack(alignment: .top, spacing: 10) {
                ZStack(alignment: .topLeading) {
                    AuroraCoverImage(
                        url: related.snapshotUrl,
                        title: related.username,
                        aspectRatio: AuroraMetrics.liveAspect,
                        contentMode: .fill,
                        cornerRadius: 10,
                        placeholderStyle: .live
                    )
                    .frame(width: thumbWidth, height: thumbHeight)
                    .clipped()

                    Text("live.badge_live".localized)
                        .font(.caption2.weight(.heavy))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 5)
                        .padding(.vertical, 2)
                        .background(Color.red.opacity(0.88), in: Capsule())
                        .padding(6)
                }

                VStack(alignment: .leading, spacing: 5) {
                    Text(related.username)
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(AuroraColor.textPrimary)
                        .lineLimit(1)

                    if !related.localizedSubtitle.isEmpty {
                        Text(related.localizedSubtitle)
                            .font(.caption)
                            .foregroundStyle(AuroraColor.textSecondary)
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)
                    }

                    if let viewers = related.viewCount.value {
                        Label("\(viewers)", systemImage: "person.2.fill")
                            .font(.caption2)
                            .foregroundStyle(AuroraColor.textTertiary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .hoverEffect(.highlight)
        .frame(minHeight: max(thumbHeight, AuroraMetrics.minTouchTarget))
    }

    // MARK: - 2. 主播信息与在线标签

    private var headerInfoSection: some View {
        VStack(alignment: .leading, spacing: AuroraMetrics.spacingS) {
            HStack(spacing: 8) {
                Text(stream.username)
                    .font(.title2.weight(.bold))
                    .foregroundStyle(AuroraColor.textPrimary)
                    .accessibilityAddTraits(.isHeader)

                HStack(spacing: 4) {
                    Circle()
                        .fill(Color.white)
                        .frame(width: 6, height: 6)
                    Text("live.badge_live".localized)
                        .font(.caption2.weight(.heavy))
                        .foregroundStyle(.white)
                }
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background(Color.red.opacity(0.88), in: Capsule())

                Spacer()

                if let viewers = stream.viewCount.value {
                    HStack(spacing: 4) {
                        Image(systemName: "person.2.fill")
                            .font(.caption2)
                        Text("\(viewers)")
                            .font(.caption.bold().monospacedDigit())
                    }
                    .foregroundStyle(AuroraColor.brandLabel)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(AuroraColor.brandLabel.opacity(0.14), in: Capsule())
                }
            }

            Text(stream.localizedSubtitle.isEmpty ? "live.streaming_now".localized : stream.localizedSubtitle)
                .font(.body)
                .foregroundStyle(AuroraColor.textSecondary)
        }
    }

    // MARK: - 3. 核心动作按钮组

    private var actionButtonsSection: some View {
        GlassEffectContainer(spacing: AuroraMetrics.spacingM) {
            HStack(spacing: AuroraMetrics.spacingM) {
                actionButton(
                    localLikes > 0 ? "heart.fill" : "heart",
                    title: String(format: "live.like_count".localized, localLikes),
                    tint: localLikes > 0 ? Color.pink : AuroraColor.textPrimary
                ) {
                    AuroraHaptics.impact(.medium)
                    localLikes += 1
                }
                actionButton(
                    isBookmarked ? "bookmark.fill" : "bookmark",
                    title: isBookmarked ? "live.bookmarked".localized : "live.bookmark".localized,
                    tint: isBookmarked ? AuroraColor.brandSolid : AuroraColor.textPrimary,
                    isProminent: isBookmarked
                ) {
                    AuroraHaptics.impact(.medium)
                    isBookmarked.toggle()
                }
                actionButton(
                    "bubble.left.and.bubble.right",
                    title: "live.chat_room".localized,
                    tint: AuroraColor.textPrimary
                ) {
                    showChat = true
                }
            }
        }
    }

    @ViewBuilder
    private func actionButton(_ icon: String, title: String, tint: Color, isProminent: Bool = false, action: @escaping () -> Void) -> some View {
        let base = Button(action: action) {
            Label(title, systemImage: icon)
                .font(.subheadline.weight(.semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.82)
                .frame(maxWidth: .infinity, minHeight: 32)
                .padding(.vertical, 4)
        }
        .buttonBorderShape(.capsule)
        .tint(tint)
        .accessibilityLabel(title)

        if isProminent {
            base.buttonStyle(.glassProminent)
        } else {
            base.buttonStyle(.glass)
        }
    }

    private func showHUD(_ text: String) {
        hudTask?.cancel()
        AuroraMotion.perform(AuroraMotion.snappy, reduceMotion: reduceMotion) {
            hudMessage = text
        }
        let task = DispatchWorkItem {
            AuroraMotion.perform(AuroraMotion.quick, reduceMotion: reduceMotion) {
                if self.hudMessage == text {
                    self.hudMessage = nil
                }
            }
        }
        hudTask = task
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.0, execute: task)
    }
}
