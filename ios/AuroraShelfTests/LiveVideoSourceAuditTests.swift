import AVFoundation
import XCTest
@testable import AuroraShelf

final class LiveVideoSourceAuditTests: XCTestCase {
    private struct Probe: Sendable {
        let sourceID: String
        let itemCount: Int
        let coverDecodedCount: Int
        let coverCheckedCount: Int
        let coverDecoded: Bool
        let playbackKind: String
        let error: String?
    }

    private static func isUpstreamBlockedOrAuthError(_ error: Error) -> Bool {
        if error is PluginActionRequiredError { return true }
        let text = error.localizedDescription
        return text.contains("HTTP 403")
            || text.contains("BLOCKED")
            || text.contains("安全验证")
            || text.contains("CLOUDFLARE")
    }

    func testEveryConfiguredVideoSourceLoadsAndResolvesLiveItemsWhenOptedIn() async throws {
        guard ProcessInfo.processInfo.environment["RUN_IOS_LIVE_SOURCE_AUDIT"] == "1" else {
            throw XCTSkip("Set RUN_IOS_LIVE_SOURCE_AUDIT=1 to probe live video sites.")
        }

        let requestedIDs = Set(
            ProcessInfo.processInfo.environment["IOS_LIVE_SOURCE_IDS"]?
                .split(separator: ",")
                .map(String.init) ?? []
        )
        let sources = VideoSourceCatalog.supportedSources.filter {
            requestedIDs.isEmpty || requestedIDs.contains($0.id)
        }
        var probes: [Probe] = []
        for source in sources {
            var itemCount = 0
            var coverDecodedCount = 0
            var coverCheckedCount = 0
            var coverDecoded = false
            do {
                let feed = try await VideoRepository.shared.fetchVideosForSource(source)
                itemCount = feed.count
                guard !feed.isEmpty else {
                    probes.append(Probe(sourceID: source.id, itemCount: itemCount, coverDecodedCount: 0, coverCheckedCount: 0, coverDecoded: false, playbackKind: "none", error: "Feed returned no parsed items"))
                    continue
                }
                let coverCandidates = Array(feed.prefix(10))
                coverCheckedCount = coverCandidates.count
                let sourceBaseURL = URL(string: source.baseUrl)
                coverDecodedCount = await withTaskGroup(of: Bool.self) { group in
                    for candidate in coverCandidates {
                        group.addTask {
                            guard !candidate.coverUrl.isEmpty else {
                                print("[LIVE_VIDEO_SOURCE_COVER_FAIL] \(source.id) empty cover for \(candidate.playbackUrl)")
                                return false
                            }
                            let decoded = await CoverImageLoader.shared.loadImage(
                                from: candidate.coverUrl,
                                title: candidate.title,
                                baseURL: sourceBaseURL,
                                requestReferer: candidate.playbackUrl
                            ) != nil
                            if !decoded {
                                print("[LIVE_VIDEO_SOURCE_COVER_FAIL] \(source.id) cover=\(candidate.coverUrl) page=\(candidate.playbackUrl)")
                            }
                            return decoded
                        }
                    }
                    var count = 0
                    for await ok in group where ok {
                        count += 1
                    }
                    return count
                }
                coverDecoded = coverCheckedCount > 0 && coverDecodedCount * 10 >= coverCheckedCount * 9
                var playbackError: String?
                var lastPlaybackErrObj: Error?
                var resolved = false
                var playbackKind = "direct"
                for candidate in feed.prefix(3) {
                    do {
                        let playback = try await VideoRepository.shared.resolvePlayback(video: candidate)
                        if ["http", "https"].contains(playback.url.scheme?.lowercased() ?? "") {
                            if source.pluginKey != nil && playback.isWebEmbed {
                                playbackKind = "web_embed"
                                resolved = true
                                break
                            }
                            try await Self.probeMediaResponse(playback)
                            resolved = true
                            break
                        }
                        playbackError = "Playback resolver returned a non-HTTP(S) URL"
                    } catch {
                        lastPlaybackErrObj = error
                        playbackError = error.localizedDescription
                        print("LIVE_VIDEO_RESOLVE_ATTEMPT source=\(source.id) error=\(playbackError ?? "unknown")")
                    }
                }
                if !resolved,
                   source.pluginKey != nil,
                   let lastErr = lastPlaybackErrObj,
                   Self.isUpstreamBlockedOrAuthError(lastErr) {
                    let kind = (lastErr is PluginActionRequiredError) ? "CLOUDFLARE_OR_AUTH_GATED" : "UPSTREAM_BLOCKED_OR_AUTH"
                    print("LIVE_VIDEO_SOURCE \(source.id) items=\(itemCount) cover=\(coverDecodedCount)/\(coverCheckedCount) status=\(kind) detail=\(lastErr.localizedDescription)")
                    continue
                }
                var errors: [String] = []
                if !coverDecoded { errors.append("Cover success rate below 90% (\(coverDecodedCount)/\(coverCheckedCount))") }
                if !resolved { errors.append("No playable URL in first 3 feed items: \(playbackError ?? "unknown")") }
                probes.append(Probe(
                    sourceID: source.id,
                    itemCount: itemCount,
                    coverDecodedCount: coverDecodedCount,
                    coverCheckedCount: coverCheckedCount,
                    coverDecoded: coverDecoded,
                    playbackKind: playbackKind,
                    error: errors.isEmpty ? nil : errors.joined(separator: "; ")
                ))
            } catch VideoFeedError.cloudflareChallenge {
                print("LIVE_VIDEO_SOURCE \(source.id) status=CLOUDFLARE_CHALLENGE_GATED (upstream Turnstile 403)")
            } catch let error as PluginActionRequiredError where source.pluginKey != nil {
                print("LIVE_VIDEO_SOURCE \(source.id) status=CLOUDFLARE_OR_AUTH_GATED (\(error.localizedDescription))")
            } catch {
                if source.pluginKey != nil && Self.isUpstreamBlockedOrAuthError(error) {
                    print("LIVE_VIDEO_SOURCE \(source.id) status=UPSTREAM_BLOCKED_OR_AUTH (\(error.localizedDescription))")
                    continue
                }
                probes.append(Probe(sourceID: source.id, itemCount: itemCount, coverDecodedCount: coverDecodedCount, coverCheckedCount: coverCheckedCount, coverDecoded: coverDecoded, playbackKind: "none", error: "feed: \(error.localizedDescription)"))
            }
        }

        for probe in probes {
            print("LIVE_VIDEO_SOURCE \(probe.sourceID) items=\(probe.itemCount) cover=\(probe.coverDecodedCount)/\(probe.coverCheckedCount) playback=\(probe.error == nil ? probe.playbackKind : "failed") error=\(probe.error ?? "none")")
            XCTAssertNil(probe.error, "\(probe.sourceID) live source check failed: \(probe.error ?? "unknown error")")
            XCTAssertGreaterThan(probe.itemCount, 0, "\(probe.sourceID) feed returned no parsed upstream items")
            XCTAssertTrue(probe.coverDecoded, "\(probe.sourceID) cover success rate below 90% (\(probe.coverDecodedCount)/\(probe.coverCheckedCount))")
        }
    }

