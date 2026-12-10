import AVFoundation
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class UserMessageVoiceTests: XCTestCase {
  func testLegacyInterleavedRecordingsAggregateIntoOnePlayerAboveTheBody() async throws {
    let recording = try XCTUnwrap(
      Bundle(for: Self.self).url(forResource: "voice-speech", withExtension: "wav"))
    let directory = CacheTestDirectory(owner: self).url
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    for id in ["first", "second", "other"] {
      try FileManager.default.copyItem(at: recording, to: directory.appending(path: id + ".wav"))
    }
    let http = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", let url = request.url, url.path == "/api/web/file-url",
        let id = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
          .first(where: { $0.name == "file_id" })?.value, ["first", "second", "other"].contains(id)
      else { throw URLError(.unsupportedURL) }
      let source = directory.appending(path: id + ".wav").absoluteString
      return try ChatHTTPResponse(json: ["url": source, "downloadUrl": source])
    }
    let commands = ChatCommands(client: http.client, sync: ChatSync(client: http.client))
    let viewer = MessageAttachmentStore(commands: commands, graph: makeTestWorkspaceGraph()) { _ in
    }
    let outputs = VoiceClipOutputFixture()
    let playback = outputs.playback(commands.artifacts)
    defer {
      playback.stop()
      viewer.close()
      commands.closeFileCache()
    }
    let message = try sentMessage(
      #"""
      {"type":"text","text":"早 "},
      {"type":"voice","clips":[{"fileId":"first"},{"fileId":"second"}]},
      {"type":"text","text":" https://example.com "},{"type":"voice","clips":[{"fileId":"other"}]},
      {"type":"text","text":" 好"}
      """#)
    let host = UIHostingController(
      rootView: UserMessageView(
        message: message, webURL: http.baseURL, viewer: viewer, loadsAttachments: true,
        voicePlayback: playback
      ) { EmptyView() })
    let window = try await mountNativeHost(host) { window in
      let controls = nativeViews(in: window).compactMap { $0 as? VoiceClipControl }
      return controls.count == 1 && controls.allSatisfy { $0.duration != nil && !$0.isHidden }
    }
    defer { unmount(window) }
    let views = nativeViews(in: window)
    let inline = UserMessageInlineText(
      parts: try XCTUnwrap(message.userMessage?.transcriptBodyParts), webURL: http.baseURL
    ).content
    XCTAssertFalse(String(inline.characters).contains("\u{fffc}"))
    XCTAssertTrue(
      inline.runs.contains { $0.link == URL(string: "https://example.com") })
    let controls = views.compactMap { $0 as? VoiceClipControl }
    XCTAssertEqual(controls.count, 1)
    let clip = try XCTUnwrap(controls.first)
    XCTAssertEqual(clip.style, .compact)
    XCTAssertEqual(clip.fileIDs, ["first", "second", "other"])
    XCTAssertEqual(try XCTUnwrap(clip.duration), 3, accuracy: 0.02)
    let hit = window.hitTest(
      clip.convert(CGPoint(x: clip.bounds.midX, y: clip.bounds.midY), to: window), with: nil)
    XCTAssertTrue(hit === clip)

    clip.sendActions(for: .touchUpInside)
    try await eventually { clip.accessibilityLabel == "Pause voice recording" }
    let output = try XCTUnwrap(outputs.made.last)
    XCTAssertEqual(
      output.urls.map(\.lastPathComponent), ["first.wav", "second.wav", "other.wav"])
    XCTAssertTrue(output.isPlaying)
    // Time inside the last recording continues after the two recordings before it.
    output.send(.progress(index: 2, seconds: 0.25))
    XCTAssertEqual(clip.accessibilityValue, spokenTime(2.25))
    output.send(.finished)
    XCTAssertTrue(output.isClosed)
    XCTAssertEqual(clip.accessibilityLabel, "Play voice recording")
    XCTAssertEqual(clip.accessibilityValue, spokenTime(try XCTUnwrap(clip.duration)))
  }

  func testRecordingThatCannotPlayOffersRetry() async throws {
    let recording = try XCTUnwrap(
      Bundle(for: Self.self).url(forResource: "voice-speech", withExtension: "wav"))
    let http = ChatHTTPFixture { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/web/file-url", query: ["file_id": "clip"])
      else { throw URLError(.unsupportedURL) }
      return try ChatHTTPResponse(
        json: ["url": recording.absoluteString, "downloadUrl": recording.absoluteString])
    }
    let commands = ChatCommands(client: http.client, sync: ChatSync(client: http.client))
    let outputs = VoiceClipOutputFixture()
    let playback = outputs.playback(commands.artifacts)
    defer {
      playback.stop()
      commands.closeFileCache()
    }
    let clip = VoiceClipControl(fileIDs: ["clip"], style: .full, playback: playback, fontSize: 17)

    clip.sendActions(for: .touchUpInside)
    try await eventually { clip.accessibilityLabel == "Pause voice recording" }
    let output = try XCTUnwrap(outputs.made.last)
    output.send(.failed)
    XCTAssertTrue(output.isClosed)
    XCTAssertEqual(clip.accessibilityLabel, "Retry voice recording")
  }

  func testRecordingsWithoutWrittenTextUseOnePlayerWithOrWithoutAnUploadedFile() async throws {
    let http = ChatHTTPFixture { _ in throw URLError(.unsupportedURL) }
    let commands = ChatCommands(client: http.client, sync: ChatSync(client: http.client))
    let viewer = MessageAttachmentStore(commands: commands, graph: makeTestWorkspaceGraph()) { _ in
    }
    let playback = VoiceClipPlayback(artifacts: commands.artifacts)
    defer {
      viewer.close()
      commands.closeFileCache()
    }
    let recordings = #"""
      {"type":"voice","clips":[{"fileId":"a"}]},{"type":"voice","clips":[{"fileId":"b"}]}
      """#
    let file =
      #"{"type":"file","fileId":"upload","filenameSnapshot":"Imported.m4a","contentType":"audio/mp4"}"#
    let messages = try [recordings, recordings + "," + file].map { try sentMessage($0) }
    let host = UIHostingController(
      rootView: VStack {
        ForEach(Array(messages.enumerated()), id: \.offset) { _, message in
          UserMessageView(
            message: message, webURL: http.baseURL, viewer: viewer,
            loadsAttachments: false, voicePlayback: playback
          ) { EmptyView() }
        }
      })
    let window = try await mountNativeHost(host) { window in
      nativeViews(in: window).compactMap { $0 as? VoiceClipControl }.count == 2
    }
    defer { unmount(window) }
    let players = nativeViews(in: window).compactMap { $0 as? VoiceClipControl }
    XCTAssertEqual(Set(players.map(\.style)), [.full, .compact])
    XCTAssertEqual(players.map(\.fileIDs), [["a", "b"], ["a", "b"]])
  }

  private func sentMessage(_ parts: String) throws -> ChatMessage {
    let data = Data("{\"version\":1,\"parts\":[\(parts)]}".utf8)
    let document = try JSONDecoder().decode(ChatUserMessage.self, from: data)
    return ChatMessage(
      id: "sent", role: .user, text: document.displayText, attachments: try document.attachments(),
      createdAt: .now, isQueued: false, isError: false, userMessage: document)
  }

  /// The player's time as VoiceOver reads it.
  private func spokenTime(_ seconds: TimeInterval) -> String {
    Duration.seconds(seconds).formatted(.units(allowed: [.minutes, .seconds], width: .wide))
  }
}

/// Stands in for audio output. It keeps the queue it was given and reports playback only when the
/// test sends an event, so the player's behavior does not wait for audio to play in real time.
@MainActor
private final class VoiceClipOutputFixture {
  @MainActor
  final class Output: VoiceClipOutput {
    let urls: [URL]
    private let report: @MainActor (VoiceClipOutputEvent) -> Void
    private(set) var isPlaying = false
    private(set) var isClosed = false

    init(assets: [AVURLAsset], report: @escaping @MainActor (VoiceClipOutputEvent) -> Void) {
      urls = assets.map(\.url)
      self.report = report
    }

    func play() { isPlaying = true }

    func pause() { isPlaying = false }

    func close() {
      isPlaying = false
      isClosed = true
    }

    /// Reports what native playback would report. Like native output, it is silent once closed.
    func send(_ event: VoiceClipOutputEvent) {
      guard !isClosed else { return }
      report(event)
    }
  }

  private(set) var made: [Output] = []

  /// A player that renders through this fixture. It also leaves the process-wide audio session
  /// alone, because activating it can block for seconds.
  func playback(_ artifacts: ChatArtifacts) -> VoiceClipPlayback {
    VoiceClipPlayback(
      artifacts: artifacts, audioSession: AppAudioSession(system: InactiveAudioSession()),
      output: make)
  }

  private func make(
    _ assets: [AVURLAsset], report: @escaping @MainActor (VoiceClipOutputEvent) -> Void
  ) -> any VoiceClipOutput {
    let output = Output(assets: assets, report: report)
    made.append(output)
    return output
  }
}

private struct InactiveAudioSession: AudioSessionSystem {
  func configure(_ use: AppAudioSession.Use) throws {}
  func setActive(_ active: Bool) throws {}
}
