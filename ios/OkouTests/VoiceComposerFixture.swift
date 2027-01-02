import AVFoundation
import CCState
import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class VoiceCaptureFixture: VoiceAudioCapture {
  var permissionFailure: Error?
  var startFailure: Error?
  private var continuation: AsyncThrowingStream<VoiceAudioChunk, Error>.Continuation?
  func requestPermission() async throws {
    if let permissionFailure { throw permissionFailure }
  }

  func start() async throws -> AsyncThrowingStream<VoiceAudioChunk, Error> {
    if let startFailure { throw startFailure }
    let (stream, continuation) = AsyncThrowingStream<VoiceAudioChunk, Error>.makeStream()
    self.continuation = continuation
    return stream
  }
  func speak(seconds: Int) {
    guard
      let url = Bundle(for: VoiceCaptureFixture.self)
        .url(forResource: "voice-speech", withExtension: "wav"),
      let wav = try? Data(contentsOf: url)
    else {
      XCTFail("The recorded speech fixture is missing")
      return
    }
    let pcm = wav.dropFirst(44)
    var audio = Data()
    for _ in 0..<seconds { audio.append(pcm) }
    continuation?.yield(VoiceAudioChunk(pcm: audio, level: 0.3))
  }
  func emit(levels: [Float]) {
    let silence = Data(repeating: 0, count: 64)
    for level in levels {
      continuation?.yield(VoiceAudioChunk(pcm: silence, level: level))
    }
  }
  func stop() {
    continuation?.finish()
    continuation = nil
  }
}

final class VoiceComposerState: Sendable {
  struct State: Sendable {
    var offline = false
    var staged: XCTestExpectation?
    var discardGate: VoiceResponseGate?
    var packetOffsets: [Int] = []
    var samples: Int?
    var fileReads: [String] = []
  }
  let value = Mutex(State())

  func uploadVoice(_ request: URLRequest) async throws -> ChatHTTPResponse {
    struct Patch: Decodable {
      let offset: Int
      let packets: [String]
      let samples: Int?
      let discard: Bool
    }
    let patch = try JSONDecoder().decode(Patch.self, from: chatRequestBody(request))
    if patch.discard {
      if let gate = value.withLock({ $0.discardGate }) { await gate.wait() }
      return ChatHTTPResponse(body: #"{"offset":0}"#)
    }
    if value.withLock({ $0.offline }) { throw URLError(.secureConnectionFailed) }
    value.withLock {
      $0.packetOffsets.append(patch.offset)
      $0.samples = patch.samples
      if patch.samples == nil { $0.staged?.fulfill() }
    }
    let offset = patch.offset + patch.packets.count
    if patch.samples == nil { return ChatHTTPResponse(body: #"{"offset":\#(offset)}"#) }
    return ChatHTTPResponse(
      body: #"{"offset":\#(offset),"fileId":"\#(VoiceComposerFixture.voiceClipID)"}"#)
  }
}

final class VoiceComposerFixture: Sendable {
  static let voiceClipID = "73000000-0000-4000-8000-000000000002"
  static let legacyClipID = "73000000-0000-4000-8000-000000000003"
  let state: VoiceComposerState
  let http: ChatHTTPFixture
  let commands: ChatCommands
  init() {
    let state = VoiceComposerState()
    self.state = state
    let recording = Bundle(for: VoiceComposerFixture.self).url(
      forResource: "voice-speech", withExtension: "wav")
    http = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path, request.url?.query) {
      case ("PATCH", "/api/uploads/voice", nil):
        return try await state.uploadVoice(request)
      case ("POST", "/api/uploads/prepare/private", nil):
        let uploadURL = try XCTUnwrap(
          URL(string: "/voice-object", relativeTo: request.url)?.absoluteURL)
        return try ChatHTTPResponse(json: [
          "id": MessageJSON.string(VoiceComposerFixture.voiceClipID),
          "filename": .string("Voice recording.wav"), "uploadHeaders": .object([:]),
          "contentType": .string("audio/wav"), "uploadUrl": .string(uploadURL.absoluteString)
        ])
      case ("PUT", "/voice-object", nil):
        XCTAssertEqual(Data(chatRequestBody(request).prefix(4)), Data("RIFF".utf8))
        return ChatHTTPResponse(body: "")
      case ("POST", "/api/uploads/complete", nil):
        guard
          let body = try? JSONDecoder().decode(
            [String: String].self, from: chatRequestBody(request)),
          body == ["id": Self.voiceClipID]
        else { throw URLError(.unsupportedURL) }
        return try ChatHTTPResponse(json: [
          "id": MessageJSON.string(VoiceComposerFixture.voiceClipID),
          "filename": .string("Voice recording.wav"), "contentType": .string("audio/wav"),
          "size": .number(32044), "url": .string("/artifacts/voice.wav")
        ])
      case ("GET", "/api/web/file-url", _):
        guard
          let id = [Self.voiceClipID, Self.legacyClipID].first(where: {
            matchesChatRequest(
              request, method: "GET", path: "/api/web/file-url", query: ["file_id": $0])
          }),
          let recording
        else { throw URLError(.unsupportedURL) }
        var file: [String: MessageJSON] = [
          "url": .string(recording.absoluteString),
          "downloadUrl": .string(recording.absoluteString),
          "publicUrl": .null, "expiresAt": .string("2099-01-01T00:00:00Z")
        ]
        let samples = state.value.withLock {
          $0.fileReads.append(id)
          return $0.samples
        }
        if id == Self.voiceClipID, let samples {
          file["voiceDurationSeconds"] = .number(Decimal(samples) / 16_000)
        }
        return try ChatHTTPResponse(json: file)
      default: throw URLError(.unsupportedURL)
      }
    }
    let client = http.client
    commands = ChatCommands(client: client, sync: ChatSync(client: client))
  }

  func storage(root: URL) -> ChatDraftStorage {
    ChatDraftStorage(
      scope: ChatCacheScope(
        apiBaseURL: http.baseURL, userID: "voice-user", workspaceID: "voice-org"),
      directory: root)
  }

  @MainActor func composer(
    root: URL, capture: VoiceCaptureFixture, target: ChatDraftTarget = .workspace,
    didFail: @escaping @MainActor (Error) -> Void = { XCTFail($0.localizedDescription) }
  )
    -> ComposerDraftStore
  {
    ComposerDraftStore(
      target: target, commands: commands,
      graph: makeTestWorkspaceGraph(),
      storage: storage(root: root),
      didFail: didFail, voiceCapture: capture)
  }
}

final class VoiceResponseGate: Sendable {
  private struct State: Sendable {
    var released = false
    var continuation: CheckedContinuation<Void, Never>?
  }
  let started: XCTestExpectation
  private let state = Mutex(State())
  init(started: XCTestExpectation) { self.started = started }
  func wait() async {
    await withCheckedContinuation { value in
      let released = state.withLock { state in
        if state.released { return true }
        state.continuation = value
        return false
      }
      started.fulfill()
      if released { value.resume() }
    }
  }
  func release() {
    let continuation = state.withLock { state in
      state.released = true
      let continuation = state.continuation
      state.continuation = nil
      return continuation
    }
    continuation?.resume()
  }
}
