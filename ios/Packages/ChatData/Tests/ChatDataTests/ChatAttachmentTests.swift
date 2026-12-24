import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

private let fileID = "41000000-0000-4000-8000-000000000001"
private let threadID = "41000000-0000-4000-8000-000000000003"

@MainActor
final class ChatAttachmentTests: XCTestCase {
  func testDirectUploadScopesCredentialsAndFinalizesBeforeFileMessage() async throws {
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try Data("invoice".utf8).write(to: file)
    defer { try? FileManager.default.removeItem(at: file) }
    let paths = Mutex<[String]>([])
    let sent = Mutex<Data?>(nil)
    let fixture = ChatHTTPFixture.api(
      onHandledRequest: { request in
        paths.withLock { $0.append(request.url!.path) }
      },
      handler: { request in
        let path = request.url?.path ?? ""
        switch path {
        case "/api/uploads/prepare" where request.httpMethod == "POST":
          let body = try JSONDecoder().decode(Prepare.self, from: chatRequestBody(request))
          XCTAssertEqual(body.filename, "invoice.pdf")
          XCTAssertEqual(body.size, 7)
          XCTAssertNil(body.multipart)
          XCTAssertNotNil(request.value(forHTTPHeaderField: "Authorization"))
          return preparedUpload(request: request)
        case "/storage/file" where request.httpMethod == "PUT" && request.url?.query == nil:
          XCTAssertEqual(chatRequestBody(request), Data("invoice".utf8))
          XCTAssertEqual(request.httpMethod, "PUT")
          XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
          XCTAssertNil(request.value(forHTTPHeaderField: "X-Client-Type"))
          XCTAssertNil(request.value(forHTTPHeaderField: "X-Client-Session-Id"))
          XCTAssertEqual(request.value(forHTTPHeaderField: "x-amz-meta-owner"), "signed-owner")
          return ChatHTTPResponse(status: 200, body: "")
        case "/api/uploads/complete" where request.httpMethod == "POST":
          XCTAssertEqual(
            try JSONDecoder().decode(
              [String: String].self,
              from: chatRequestBody(request))["id"], fileID)
          return completedUpload()
        case "/api/chat/events" where request.httpMethod == "POST":
          try requireChatEventTarget(request, threadID: threadID)
          sent.withLock { $0 = chatRequestBody(request) }
          return ChatHTTPResponse(status: 201, body: "{\"threadId\":\"\(threadID)\"}")
        default: throw URLError(.unsupportedURL)
        }
      })
    let commands = fixture.commands
    let attachment = try await commands.uploadAttachment(
      file: file, filename: "invoice.pdf", contentType: "application/pdf")
    let date = Date()
    let thread = ChatThread(
      id: threadID, title: "Invoice",
      createdAt: date, updatedAt: date, sortAt: date)
    _ = try await commands.send(thread: thread, text: "   ", attachments: [attachment])
    let message = try JSONDecoder().decode(SentMessage.self, from: XCTUnwrap(sent.withLock { $0 }))
    XCTAssertEqual(message.prompt, "(see attached files)")
    XCTAssertFalse(message.hasTextContent)
    XCTAssertEqual(message.userMessage.parts.count, 1)
    XCTAssertEqual(message.userMessage.parts.first?.fileId, fileID)
    XCTAssertEqual(message.userMessage.parts.first?.filenameSnapshot, "invoice.pdf")
    _ = try await commands.send(thread: thread, text: "Please read this", attachments: [attachment])
    let mixed = try JSONDecoder().decode(SentMessage.self, from: XCTUnwrap(sent.withLock { $0 }))
    XCTAssertTrue(mixed.hasTextContent)
    XCTAssertEqual(mixed.prompt, "Please read this")
    XCTAssertEqual(mixed.userMessage.parts.count, 2)
    XCTAssertEqual(mixed.userMessage.parts.first?.text, "Please read this")
    XCTAssertEqual(mixed.userMessage.parts.last?.fileId, fileID)
    XCTAssertEqual(
      Array(paths.withLock { $0 }.prefix(3)),
      ["/api/uploads/prepare", "/storage/file", "/api/uploads/complete"])

    // Clearing the composer removes its copy; both preview paths must keep the uploaded bytes.
    try FileManager.default.removeItem(at: file)
    let sentAttachment = ChatMessageAttachment(
      id: attachment.id, filename: attachment.filename, contentType: attachment.contentType)
    let preview = try await commands.downloadAttachment(sentAttachment)
    XCTAssertEqual(try Data(contentsOf: XCTUnwrap(preview?.url)), Data("invoice".utf8))
    let artifact = ChatArtifact(
      source: .file(attachment.id), filename: attachment.filename,
      contentType: attachment.contentType)
    let (_, shared) = try await commands.artifacts.download(artifact)
    XCTAssertEqual(shared.url, preview?.url)
    commands.closeFileCache()
  }

