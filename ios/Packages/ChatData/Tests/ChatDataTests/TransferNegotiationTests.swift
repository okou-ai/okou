import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@MainActor
final class TransferNegotiationTests: XCTestCase {
  func testSilentTranscriptionReturnsAnEmptyEditAndBoundsTheSurroundingContext() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/voice-io/transcribe/segment")
      return .init(status: 204, body: "")
    }
    let padding = String(repeating: "x", count: 1200)
    let client = VoiceInputClient(client: api.client)
    let result = try await client.transcribe(
      pcm: Data(count: 32000), previousTranscript: padding + "last", overlapSeconds: 0,
      totalSeconds: 1,
      context: .init(before: padding + "near", selected: "here", after: "next" + padding))
    XCTAssertEqual(result, "")
    let upload = try FixtureVoiceSegment(trace.single())
    XCTAssertEqual(upload.audioByteCount, 32000)
    let context = try JSONDecoder().decode(
      VoiceEditorContext.self, from: XCTUnwrap(upload.editorContext))
    XCTAssertEqual(context.before, String(padding.prefix(996)) + "near")
    XCTAssertEqual(context.after, "next" + String(padding.prefix(996)))
    XCTAssertEqual(context.selected, "here")
    let options = try JSONDecoder().decode(MessageJSON.self, from: upload.options)
    XCTAssertEqual(options["previousTranscript"]?.string, String(padding.prefix(996)) + "last")
  }

  func testLongDictationKeepsTheFirstAndLastCheckpointInTheSamePolishRequest() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/voice-io/polish/segments")
      return try .init(json: ["text": "done"])
    }
    let chunks = (1...257).map { "word\($0)" }
    let text = try await VoiceInputClient(client: api.client).polish(["\n"] + chunks + [" "])
    XCTAssertEqual(text, "done")
    let transmitted = try XCTUnwrap(trace.single().fields()["segments"]?.elements)
    XCTAssertLessThanOrEqual(transmitted.count, 128)
    XCTAssertEqual(
      transmitted.compactMap(\.string).joined(separator: " "), chunks.joined(separator: " "))
  }

  func testAQuotaErrorRetainsVoiceSpecificRecoveryInformation() async throws {
    let api = ChatHTTPFixture.api { req in
      try req.require("POST", "/api/voice-io/polish/segments")
      return .init(status: 402, errorCode: "AUDIO_INPUT_QUOTA_EXCEEDED", message: "Limit")
    }
    do {
      _ = try await VoiceInputClient(client: api.client).polish(["grocery list"])
      XCTFail("Over-quota edit accepted")
    } catch let error as APIClientError {
      XCTAssertEqual(error.serverCode, "AUDIO_INPUT_QUOTA_EXCEEDED")
      XCTAssertEqual(error.statusCode, 402)
    }
  }

  private func selectedFile(size: Int) throws -> URL {
    let files = CacheTestDirectory(owner: self)
    try FileManager.default.createDirectory(at: files.url, withIntermediateDirectories: true)
    let file = files.url.appendingPathComponent("notes.txt")
    try Data().write(to: file)
    let output = try FileHandle(forWritingTo: file)
    defer { try? output.close() }
    try output.truncate(atOffset: UInt64(size))
    return file
  }

  func testOverLimitFileIsRejectedBeforeAnyUploadIsAllocated() async throws {
    let trace = RequestEvidence()
    let api = trace.server { _ in throw URLError(.unsupportedURL) }
    let file = try selectedFile(size: 512 * 1024 * 1024 + 1)
    do {
      _ = try await api.commands.uploadAttachment(
        file: file, filename: "notes.txt", contentType: "text/plain")
      XCTFail("Oversized file accepted")
    } catch ChatError.invalidContract(let reason) { XCTAssertTrue(reason.contains("512")) }
    XCTAssertTrue(trace.all.isEmpty)
  }

  private nonisolated static func preparedUpload(_ request: URLRequest, id: String) throws
    -> ChatHTTPResponse
  {
    try request.require("POST", "/api/uploads/prepare")
    let url = try XCTUnwrap(URL(string: "/put/\(id)", relativeTo: request.url))
    return .init(
      body: """
        {"id":"\(id)","filename":"notes.txt","contentType":"text/plain","uploadUrl":"\(url.absoluteString)","uploadHeaders":{}}
        """)
  }

  func testLastTransferUsesANewSignedURLAndOnlyCompletesTheReplacement() async throws {
    let trace = RequestEvidence()
    let api = trace.server { request in
      switch request.url?.path {
      case "/api/uploads/prepare":
        return try Self.preparedUpload(
          request, id: trace.all.count == 1 ? fixtureRun : fixtureThread)
      case "/put/\(fixtureRun)":
        try request.require("PUT", "/put/\(fixtureRun)")
        return .init(status: 503, body: "", headers: ["Retry-After": "0"])
      case "/put/\(fixtureThread)":
        try request.require("PUT", "/put/\(fixtureThread)")
        return .init(status: 200, body: "")
      default:
        try request.require("POST", "/api/uploads/complete")
        XCTAssertEqual(try request.fields()["id"]?.string, fixtureThread)
        return .init(
          body: """
            {"id":"\(fixtureThread)","filename":"notes.txt","contentType":"text/plain","size":5,"url":"artifact://\(fixtureThread)"}
            """)
      }
    }
    let file = try selectedFile(size: 5)
    let uploaded = try await api.commands.uploadAttachment(
      file: file, filename: "notes.txt", contentType: "text/plain")
    XCTAssertEqual(uploaded.id, fixtureThread)
    XCTAssertEqual(
      trace.all.compactMap { $0.url?.lastPathComponent },
      [
        "prepare", fixtureRun, fixtureRun, fixtureRun, fixtureRun, "prepare", fixtureThread,
        "complete"
      ])
  }

  func testStorageRateLimitKeepsTheServerDelayWithoutExtendingTheTransferBudget() async throws {
    let trace = RequestEvidence()
    let api = trace.server { request in
      if request.url?.lastPathComponent == "prepare" {
        return try Self.preparedUpload(
          request, id: trace.all.count == 1 ? fixtureRun : fixtureThread)
      }
      let replacement = request.url?.lastPathComponent == fixtureThread
      try request.require("PUT", "/put/\(replacement ? fixtureThread : fixtureRun)")
      return .init(status: 429, body: "", headers: ["Retry-After": replacement ? "17" : "0"])
    }
    let file = try selectedFile(size: 5)
    do {
      _ = try await api.commands.uploadAttachment(
        file: file, filename: "notes.txt", contentType: "text/plain")
      XCTFail("Unexpected upload success")
    } catch let error as APIClientError {
      XCTAssertEqual(error.retryAfter, 17)
    }
    XCTAssertEqual(
      trace.all.compactMap { $0.url?.lastPathComponent },
      ["prepare", fixtureRun, fixtureRun, fixtureRun, fixtureRun, "prepare", fixtureThread])
  }

  func testMalformedPartPlanReleasesTheAllocatedUploadWithoutSendingAnyBytes() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      if req.url?.lastPathComponent == "prepare" {
        try req.require("POST", "/api/uploads/prepare")
        return .init(
          body: """
            {"id":"\(fixtureRun)","filename":"notes.txt","contentType":"text/plain","multipart":{"uploadId":"upload-1","partSize":5242880,"parts":[{"partNumber":2,"uploadUrl":"https://storage.invalid/part"}]}}
            """)
      }
      try req.require("POST", "/api/uploads/multipart/abort")
      return .init(status: 204, body: "")
    }
    let file = try selectedFile(size: 5 * 1024 * 1024)
    do {
      _ = try await api.commands.uploadAttachment(
        file: file, filename: "notes.txt", contentType: "text/plain")
      XCTFail("Gap in multipart plan accepted")
    } catch APIClientError.incompatibleData {
      XCTAssertEqual(trace.all.compactMap { $0.url?.lastPathComponent }, ["prepare", "abort"])
    }
    XCTAssertEqual(try trace.all.first?.fields()["multipart"], .bool(true))
    XCTAssertEqual(try trace.all.last?.fields()["uploadId"]?.string, "upload-1")
  }

  func testAnInsecureObjectDestinationCannotReceiveAnUploadedDocument() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/uploads/prepare")
      return .init(
        body: """
          {"id":"\(fixtureRun)","filename":"notes.txt","contentType":"text/plain","uploadUrl":"http://storage.invalid/notes","uploadHeaders":{}}
          """)
    }
    let file = try selectedFile(size: 10)
    do {
      _ = try await api.commands.uploadAttachment(
        file: file, filename: "notes.txt", contentType: "text/plain")
      XCTFail("Insecure PUT accepted")
    } catch APIClientError.invalidURL {
      XCTAssertEqual(try trace.single().url?.lastPathComponent, "prepare")
    }
  }
}
