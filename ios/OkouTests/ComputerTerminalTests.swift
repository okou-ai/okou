import Foundation
import GhosttyTerminal
import XCTest

@testable import Okou

private actor TerminalPeer {
  struct Request: Decodable {
    let type: String
    let id: String?
    let cols: Int?
    let rows: Int?
    let data: String?
  }

  private(set) var requests: [Request] = []

  func receive(_ packet: Data) throws {
    let length = packet.prefix(4).reduce(0) { $0 << 8 | Int($1) }
    guard (1...65_536).contains(length), packet.count == length + 4 else {
      throw ComputerConnectionFailure.unsupported
    }
    requests.append(try JSONDecoder().decode(Request.self, from: packet.dropFirst(4)))
  }
}

@MainActor
final class ComputerTerminalTests: XCTestCase {
  private let id = UUID().uuidString
  private let peer = TerminalPeer()

  func testTerminalChordsSendSemanticKeysAndLeaveOrdinaryTextToGhostty() {
    var sent: [TerminalKeyPress] = []
    let keys = ComputerTerminalKeys { sent.append($0) }

    keys.tap(.control)
    XCTAssertFalse(keys.handle("中文"))
    XCTAssertFalse(keys.handle("paste"))
    XCTAssertTrue(keys.handle("C"))
    XCTAssertFalse(keys.handle("c"))
    keys.tap(.shift)
    XCTAssertTrue(keys.handle("a"))
    keys.tap(.command)
    keys.tap(.shift)
    XCTAssertTrue(keys.handle("z"))

    XCTAssertEqual(
      sent,
      [
        TerminalKeyPress(.c, modifiers: .ctrl),
        TerminalKeyPress(.a, modifiers: .shift),
        TerminalKeyPress(.z, modifiers: [.super_, .shift])
      ])
  }

  func testLockedTerminalKeysSpanNavigationAndCannotSurviveDismissal() {
    var sent: [TerminalKeyPress] = []
    let keys = ComputerTerminalKeys { sent.append($0) }

    keys.shortcut("Escape")
    keys.lock(.option)
    keys.toggleArrows()
    keys.shortcut("ArrowLeft")
    keys.tap(.shift)
    keys.shortcut("Tab")
    keys.toggleArrows()
    XCTAssertTrue(keys.handle("\u{7f}"))
    keys.release()
    XCTAssertFalse(keys.handle("x"))
    keys.shortcut("PageDown")
    keys.lock(.control)
    keys.close()
    keys.shortcut("Tab")
    XCTAssertFalse(keys.handle("c"))

    XCTAssertEqual(
      sent,
      [
        TerminalKeyPress(.escape),
        TerminalKeyPress(.arrowLeft, modifiers: .alt),
        TerminalKeyPress(.tab, modifiers: [.alt, .shift]),
        TerminalKeyPress(.backspace, modifiers: .alt),
        TerminalKeyPress(.pageDown)
      ])
  }

  private func makeTerminalSession(resume: String = "") -> ComputerTerminalSession {
    ComputerTerminalSession(
      resume: resume, write: { [peer] in try await peer.receive($0) },
      update: { _ in }, display: { _ in })
  }