  func testMultipartRetriesAndAbortsStayIsolatedBetweenConcurrentUploads() async throws {
    // Separate origins, files and sessions intentionally receive the same remote upload ID.
    // Aborting one transfer must not invalidate the other transfer's successful parts.
    async let recovery: Void = Self.verifyAbortAndRestart()
    try await verifyPartialRetry()
    try await recovery
  }

  private func verifyPartialRetry() async throws {
    let partSize = 5 * 1024 * 1024
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    var contents = Data()
    for number in 1...4 { contents.append(Data(repeating: UInt8(number), count: partSize)) }
    contents.append(5)
    try contents.write(to: file)
    defer { try? FileManager.default.removeItem(at: file) }

    let firstFour = expectation(description: "Four independent PUTs reached storage")
    firstFour.expectedFulfillmentCount = 4
    let tail = expectation(description: "The next part uses the first free slot")
    let gates = (0..<4).map { _ in AsyncStream<Void>.makeStream() }
    defer { for gate in gates { gate.continuation.finish() } }
    let attempts = Mutex<[Int: Int]>([:])
    let stored = Mutex<Set<Int>>([])
    let progress = Mutex<[Double]>([])
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/uploads/prepare" where request.httpMethod == "POST":
        return preparedUpload(request: request, partCount: 5)
      case "/api/uploads/multipart/complete" where request.httpMethod == "POST":
        XCTAssertEqual(stored.withLock { $0 }, Set(1...5))
        return ChatHTTPResponse(body: "{\"id\":\"\(fileID)\",\"url\":\"artifact://\(fileID)\"}")
      default:
        guard request.httpMethod == "PUT", let url = request.url,
          let number = Int(url.lastPathComponent),
          (1...5).contains(number), url.path == "/storage/\(number)"
        else { throw URLError(.unsupportedURL) }
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
        XCTAssertEqual(
          chatRequestBody(request),
          Data(repeating: UInt8(number), count: number == 5 ? 1 : partSize))
        let attempt = attempts.withLock {
          $0[number, default: 0] += 1
          return $0[number, default: 0]
        }
        if number <= 4 && attempt == 1 {
          firstFour.fulfill()
          for await _ in gates[number - 1].stream { break }
        }
        if number == 4 {
          if attempt == 1 { throw URLError(.timedOut) }
          if attempt == 2 { return ChatHTTPResponse(status: 503, body: "") }
        }
        if number == 5 {
          XCTAssertEqual(stored.withLock { $0 }, [4])
          tail.fulfill()
        }
        _ = stored.withLock { $0.insert(number) }
        return ChatHTTPResponse(body: "")
      }
    }
    let commands = fixture.commands
    let upload = Task {
      try await commands.uploadAttachment(
        file: file, filename: "movie.mov", contentType: "video/quicktime"
      ) { fraction in
        progress.withLock { $0.append(fraction) }
      }
    }
    defer {
      for gate in gates { gate.continuation.finish() }
      upload.cancel()
      _ = await upload.result
    }
    await fulfillment(of: [firstFour], timeout: 5)
    gates[3].continuation.finish()
    await fulfillment(of: [tail], timeout: 5)
    for gate in gates { gate.continuation.finish() }
    let attachment = try await upload.value
    XCTAssertEqual(attachment.id, fileID)
    XCTAssertEqual(attempts.withLock { $0 }, [1: 1, 2: 1, 3: 1, 4: 3, 5: 1])
    let fractions = progress.withLock { $0 }
    XCTAssertEqual(fractions, fractions.sorted())
    XCTAssertEqual(fractions.last, 1)
  }

  private static func verifyAbortAndRestart() async throws {
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try Data(repeating: 42, count: 5 * 1024 * 1024 + 1).write(to: file)
    defer { try? FileManager.default.removeItem(at: file) }
    let paths = Mutex<[String]>([])
    let failureStatus = Mutex<Int?>(nil)
    let fixture = ChatHTTPFixture.api(
      onHandledRequest: { request in
        paths.withLock { $0.append(request.url!.path) }
      },
      handler: { request in
        let path = request.url?.path ?? ""
        switch path {
        case "/api/uploads/prepare" where request.httpMethod == "POST":
          let body = try JSONDecoder().decode(Prepare.self, from: chatRequestBody(request))
          XCTAssertEqual(body.multipart, true)
          return preparedUpload(request: request, partCount: 2)
        case "/storage/1" where request.httpMethod == "PUT" && request.url?.query == nil:
          XCTAssertEqual(chatRequestBody(request), Data(repeating: 42, count: 5 * 1024 * 1024))
          XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
          if let status = failureStatus.withLock({ $0 }) {
            return ChatHTTPResponse(status: status, body: "")
          }
          return ChatHTTPResponse(status: 200, body: "")
        case "/storage/2" where request.httpMethod == "PUT" && request.url?.query == nil:
          XCTAssertEqual(chatRequestBody(request), Data([42]))
          return ChatHTTPResponse(status: 200, body: "")
        case "/api/uploads/multipart/abort" where request.httpMethod == "POST":
          return ChatHTTPResponse(body: "{\"id\":\"\(fileID)\"}")
        case "/api/uploads/multipart/complete" where request.httpMethod == "POST":
          let body = try JSONDecoder().decode(CompletedParts.self, from: chatRequestBody(request))
          XCTAssertEqual(body.partCount, 2)
          XCTAssertEqual(body.uploadId, "multipart-identity")
          return ChatHTTPResponse(body: "{\"id\":\"\(fileID)\",\"url\":\"artifact://\(fileID)\"}")
        default: throw URLError(.unsupportedURL)
        }
      })
    let commands = fixture.commands
    for (status, expectedAttempts) in [(503, 5), (403, 1)] {
      failureStatus.withLock { $0 = status }
      paths.withLock { $0 = [] }
      do {
        _ = try await commands.uploadAttachment(
          file: file, filename: "movie.mov", contentType: "video/quicktime")
        XCTFail("Failed storage writes must not produce a ready attachment")
      } catch {
        guard case APIClientError.uploadFailed(let responseStatus) = error else { throw error }
        XCTAssertEqual(responseStatus, status)
      }
      let failed = paths.withLock { $0 }
      XCTAssertEqual(failed.filter { $0 == "/storage/1" }.count, expectedAttempts)
      XCTAssertEqual(
        failed.filter { $0.hasPrefix("/api/") },
        [
          "/api/uploads/prepare", "/api/uploads/multipart/abort"
        ])
    }
    failureStatus.withLock { $0 = nil }
    paths.withLock { $0 = [] }
    let attachment = try await commands.uploadAttachment(
      file: file, filename: "movie.mov", contentType: "video/quicktime")
    XCTAssertEqual(attachment.id, fileID)
    let retried = paths.withLock { $0 }
    XCTAssertEqual(retried.first, "/api/uploads/prepare")
    XCTAssertEqual(retried.dropFirst().dropLast().sorted(), ["/storage/1", "/storage/2"])
    XCTAssertEqual(retried.last, "/api/uploads/multipart/complete")
    XCTAssertTrue(FileManager.default.fileExists(atPath: file.path))
  }

  func testCancellingMultipartUploadAbortsWithoutFinalizing() async throws {
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try Data(repeating: 0, count: 5 * 1024 * 1024 + 1).write(to: file)
    defer { try? FileManager.default.removeItem(at: file) }
    let started = expectation(description: "Multipart transfer started")
    let aborted = expectation(description: "Multipart transfer aborted")
    started.expectedFulfillmentCount = 2
    let gates = (0..<2).map { _ in AsyncStream<Void>.makeStream() }
    defer { for gate in gates { gate.continuation.finish() } }
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/uploads/prepare" where request.httpMethod == "POST":
        return preparedUpload(request: request, partCount: 2)
      case "/storage/1", "/storage/2":
        guard request.httpMethod == "PUT", request.url?.query == nil else {
          throw URLError(.unsupportedURL)
        }
        let index = request.url?.lastPathComponent == "1" ? 0 : 1
        started.fulfill()
        for await _ in gates[index].stream { break }
        return ChatHTTPResponse(status: 200, body: "")
      case "/api/uploads/multipart/abort" where request.httpMethod == "POST":
        aborted.fulfill()
        return ChatHTTPResponse(body: "{\"id\":\"\(fileID)\"}")
      default:
        XCTFail("Cancelled uploads must not be finalized")
        throw URLError(.unsupportedURL)
      }
    }
    let commands = fixture.commands
    let upload = Task {
      try await commands.uploadAttachment(
        file: file, filename: "movie.mov", contentType: "video/quicktime")
    }
    await fulfillment(of: [started], timeout: 3)
    upload.cancel()
    do {
      _ = try await upload.value
      XCTFail("Cancellation must propagate")
    } catch {
      XCTAssertTrue(error is CancellationError || (error as? URLError)?.code == .cancelled)
    }
    await fulfillment(of: [aborted], timeout: 3)
  }

  func testOversizedFileIsRejectedBeforeAllocatingStorage() async throws {
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    XCTAssertTrue(FileManager.default.createFile(atPath: file.path, contents: nil))
    defer { try? FileManager.default.removeItem(at: file) }
    let handle = try FileHandle(forWritingTo: file)
    try handle.truncate(atOffset: UInt64(ChatAttachment.maximumUploadSize + 1))
    try handle.close()
    let fixture = ChatHTTPFixture.api { _ in
      XCTFail("Oversized files must not allocate remote storage")
      throw URLError(.unsupportedURL)
    }
    let commands = fixture.commands
    do {
      _ = try await commands.uploadAttachment(
        file: file, filename: "large.zip", contentType: "application/zip")
      XCTFail("Oversized files must be rejected")
    } catch { XCTAssertTrue(error.localizedDescription.contains("512 MB")) }
  }

  func testLargeVideoSurvivesDraftRemovalUntilReplacedOrClosed() async throws {
    let fixture = ChatHTTPFixture.api { _ in throw URLError(.unsupportedURL) }
    let commands = fixture.commands
    defer { commands.closeFileCache() }
    let size = 256 * 1024 * 1024 + 1
    func finishVideo(_ id: String) throws -> ChatArtifact {
      // Exercise the post-upload file lifetime without transferring hundreds of MiB in CI.
      let source = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
      try Data("movie".utf8).write(to: source)
      defer { try? FileManager.default.removeItem(at: source) }
      let handle = try FileHandle(forWritingTo: source)
      defer { try? handle.close() }
      try handle.truncate(atOffset: UInt64(size))
      let upload = ChatAttachment(
        id: id, filename: "Serve.mov", contentType: "video/quicktime", size: size)
      let retained = try ChatAttachmentFile.retaining(
        source, filename: upload.filename, attachmentID: id)
      commands.artifacts.retainUpload(retained, attachment: upload)
      return ChatArtifact(
        source: .file(id), filename: upload.filename, contentType: upload.contentType)
    }

    let first = try finishVideo("first")
    let firstURL = try XCTUnwrap(commands.artifacts.uploadedFile(first)?.url)
    let sizeOnDisk = try firstURL.resourceValues(forKeys: [.fileSizeKey]).fileSize
    XCTAssertEqual(sizeOnDisk, size)
    let next = try finishVideo("next")
    let nextURL = try XCTUnwrap(commands.artifacts.uploadedFile(next)?.url)
    XCTAssertFalse(FileManager.default.fileExists(atPath: firstURL.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: nextURL.path))
    commands.closeFileCache()
    XCTAssertFalse(FileManager.default.fileExists(atPath: nextURL.path))
  }
}