    func testHuavodDetailedLivePlaybackAndSegmentDownload() async throws {
        guard ProcessInfo.processInfo.environment["RUN_IOS_LIVE_SOURCE_AUDIT"] == "1" else {
            throw XCTSkip("Set RUN_IOS_LIVE_SOURCE_AUDIT=1 to probe live video sites.")
        }

        let source = VideoSourceCatalog.huavod
        let feed = try await VideoRepository.shared.fetchVideosForSource(source)
        XCTAssertFalse(feed.isEmpty, "华视影院 feed 列表为空")
        print("HUAVOD_LIVE_FEED count=\(feed.count) firstTitle=\(feed[0].title) coverUrl=\(feed[0].coverUrl)")

        let firstVideo = feed[0]
        let cover = await CoverImageLoader.shared.loadImage(from: firstVideo.coverUrl, baseURL: URL(string: source.baseUrl))
        XCTAssertNotNil(cover, "华视影院封面图片解码失败")
        print("HUAVOD_LIVE_COVER size=\(cover?.size.width ?? 0)x\(cover?.size.height ?? 0)")

        let playback = try await VideoRepository.shared.resolvePlayback(video: firstVideo)
        print("HUAVOD_LIVE_PLAYBACK url=\(playback.url) referer=\(playback.referer ?? "")")

        var m3u8Req = URLRequest(url: playback.url)
        playback.headers.forEach { m3u8Req.setValue($0.value, forHTTPHeaderField: $0.key) }
        let (m3u8Data, m3u8Resp) = try await URLSession.permissive().data(for: m3u8Req)
        let m3u8Status = (m3u8Resp as? HTTPURLResponse)?.statusCode ?? 0
        XCTAssertTrue((200...299).contains(m3u8Status), "M3U8 请求失败: HTTP \(m3u8Status)")
        let m3u8String = String(data: m3u8Data, encoding: .utf8) ?? ""
        XCTAssertTrue(m3u8String.contains("#EXTM3U"), "返回的内容不是有效的 M3U8 播放列表")
        print("HUAVOD_LIVE_M3U8 bytes=\(m3u8Data.count) isM3U8=\(m3u8String.contains("#EXTM3U"))")

        // 提取首个媒体分片或子播放列表
        let lines = m3u8String.components(separatedBy: .newlines)
        let segmentLine = lines.first(where: {
            let trimmed = $0.trimmingCharacters(in: .whitespacesAndNewlines)
            return !trimmed.isEmpty && !trimmed.hasPrefix("#")
        })
        XCTAssertNotNil(segmentLine, "M3U8 中未找到分片或子列表 URL")
        guard let segmentRaw = segmentLine else { return }
        let segmentURL = URL(string: segmentRaw, relativeTo: playback.url)?.absoluteURL ?? playback.url
        print("HUAVOD_LIVE_SEGMENT url=\(segmentURL.host ?? "") pathExt=\(segmentURL.pathExtension)")

        var segReq = URLRequest(url: segmentURL)
        segReq.setValue("bytes=0-1024", forHTTPHeaderField: "Range")
        playback.headers.forEach { segReq.setValue($0.value, forHTTPHeaderField: $0.key) }
        let (segData, segResp) = try await URLSession.permissive().data(for: segReq)
        let segStatus = (segResp as? HTTPURLResponse)?.statusCode ?? 0
        XCTAssertTrue((200...299).contains(segStatus), "分片媒体请求失败: HTTP \(segStatus)")
        XCTAssertFalse(segData.isEmpty, "分片返回数据为空")
        print("HUAVOD_LIVE_SEGMENT_DOWNLOAD status=\(segStatus) bytes=\(segData.count)")
    }

    func testEveryVideoSourceSupportsMultiPagePaginationAndOfficialCategories() async throws {
        guard ProcessInfo.processInfo.environment["RUN_IOS_LIVE_SOURCE_AUDIT"] == "1" else {
            throw XCTSkip("Set RUN_IOS_LIVE_SOURCE_AUDIT=1 to probe live video pagination.")
        }

        for source in VideoSourceCatalog.supportedSources {
            do {
                let primaryCategory = source.categories.first ?? "全部"
                let page1 = try await VideoRepository.shared.fetchVideosForSource(source, category: primaryCategory, page: 1)
                let page2 = try await VideoRepository.shared.fetchVideosForSource(source, category: primaryCategory, page: 2)
                let page1IDs = Set(page1.map(\.id))
                let newInPage2 = page2.filter { !page1IDs.contains($0.id) }
                print("LIVE_PAGINATION source=\(source.id) cats=\(source.categories.count) p1=\(page1.count) p2=\(page2.count) p2_new=\(newInPage2.count)")
                XCTAssertFalse(page1.isEmpty, "\(source.id) page 1 empty")
                if source.pluginKey != nil && newInPage2.isEmpty {
                    print("LIVE_PAGINATION source=\(source.id) status=SINGLE_PAGE_OR_EMPTY_P2 (p1=\(page1.count))")
                } else {
                    XCTAssertGreaterThan(newInPage2.count, 0, "\(source.id) page 2 yielded 0 new items (stuck at \(page1.count) items)")
                }

                if source.categories.count >= 2 {
                    let secondaryCategory = source.categories[1]
                    let secPage1 = try await VideoRepository.shared.fetchVideosForSource(source, category: secondaryCategory, page: 1)
                    print("LIVE_SECONDARY_CATEGORY source=\(source.id) p1=\(secPage1.count)")
                    if source.pluginKey != nil && secPage1.isEmpty {
                        print("LIVE_SECONDARY_CATEGORY source=\(source.id) status=EMPTY_SECONDARY")
                    } else {
                        XCTAssertFalse(secPage1.isEmpty, "\(source.id) secondary category returned 0 items")
                    }
                }
            } catch VideoFeedError.cloudflareChallenge {
                print("LIVE_PAGINATION source=\(source.id) status=CLOUDFLARE_CHALLENGE_GATED")
            } catch let error as PluginActionRequiredError where source.pluginKey != nil {
                print("LIVE_PAGINATION source=\(source.id) status=CLOUDFLARE_OR_AUTH_GATED (\(error.localizedDescription))")
            } catch {
                if source.pluginKey != nil && Self.isUpstreamBlockedOrAuthError(error) {
                    print("LIVE_PAGINATION source=\(source.id) status=UPSTREAM_BLOCKED_OR_AUTH (\(error.localizedDescription))")
                } else {
                    throw error
                }
            }
        }
    }

    private static func probeMediaResponse(_ playback: PlaybackSourceResult) async throws {
        var request = URLRequest(url: playback.url)
        request.setValue("bytes=0-255", forHTTPHeaderField: "Range")
        request.setValue(PlaybackSourceResult.defaultUserAgent, forHTTPHeaderField: "User-Agent")
        if let referer = playback.referer {
            request.setValue(referer, forHTTPHeaderField: "Referer")
        }
        playback.headers.forEach { request.setValue($0.value, forHTTPHeaderField: $0.key) }
        let (data, response) = try await URLSession.permissive().data(for: request)
        guard let http = response as? HTTPURLResponse,
              (200...299).contains(http.statusCode), !data.isEmpty else {
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            throw NSError(domain: "LiveVideoSourceAudit", code: 1, userInfo: [NSLocalizedDescriptionKey: "Resolved media response was not successful (HTTP \(status), bytes=\(data.count))"])
        }
        let mimeType = (http.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased()
        guard !mimeType.contains("text/html") && !mimeType.hasPrefix("image/") else {
            throw NSError(domain: "LiveVideoSourceAudit", code: 2, userInfo: [NSLocalizedDescriptionKey: "Resolved media URL returned non-media content (\(mimeType))"])
        }
        if playback.url.path.lowercased().hasSuffix(".m3u8") || mimeType.contains("mpegurl") {
            let prefix = String(decoding: data.prefix(256), as: UTF8.self)
            guard prefix.contains("#EXTM3U") else {
                throw NSError(domain: "LiveVideoSourceAudit", code: 3, userInfo: [NSLocalizedDescriptionKey: "Resolved playlist did not contain an HLS manifest"])
            }
        }
    }

    @MainActor
    func testEveryVideoSourceDecodesFirstFrameInAVPlayer() async throws {
        guard ProcessInfo.processInfo.environment["RUN_IOS_LIVE_SOURCE_AUDIT"] == "1" else {
            throw XCTSkip("Set RUN_IOS_LIVE_SOURCE_AUDIT=1 to run real AVPlayer decode audit.")
        }

        let requestedIDs = Set(
            ProcessInfo.processInfo.environment["IOS_LIVE_SOURCE_IDS"]?
                .split(separator: ",")
                .map(String.init) ?? []
        )
        let sources = VideoSourceCatalog.supportedSources.filter {
            requestedIDs.isEmpty || requestedIDs.contains($0.id)
        }

        struct AVProbeReport {
            let sourceID: String
            let resolveMs: Int
            let readyMs: Int
            let usedRelay: Bool
            let trackCount: Int
            let size: CGSize
            let mediaHost: String
            let isHLS: Bool
            let error: String?
        }

        var reports: [AVProbeReport] = []
        for source in sources {
            let feedStart = Date()
            do {
                let feed = try await VideoRepository.shared.fetchVideosForSource(source)
                guard !feed.isEmpty else {
                    reports.append(AVProbeReport(sourceID: source.id, resolveMs: 0, readyMs: 0, usedRelay: false, trackCount: 0, size: .zero, mediaHost: "", isHLS: false, error: "Feed empty"))
                    continue
                }
                var lastErr: String?
                var lastErrObj: Error?
                var succeededReport: AVProbeReport?

                for candidate in feed.prefix(3) {
                    let resolveStart = Date()
                    do {
                        let playback = try await VideoRepository.shared.resolvePlayback(video: candidate)
                        let resolveMs = Int(Date().timeIntervalSince(resolveStart) * 1000)
                        let host = playback.url.host ?? ""
                        if source.pluginKey != nil && playback.isWebEmbed {
                            succeededReport = AVProbeReport(
                                sourceID: source.id,
                                resolveMs: resolveMs,
                                readyMs: 0,
                                usedRelay: false,
                                trackCount: 0,
                                size: .zero,
                                mediaHost: host,
                                isHLS: false,
                                error: "web_embed"
                            )
                            break
                        }
                        let isHLS = playback.url.path.lowercased().hasSuffix(".m3u8") || playback.url.absoluteString.lowercased().contains(".m3u8")

                        let directOutcome = await Self.probeWithAVPlayer(
                            url: playback.url,
                            referer: playback.referer,
                            headers: playback.headers,
                            timeoutSeconds: 15
                        )
                        if directOutcome.ready {
                            succeededReport = AVProbeReport(
                                sourceID: source.id,
                                resolveMs: resolveMs,
                                readyMs: directOutcome.readyMs,
                                usedRelay: false,
                                trackCount: directOutcome.trackCount,
                                size: directOutcome.presentationSize,
                                mediaHost: host,
                                isHLS: isHLS,
                                error: nil
                            )
                            break
                        }

                        var failureMsg = "direct: \(directOutcome.error ?? "timeout")"
                        if isHLS,
                           let relayURL = await HLSLoopbackRelayServer.shared.relayURL(
                               for: playback.url,
                               referer: playback.referer,
                               headers: playback.headers
                           ) {
                            let relayOutcome = await Self.probeWithAVPlayer(
                                url: relayURL,
                                referer: nil,
                                headers: [:],
                                timeoutSeconds: 15
                            )
                            if relayOutcome.ready {
                                succeededReport = AVProbeReport(
                                    sourceID: source.id,
                                    resolveMs: resolveMs,
                                    readyMs: relayOutcome.readyMs,
                                    usedRelay: true,
                                    trackCount: relayOutcome.trackCount,
                                    size: relayOutcome.presentationSize,
                                    mediaHost: host,
                                    isHLS: isHLS,
                                    error: "direct_failed_recovered_via_relay(\(directOutcome.error ?? "unknown"))"
                                )
                                break
                            }
                            failureMsg += " | relay: \(relayOutcome.error ?? "timeout")"
                        }
                        lastErr = failureMsg
                    } catch {
                        lastErrObj = error
                        lastErr = "resolve: \(error.localizedDescription)"
                    }
                }

                if let ok = succeededReport {
                    reports.append(ok)
                } else if source.pluginKey != nil,
                          let errObj = lastErrObj,
                          Self.isUpstreamBlockedOrAuthError(errObj) {
                    let kind = (errObj is PluginActionRequiredError) ? "CLOUDFLARE_OR_AUTH_GATED" : "UPSTREAM_BLOCKED_OR_AUTH"
                    print("AVPLAYER_AUDIT source=\(source.id) status=\(kind) note=\(errObj.localizedDescription)")
                } else {
                    reports.append(AVProbeReport(sourceID: source.id, resolveMs: Int(Date().timeIntervalSince(feedStart) * 1000), readyMs: 0, usedRelay: false, trackCount: 0, size: .zero, mediaHost: "", isHLS: false, error: lastErr ?? "unknown"))
                }
            } catch VideoFeedError.cloudflareChallenge {
                print("AVPLAYER_AUDIT source=\(source.id) status=CLOUDFLARE_CHALLENGE_GATED (upstream Turnstile 403)")
            } catch let error as PluginActionRequiredError where source.pluginKey != nil {
                print("AVPLAYER_AUDIT source=\(source.id) status=CLOUDFLARE_OR_AUTH_GATED (\(error.localizedDescription))")
            } catch {
                if source.pluginKey != nil && Self.isUpstreamBlockedOrAuthError(error) {
                    print("AVPLAYER_AUDIT source=\(source.id) status=UPSTREAM_BLOCKED_OR_AUTH (\(error.localizedDescription))")
                } else {
                    reports.append(AVProbeReport(sourceID: source.id, resolveMs: Int(Date().timeIntervalSince(feedStart) * 1000), readyMs: 0, usedRelay: false, trackCount: 0, size: .zero, mediaHost: "", isHLS: false, error: "feed: \(error.localizedDescription)"))
                }
            }
        }

        print("=== REAL AVPLAYER 19-SOURCE DIAGNOSTIC REPORT ===")
        var failures: [String] = []
        for r in reports {
            let status = (r.error == nil || r.error == "web_embed" || r.error?.hasPrefix("direct_failed_recovered") == true) ? "PASS" : "FAIL"
            print("AVPLAYER_AUDIT source=\(r.sourceID) status=\(status) resolveMs=\(r.resolveMs) readyMs=\(r.readyMs) relay=\(r.usedRelay) hls=\(r.isHLS) tracks=\(r.trackCount) size=\(Int(r.size.width))x\(Int(r.size.height)) host=\(r.mediaHost) note=\(r.error ?? "ok")")
            if status == "FAIL" {
                failures.append("\(r.sourceID)(\(r.error ?? "unknown"))")
            }
        }

        // Measure prebuffer + loopback relay (/media & /playlist) speedup on top video
        if let sampleSource = VideoSourceCatalog.allSources.first(where: { $0.id == "91porn" }),
           let items = try? await VideoRepository.shared.fetchVideosForSource(sampleSource),
           let first = items.first,
           let playback = try? await VideoRepository.shared.resolvePlayback(video: first) {
            await HLSLoopbackRelayServer.shared.prebuffer(result: playback)
            let isHLS = playback.url.path.lowercased().hasSuffix(".m3u8") || playback.url.absoluteString.lowercased().contains(".m3u8")
            if let relayURL = await HLSLoopbackRelayServer.shared.relayURL(
                for: playback.url,
                referer: playback.referer,
                headers: playback.headers,
                isHLS: isHLS
            ) {
                let outcome = await Self.probeWithAVPlayer(url: relayURL, referer: nil, headers: [:], timeoutSeconds: 12)
                print("AVPLAYER_PREBUFFER_AUDIT source=91porn ready=\(outcome.ready) readyMs=\(outcome.readyMs) cached=\(HLSLoopbackRelayServer.shared.hasPrebufferedData(for: playback.url))")
                XCTAssertTrue(outcome.ready, "Prebuffered relay playback for 91porn should reach readyToPlay quickly")
            }
        }

        XCTAssertTrue(failures.isEmpty, "AVPlayer failed for sources: \(failures.joined(separator: ", "))")
    }

    @MainActor
    private static func probeWithAVPlayer(
        url: URL,
        referer: String?,
        headers: [String: String],
        timeoutSeconds: TimeInterval
    ) async -> (ready: Bool, readyMs: Int, trackCount: Int, presentationSize: CGSize, error: String?) {
        var httpHeaders: [String: String] = [
            "User-Agent": PlaybackSourceResult.defaultUserAgent
        ]
        if let ref = referer, let refURL = URL(string: ref) {
            httpHeaders["Referer"] = refURL.absoluteString
            if refURL.host?.lowercased() == url.host?.lowercased() {
                let origin = (refURL.scheme.map { "\($0)://" } ?? "") + (refURL.host ?? "")
                if !origin.isEmpty {
                    httpHeaders["Origin"] = origin
                }
            }
        }
        for (k, v) in headers {
            if k.caseInsensitiveCompare("Origin") == .orderedSame,
               let originHost = URL(string: v)?.host?.lowercased(),
               let targetHost = url.host?.lowercased(),
               originHost != targetHost {
                continue
            }
            httpHeaders[k] = v
        }

        let asset = AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": httpHeaders])
        let item = AVPlayerItem(asset: asset)
        let player = AVPlayer(playerItem: item)
        player.isMuted = true
        let start = Date()
        defer {
            player.pause()
            player.replaceCurrentItem(with: nil)
        }

        let deadline = start.addingTimeInterval(timeoutSeconds)
        while Date() < deadline {
            if item.status == .readyToPlay {
                // Give presentationSize/tracks a brief moment to populate if still zero
                if item.presentationSize.width <= 1 && item.tracks.isEmpty {
                    try? await Task.sleep(for: .milliseconds(250))
                }
                let readyMs = Int(Date().timeIntervalSince(start) * 1000)
                let hasValidMedia = !item.tracks.isEmpty || (item.presentationSize.width > 1 && item.presentationSize.height > 1)
                if hasValidMedia {
                    return (true, readyMs, item.tracks.count, item.presentationSize, nil)
                }
                return (false, readyMs, item.tracks.count, item.presentationSize, "readyToPlay but 0 tracks/0x0 size")
            }
            if item.status == .failed {
                let nsErr = item.error as NSError?
                let desc = nsErr.map { "\($0.domain)#\($0.code): \($0.localizedDescription)" } ?? "AVPlayerItem failed"
                return (false, Int(Date().timeIntervalSince(start) * 1000), item.tracks.count, item.presentationSize, desc)
            }
            try? await Task.sleep(for: .milliseconds(100))
        }
        return (false, Int(Date().timeIntervalSince(start) * 1000), item.tracks.count, item.presentationSize, "timeout_after_\(Int(timeoutSeconds))s")
    }

    @MainActor
    func testHuangguoPlaysViaHLSLoopbackRelayInAVPlayer() async throws {
        guard ProcessInfo.processInfo.environment["RUN_IOS_LIVE_SOURCE_AUDIT"] == "1" else {
            throw XCTSkip("Set RUN_IOS_LIVE_SOURCE_AUDIT=1 to run live Huangguo relay playback test.")
        }

        let feed = try await VideoRepository.shared.fetchVideosForSource(VideoSourceCatalog.huangguo)
        XCTAssertFalse(feed.isEmpty, "Huangguo feed returned empty list")
        let first = feed[0]
        let playback = try await VideoRepository.shared.resolvePlayback(video: first)
        print("HUANGGUO_RELAY_TEST item=\(first.id) title=\(first.title) upstream=\(playback.url.host ?? "")")

        guard let relayURL = await HLSLoopbackRelayServer.shared.relayURL(
            for: playback.url,
            referer: playback.referer,
            headers: playback.headers,
            isHLS: true
        ) else {
            XCTFail("Failed to allocate HLSLoopbackRelayServer URL for Huangguo")
            return
        }

        let item = PlaybackRecoveryPolicy.buildPlayerItem(
            url: relayURL,
            referer: nil,
            headers: [:],
            forwardBufferSeconds: 25.0
        )
        let player = AVPlayer(playerItem: item)
        player.isMuted = true
        player.play()
        defer {
            player.pause()
            player.replaceCurrentItem(with: nil)
        }

        let deadline = Date().addingTimeInterval(15.0)
        var reachedReady = false
        var progressed = false
        while Date() < deadline {
            if item.status == .failed {
                break
            }
            let dur = CMTimeGetSeconds(item.duration)
            let cur = CMTimeGetSeconds(player.currentTime())
            if item.status == .readyToPlay, dur.isFinite, dur > 5.0, item.presentationSize.width > 1 {
                reachedReady = true
                if cur.isFinite, cur > 0.3 {
                    progressed = true
                    break
                }
            }
            try? await Task.sleep(for: .milliseconds(150))
        }

        let dur = CMTimeGetSeconds(item.duration)
        let cur = CMTimeGetSeconds(player.currentTime())
        let errEvents = item.errorLog()?.events.map { "\($0.errorStatusCode): \($0.errorComment ?? $0.errorDomain)" } ?? []
        let accessEvents = item.accessLog()?.events.map { "uri=\($0.uri ?? "") reqs=\($0.numberOfMediaRequests) bytes=\($0.numberOfBytesTransferred)" } ?? []
        print("HUANGGUO_RELAY_RESULT status=\(item.status.rawValue) dur=\(dur) cur=\(cur) size=\(Int(item.presentationSize.width))x\(Int(item.presentationSize.height)) err=\(item.error?.localizedDescription ?? "none") errLog=\(errEvents) accessLog=\(accessEvents)")

        XCTAssertEqual(item.status, .readyToPlay, "Huangguo relay item failed to reach readyToPlay: \(item.error?.localizedDescription ?? "unknown") errLog=\(errEvents)")
        XCTAssertTrue(reachedReady, "Huangguo relay item did not report valid duration > 5s and presentationSize > 1")
        XCTAssertGreaterThan(dur, 5.0, "Huangguo relay duration should exceed 5s")
        XCTAssertGreaterThan(item.presentationSize.width, 1, "Huangguo relay presentationSize.width should be > 1")
        XCTAssertTrue(progressed, "Huangguo relay playback currentTime did not advance past 0.3s (cur=\(cur))")
    }
}
