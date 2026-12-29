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
  var finalSeconds = 0
  var startGate: VoiceResponseGate?
  var startFailure: Error?
  var permissionGranted: XCTestExpectation?
  private var continuation: AsyncThrowingStream<VoiceAudioChunk, Error>.Continuation?
  func requestPermission() async throws {
    if let startGate { await startGate.wait() }
    if let startFailure { throw startFailure }
    permissionGranted?.fulfill()
  }

  func start() async throws -> AsyncThrowingStream<VoiceAudioChunk, Error> {
    let (stream, continuation) = AsyncThrowingStream<VoiceAudioChunk, Error>.makeStream()
    self.continuation = continuation
    return stream
  }
  func speak(seconds: Int, attenuation: Int16 = 1, sampleLimit: Int? = nil) {
    guard
      let url = Bundle(for: VoiceCaptureFixture.self)
        .url(forResource: "voice-speech", withExtension: "wav"),
      let wav = try? Data(contentsOf: url)
    else {
      XCTFail("The recorded speech fixture is missing")
      return
    }
    var pcm = Data(wav.dropFirst(44))
    pcm.withUnsafeMutableBytes { bytes in
      for offset in stride(from: 0, to: bytes.count, by: 2) {
        let sample = Int16(
          littleEndian: bytes.loadUnaligned(fromByteOffset: offset, as: Int16.self))
        bytes.storeBytes(
          of: (sample / attenuation).littleEndian, toByteOffset: offset, as: Int16.self)
      }
    }
    var audio = Data()
    for _ in 0..<seconds { audio.append(pcm) }
    record(sampleLimit.map { Data(audio.prefix($0 * 2)) } ?? audio)
  }
  func record(_ pcm: Data) {
    continuation?.yield(VoiceAudioChunk(pcm: pcm, level: 0.3))
  }
  func stop() {
    if finalSeconds > 0 { speak(seconds: finalSeconds) }
    continuation?.finish()
    continuation = nil
  }
}

final class VoiceComposerState: Sendable {
  struct State: Sendable {
    var remote = ComposerDraft()
    var quotaError: URLError?
    var quotaGate: VoiceResponseGate?
    var quotaAllowed = true
    var quotaApproved = false
    var audioUploads = 0
    var staged: XCTestExpectation?
    var discardGate: VoiceResponseGate?
    var packetOffsets: [Int] = []
    var samples: Int?
    var uploadedAudioBytes: [Int] = []
    var uploadedBeforeQuota = false
    var transcriptionRequested: XCTestExpectation?
    var sentMessages = 0
    var failPolish = false
    var polishRequests = 0
    var gate: VoiceResponseGate?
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
  @MainActor private static let voiceOnlySwitches = Computed { _ in
    WorkspaceFeatureSwitches.Confirmed(
      switches: SidebarFeatureSwitches(enabled: ["composerVoiceOnly"]), revision: 1)
  }
  let state: VoiceComposerState
  let http: ChatHTTPFixture
  init(clipRead: XCTestExpectation? = nil) {
    let delivered = voiceClipReadCompletion(clipRead)
    let state = VoiceComposerState()
    self.state = state
    let recording = Bundle(for: VoiceComposerFixture.self).url(
      forResource: "voice-speech", withExtension: "wav")
    http = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path, request.url?.query) {
      case ("PATCH", "/api/chat-drafts/composer", nil):
        let remote = try JSONDecoder().decode(ComposerDraft.self, from: chatRequestBody(request))
        state.value.withLock { $0.remote = remote }
        return ChatHTTPResponse(status: 204, body: "")
      case ("GET", "/api/chat-drafts/composer", nil):
        let data = try JSONEncoder().encode(state.value.withLock { $0.remote })
        return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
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
        // The draft's voice chip resolves the uploaded clip to show its length.
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/web/file-url",
            query: ["file_id": VoiceComposerFixture.voiceClipID]),
          let recording
        else { throw URLError(.unsupportedURL) }
        var file: [String: MessageJSON] = [
          "url": .string(recording.absoluteString),
          "downloadUrl": .string(recording.absoluteString),
          "publicUrl": .null, "expiresAt": .string("2099-01-01T00:00:00Z")
        ]
        if let samples = state.value.withLock({ $0.samples }) {
          file["voiceDurationSeconds"] = .number(Decimal(samples) / 16_000)
        }
        return try ChatHTTPResponse(didDeliver: delivered, json: file)
      case ("GET", "/api/voice-io/quota", nil):
        let quota = state.value.withLock { value in
          value.quotaApproved = false
          return (value.quotaGate, value.quotaError, value.quotaAllowed)
        }
        if let gate = quota.0 { await gate.wait() }
        if let failure = quota.1 { throw failure }
        state.value.withLock { $0.quotaApproved = quota.2 }
        return ChatHTTPResponse(body: "{\"allowed\":\(quota.2),\"count\":0,\"limit\":60}")
      case ("POST", "/api/voice-io/transcribe/segment", nil):
        let byteCount = try FixtureVoiceSegment(request).audioByteCount
        let requested = state.value.withLock { value in
          value.audioUploads += 1
          value.uploadedAudioBytes.append(byteCount)
          if !value.quotaApproved { value.uploadedBeforeQuota = true }
          let requested = value.transcriptionRequested
          value.transcriptionRequested = nil
          return requested
        }
        requested?.fulfill()
        return ChatHTTPResponse(body: #"{"transcript":"spoken words","language":"en"}"#)
      case ("POST", "/api/voice-io/polish/segments", nil):
        state.value.withLock { $0.polishRequests += 1 }
        if let gate = state.value.withLock({ $0.gate }) { await gate.wait() }
        if state.value.withLock({ $0.failPolish }) {
          return ChatHTTPResponse(
            status: 503, body: #"{"error":{"code":"PROVIDER_UNAVAILABLE","message":"Busy"}}"#)
        }
        return ChatHTTPResponse(body: #"{"text":"spoken words"}"#)
      case ("POST", "/api/chat/events", nil):
        state.value.withLock { $0.sentMessages += 1 }
        return ChatHTTPResponse(status: 500, body: #"{"error":{"message":"No send requested"}}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
  }

  @MainActor func composer(
    root: URL, capture: VoiceCaptureFixture, target: ChatDraftTarget = .workspace,
    syncDrafts: Bool = false, allowsVoiceMessages: Bool = false, voiceOnly: Bool = false,
    didFail: @escaping @MainActor (Error) -> Void = { XCTFail($0.localizedDescription) }
  )
    -> ComposerDraftStore
  {
    let client = http.client
    let storage = ChatDraftStorage(
      scope: ChatCacheScope(
        apiBaseURL: http.baseURL, userID: "voice-user", workspaceID: "voice-org"),
      directory: root)
    return ComposerDraftStore(
      target: target,
      commands: ChatCommands(client: client, sync: ChatSync(client: client)),
      graph: makeTestWorkspaceGraph(),
      repository: syncDrafts ? ChatDraftRepository(client: client) : nil,
      storage: storage, allowsVoiceMessages: allowsVoiceMessages,
      featureSwitches: voiceOnly ? Self.voiceOnlySwitches : nil,
      didFail: didFail, voiceCapture: capture)
  }
}

/// A clip may appear more than once. Only its first completed file-URL response releases the case.
func voiceClipReadCompletion(_ expectation: XCTestExpectation?) -> @Sendable () -> Void {
  let pending = Mutex(expectation)
  return {
    pending.withLock { value in
      value?.fulfill()
      value = nil
    }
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