private struct Prepare: Decodable {
  let filename: String
  let size: Int
  let multipart: Bool?
}
private struct CompletedParts: Decodable {
  let partCount: Int
  let uploadId: String
}
private struct SentMessage: Decodable {
  let prompt: String
  let hasTextContent: Bool
  let userMessage: Document
  struct Document: Decodable {
    let parts: [Part]
    struct Part: Decodable {
      let type: String
      let fileId: String?
      let filenameSnapshot: String?
      let text: String?
    }
  }
}

private func preparedUpload(request: URLRequest, partCount: Int? = nil) -> ChatHTTPResponse {
  let origin = "https://\(request.url!.host!)"
  let transfer: String
  if let partCount {
    let parts = (1...partCount).map { number in
      "{\"partNumber\":\(number),\"uploadUrl\":\"\(origin)/storage/\(number)\"}"
    }.joined(separator: ",")
    transfer =
      "\"multipart\":{\"uploadId\":\"multipart-identity\",\"partSize\":5242880,\"parts\":[\(parts)]}"
  } else {
    transfer =
      "\"uploadUrl\":\"\(origin)/storage/file\",\"uploadHeaders\":{\"x-amz-meta-owner\":\"signed-owner\"}"
  }
  return ChatHTTPResponse(
    body:
      "{\"id\":\"\(fileID)\",\"filename\":\"invoice.pdf\",\"contentType\":\"application/pdf\",\"size\":7,\"url\":\"artifact://\(fileID)\",\(transfer)}"
  )
}

private func completedUpload() -> ChatHTTPResponse {
  ChatHTTPResponse(
    body:
      "{\"id\":\"\(fileID)\",\"filename\":\"invoice.pdf\",\"contentType\":\"application/pdf\",\"size\":7,\"url\":\"artifact://\(fileID)\"}"
  )
}