  private func snapshot(_ id: String) -> Data {
    Data(#"{"type":"snapshot","id":"\#(id)","cols":80,"rows":24}"#.utf8)
  }

  private var granted: Data { Data(#"{"type":"control","control":true}"#.utf8) }
  private var watching: Data { Data(#"{"type":"control","control":false}"#.utf8) }

  func testResumeCannotWriteOrReflowUntilTheHostTransfersControl() async throws {
    let client = makeTerminalSession(resume: id)
    defer { client.close() }
    client.start()
    try client.receive(Data(#"{"type":"list","ids":["\#(UUID())","\#(id)"]}"#.utf8))
    try client.receive(snapshot(id))
    try client.receive(watching)
    client.send("take", id)
    client.input(Data("too early".utf8))
    client.resize(columns: 60, rows: 20)
    try client.receive(granted)
    client.resize(columns: 60, rows: 20)
    client.input(Data("echo 你好\r".utf8))
    await client.flush()
    try client.receive(watching)
    client.input(Data("too late".utf8))
    client.resize(columns: 40, rows: 12)
    await client.flush()

    let requests = await peer.requests
    XCTAssertEqual(requests.map(\.type), ["list", "attach", "take", "resize", "input"])
    XCTAssertEqual(requests.compactMap(\.id), Array(repeating: id, count: 4))
    XCTAssertEqual(requests.compactMap(\.cols), [60])
    XCTAssertEqual(requests.compactMap(\.rows), [20])
    XCTAssertEqual(requests.compactMap(\.data), ["echo 你好\r"])
  }

  func testSwitchAndHostRefreshCannotReplayPendingKeysIntoAnotherShell() async throws {
    let other = UUID().uuidString
    let client = makeTerminalSession()
    defer { client.close() }
    client.start()
    try client.receive(Data(#"{"type":"list","ids":["\#(id)","\#(other)"]}"#.utf8))
    client.send("attach", id)
    try client.receive(snapshot(id))
    try client.receive(granted)
    client.input(Data("unsent".utf8))
    client.send("attach", other)
    // An automatic refresh of the previous shell can race the user's selection.
    try client.receive(snapshot(id))
    try client.receive(granted)
    client.input(Data("stale".utf8))
    try client.receive(snapshot(other))
    try client.receive(granted)
    client.input(Data("selected".utf8))
    await client.flush()
    let requests = await peer.requests
    XCTAssertEqual(requests.map(\.type), ["list", "attach", "attach", "input"])
    XCTAssertEqual(requests.last?.id, other)
    XCTAssertEqual(requests.last?.data, "selected")
  }

  func testTerminalControlAndEditingKeysReachTheHostInOrder() async throws {
    let client = makeTerminalSession()
    defer { client.close() }
    try client.receive(Data(#"{"type":"list","ids":["\#(id)"]}"#.utf8))
    try client.receive(snapshot(id))
    try client.receive(granted)

    // Ghostty encodes Ctrl-C, a plain c, Left, Backspace and Return.
    let keys = ["\u{03}", "c", "\u{1B}[D", "\u{7F}", "\r"]
    for key in keys { client.input(Data(key.utf8)) }
    await client.flush()
    let requests = await peer.requests
    XCTAssertEqual(requests.map(\.type), ["attach", "input", "input", "input", "input", "input"])
    XCTAssertEqual(requests.compactMap(\.id), Array(repeating: id, count: 6))
    XCTAssertEqual(requests.compactMap(\.data).joined(), "\u{03}c\u{1B}[D\u{7F}\r")
  }

  func testFreshTerminalPreservesUnicodeAndControlKeysAcrossBoundedFrames() async throws {
    let client = makeTerminalSession()
    defer { client.close() }
    client.start()
    try client.receive(Data(#"{"type":"list","ids":[]}"#.utf8))
    try client.receive(snapshot(id))
    try client.receive(granted)
    let text = String(repeating: "你好☕️\u{03}\u{1B}[A", count: 8192)
    client.input(Data(text.utf8))
    await client.flush()
    let requests = await peer.requests
    XCTAssertEqual(requests.prefix(2).map(\.type), ["list", "create"])
    XCTAssertEqual(requests.compactMap(\.data).joined(), text)
  }

  func testReplayRequiresTheHostGridEvenWhenTheSurfaceHasAlreadyReportedItsLocalSize()
    async throws
  {
    let host = ComputerTerminalGrid.Size(columns: 60, rows: 24)
    let closed = ComputerTerminalGrid()
    closed.confirm(.init(columns: 26, rows: 8))
    closed.finish()
    do {
      try await closed.wait(for: host)
      XCTFail("A local resize cannot release a remote snapshot")
    } catch is CancellationError {}

    let grid = ComputerTerminalGrid()
    defer { grid.finish() }
    let report = Task { grid.confirm(host) }
    try await grid.wait(for: host)
    await report.value
    try await grid.wait(for: host)
    XCTAssertEqual(grid.applied, host)
  }

  func testFullScreenExitReplacesOnlyTheSnapshotAndPreservesLiveBytes() throws {
    var rendered = Data()
    let client = ComputerTerminalSession(
      resume: id, write: { [peer] in try await peer.receive($0) }, update: { _ in },
      display: { event in
        switch event {
        case .snapshot(_, let data): rendered = data
        case .output(let data): rendered.append(data)
        case .clear: rendered = Data()
        default: break
        }
      })
    defer { client.close() }
    func output(_ data: Data) throws {
      let encoded = data.base64EncodedString()
      try client.receive(Data(#"{"type":"output","data":"\#(encoded)"}"#.utf8))
    }
    try client.receive(snapshot(id))
    try output(Data("editor".utf8))
    try client.receive(watching)
    XCTAssertEqual(rendered, Data("editor".utf8))
    try client.receive(snapshot(id))
    try output(Data("shell ".utf8))
    try output(Data([0xe4]))
    try client.receive(granted)
    try output(Data([0xb8, 0xad]))
    XCTAssertEqual(rendered, Data("shell 中".utf8))
    try client.receive(Data(#"{"type":"detached"}"#.utf8))
    XCTAssertTrue(rendered.isEmpty)
  }

  func testMalformedGridAndCorruptOutputAreRejected() throws {
    let client = makeTerminalSession()
    defer { client.close() }
    let bad = #"{"type":"snapshot","id":"\#(id)","cols":401,"rows":24}"#
    XCTAssertThrowsError(try client.receive(Data(bad.utf8)))
    try client.receive(snapshot(id))
    XCTAssertThrowsError(try client.receive(Data(#"{"type":"output","data":"*"}"#.utf8)))
  }
}
