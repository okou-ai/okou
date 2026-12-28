import Foundation
import OkouCore
import Sentry
import XCTest

@MainActor
final class SentryHTTPCollector {
  private let directory: URL
  private let process: Process

  init(tags: [String: String] = [:]) throws {
    directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    process = Process()
    let output = Pipe()
    process.executableURL = URL(fileURLWithPath: "/usr/bin/python3")
    process.arguments = [
      "-u", "-c",
      #"""
      import gzip, http.server, json, pathlib, socketserver, sys, uuid
      root = pathlib.Path(sys.argv[1])
      class Collector(http.server.BaseHTTPRequestHandler):
          timeout = 5
          def do_POST(self):
              body = self.rfile.read(int(self.headers['Content-Length']))
              if self.headers.get('Content-Encoding') == 'gzip':
                  body = gzip.decompress(body)
              header, _, remaining = body.partition(b'\n')
              envelope = json.loads(header)
              events = []
              while remaining:
                  line, _, remaining = remaining.partition(b'\n')
                  if not line.strip():
                      continue
                  item = json.loads(line)
                  length = item.get('length')
                  if length is None:
                      payload, _, remaining = remaining.partition(b'\n')
                  else:
                      payload, remaining = remaining[:length], remaining[length:].lstrip(b'\n')
                  if item.get('type') == 'event':
                      event = json.loads(payload)
                      events.append((event['event_id'], payload))
                  elif item.get('type') == 'attachment':
                      directory = root / envelope['event_id']
                      directory.mkdir(parents=True, exist_ok=True)
                      target = directory / pathlib.Path(item['filename']).name
                      temporary = root / ('.' + envelope['event_id'] + '.' + uuid.uuid4().hex + '.tmp')
                      temporary.write_bytes(payload)
                      temporary.replace(target)
              # A visible event receipt means its attachments are also complete.
              for event_id, payload in events:
                  target = root / (event_id + '.json')
                  temporary = root / ('.' + event_id + '.' + uuid.uuid4().hex + '.tmp')
                  temporary.write_bytes(payload)
                  temporary.replace(target)
              self.send_response(200)
              self.send_header('Content-Type', 'application/json')
              self.send_header('Content-Length', '2')
              self.send_header('Connection', 'close')
              self.end_headers()
              self.wfile.write(b'{}')
              self.wfile.flush()
          def log_message(self, *args):
              pass
      class Server(http.server.ThreadingHTTPServer):
          daemon_threads = True
          def server_bind(self):
              socketserver.TCPServer.server_bind(self)
              self.server_name = '127.0.0.1'
              self.server_port = self.server_address[1]
      server = Server(('127.0.0.1', 0), Collector)
      print(server.server_port, flush=True)
      server.serve_forever()
      """#,
      directory.path,
    ]
    process.standardOutput = output
    process.standardError = FileHandle.standardError
    do {
      try process.run()
      var portOutput = Data()
      while !portOutput.contains(UInt8(ascii: "\n")) {
        let chunk = output.fileHandleForReading.availableData
        if chunk.isEmpty { break }
        portOutput.append(chunk)
      }
      let port = try XCTUnwrap(
        String(data: portOutput, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines))
      _ = try XCTUnwrap(Int(port), "Sentry collector must announce its listening port")
      DesktopTelemetry.start(
        dsn: "http://public@127.0.0.1:\(port)/42", version: "0.54.1",
        environment: "integration-test", cacheDirectory: directory.appendingPathComponent("cache"),
        tags: tags)
    } catch {
      if process.isRunning {
        process.terminate()
        process.waitUntilExit()
      }
      try? FileManager.default.removeItem(at: directory)
      throw error
    }
  }

  // Hold the main queue until the real watchdog has reported to the local server.
  // An XCTest wait would pump the main run loop and prevent the stall.
  func blockMainQueueUntilEvent() throws {
    let directory = self.directory
    let descriptor = open(directory.path, O_EVTONLY | O_CLOEXEC)
    guard descriptor >= 0 else { throw CocoaError(.fileReadUnknown) }
    let receipt = DispatchSemaphore(value: 0)
    let watcher = DispatchSource.makeFileSystemObjectSource(
      fileDescriptor: descriptor, eventMask: .write, queue: .global())
    watcher.setCancelHandler { @Sendable in Darwin.close(descriptor) }
    watcher.setEventHandler { @Sendable in
      let names = try? FileManager.default.contentsOfDirectory(atPath: directory.path)
      if names?.contains(where: { $0.hasSuffix(".json") }) == true { receipt.signal() }
    }
    watcher.activate()
    defer { watcher.cancel() }
    XCTAssertEqual(receipt.wait(timeout: .now() + 15), .success)
  }

  func events(expectedCount: Int, file: StaticString = #filePath, line: UInt = #line)
    async throws -> [JSONValue]
  {
    let directory = directory
    @Sendable func eventFiles() throws -> [URL] {
      try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        .filter { $0.pathExtension == "json" }
    }
    func flush(timeout: TimeInterval) async {
      await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
        DispatchQueue.global(qos: .userInitiated).async {
          SentrySDK.flush(timeout: timeout)
          done.resume()
        }
      }
    }

    // Sentry Cocoa 9.30.0 can end a flush early on an unrelated drain or a nil response, or stall
    // cached delivery when the request queue reports not ready. Retry short flushes within one
    // bounded deadline until the collector publishes every expected receipt.
    let deadline = ContinuousClock.now + .seconds(15)
    let flushSlice: TimeInterval = 1.0
    let pollSlice: TimeInterval = 0.25
    func remaining() -> TimeInterval {
      max(0, ContinuousClock.now.duration(to: deadline).seconds)
    }

    await flush(timeout: min(flushSlice, remaining()))
    var files = try eventFiles()
    while files.count < expectedCount {
      let waitLeft = remaining()
      guard waitLeft > 0 else { break }
      let received = XCTNSPredicateExpectation(
        predicate: NSPredicate { _, _ in ((try? eventFiles().count) ?? 0) >= expectedCount },
        object: nil)
      _ = await XCTWaiter.fulfillment(of: [received], timeout: min(pollSlice, waitLeft))
      files = try eventFiles()
      if files.count >= expectedCount { break }
      let flushLeft = remaining()
      guard flushLeft > 0 else { break }
      await flush(timeout: min(flushSlice, flushLeft))
      files = try eventFiles()
    }

    XCTAssertEqual(
      files.count, expectedCount,
      "Expected \(expectedCount) Sentry events, received \(files.count)",
      file: file, line: line)
    return try files.map { try JSONDecoder().decode(JSONValue.self, from: Data(contentsOf: $0)) }
  }

  func attachments(for event: JSONValue) throws -> [String: Data] {
    SentrySDK.flush(timeout: 5)
    let id = try XCTUnwrap(event["event_id"].string)
    let location = directory.appendingPathComponent(id)
    guard FileManager.default.fileExists(atPath: location.path) else { return [:] }
    let files = try FileManager.default.contentsOfDirectory(
      at: location, includingPropertiesForKeys: nil)
    return try Dictionary(
      uniqueKeysWithValues: files.map { ($0.lastPathComponent, try Data(contentsOf: $0)) })
  }

  func close() throws {
    DesktopTelemetry.close()
    if process.isRunning {
      process.terminate()
      process.waitUntilExit()
    }
    try FileManager.default.removeItem(at: directory)
  }
}
