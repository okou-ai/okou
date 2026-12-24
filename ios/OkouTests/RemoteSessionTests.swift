import AVFoundation
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RemoteSessionTests: XCTestCase {
  private let work = UUID().uuidString
  private let logs = UUID().uuidString

  @MainActor private final class Console {
    nonisolated let output = Mutex<[Data]>([])
    var frame = ComputerFrame()
    var screen = Data()
    lazy var session = ComputerTerminalSession(
      resume: resume, write: { [weak self] data in self?.output.withLock { $0.append(data) } },
      update: { [weak self] in self?.frame = $0 },
      display: { [weak self] event in
        switch event {
        case .snapshot(_, let text): self?.screen = text
        case .output(let text): self?.screen.append(text)
        case .clear: self?.screen = Data()
        default: break
        }
      })
    let resume: String
    init(_ resume: String) { self.resume = resume }
    func receive(_ payload: String) throws { try session.receive(Data(payload.utf8)) }
    func connect(_ other: String, control: Bool = true) throws {
      try receive(#"{"type":"list","ids":["\#(other)","\#(resume)"]}"#)
      try receive(#"{"type":"snapshot","id":"\#(resume)","cols":100,"rows":30}"#)
      try receive(#"{"type":"control","control":\#(control)}"#)
    }
    func packets() async throws -> [MessageJSON] {
      await session.flush()
      return try output.withLock { frames in
        try frames.map { data in
          let length = data.prefix(4).reduce(0) { $0 * 256 + Int($1) }
          XCTAssertEqual(data.count, 4 + length)
          return try JSONDecoder().decode(MessageJSON.self, from: data.dropFirst(4))
        }
      }
    }
  }

  func testOpeningTheTerminalResumesTheChosenShellRegardlessOfListOrder() async throws {
    let console = Console(work)
    try console.connect(logs)
    let commands = try await console.packets()
    XCTAssertEqual(commands, [.object(["type": .string("attach"), "id": .string(work)])])
    XCTAssertEqual(console.frame.current, work)
    XCTAssertTrue(console.frame.canType)
  }

  func testObserverCannotPasteOrResizeUntilTheHostHandsOverControl() async throws {
    let console = Console(work)
    try console.connect(logs, control: false)
    console.session.input(Data("private".utf8))
    console.session.resize(columns: 120, rows: 70)
    try console.receive(#"{"type":"control","control":true}"#)
    console.session.input(Data("pwd".utf8))
    let commands = try await console.packets()
    XCTAssertEqual(commands.compactMap { $0["type"]?.string }, ["attach", "input"])
    XCTAssertEqual(commands.last?["data"], .string("pwd"))
  }

  func testLosingControlDropsPendingKeystrokesBeforeAQuickRegrant() async throws {
    let console = Console(work)
    try console.connect(logs)
    console.session.input(Data("sensitive".utf8))
    try console.receive(#"{"type":"control","control":false}"#)
    try console.receive(#"{"type":"control","control":true}"#)
    let commands = try await console.packets()
    XCTAssertEqual(commands.map { $0["type"] }, [.string("attach")])
    XCTAssertTrue(console.frame.canType)
  }

  func testSwitchingShellIgnoresTheOldSnapshotAndReplaysOnlyTheNewScreen() throws {
    let console = Console(work)
    try console.connect(logs)
    console.session.send("attach", logs)
    try console.receive(#"{"type":"snapshot","id":"\#(work)","cols":90,"rows":40}"#)
    try console.receive(#"{"type":"output","data":"b2xk"}"#)
    try console.receive(#"{"type":"snapshot","id":"\#(logs)","cols":80,"rows":25}"#)
    try console.receive(#"{"type":"output","data":"bmV3"}"#)
    XCTAssertFalse(console.frame.canType)
    XCTAssertTrue(console.screen.isEmpty)
    try console.receive(#"{"type":"control","control":false}"#)
    XCTAssertEqual(console.frame.current, logs)
    XCTAssertEqual(console.screen, Data("new".utf8))
  }

  func testLongPasteRetainsUnicodeAcrossPacketBoundaries() async throws {
    let console = Console(work)
    try console.connect(logs)
    let text = String(repeating: "x", count: 8191) + "你好🌏\r"
    console.session.input(Data(text.utf8))
    let packets = try await console.packets()
    let inputs = packets.filter { $0["type"] == .string("input") }
    XCTAssertEqual(inputs.count, 2)
    XCTAssertEqual(inputs.compactMap { $0["data"]?.string }.joined(), text)
    XCTAssertTrue(inputs.allSatisfy { $0["id"] == .string(work) })
  }

  func testAnEndedSessionCannotLeaveTheLastCommandOnScreen() throws {
    let console = Console(work)
    try console.connect(logs)
    try console.receive(#"{"type":"output","data":"c2VjcmV0"}"#)
    XCTAssertEqual(console.screen, Data("secret".utf8))
    console.session.close()
    try console.receive(#"{"type":"output","data":"c2VjcmV0"}"#)
    XCTAssertTrue(console.screen.isEmpty)
  }

  func testAConnectionOfferForAnotherComputerIsRejectedBeforeDialing() throws {
    let payload = """
      {"service":"control","ticket":"one-session","target":{"nodeId":"\(work)",
      "endpointId":"work","relayUrls":["https://relay.example.org"],"directAddrs":[]}}
      """
    let host = try XCTUnwrap(UUID(uuidString: logs))
    XCTAssertThrowsError(try ComputerOffer.parse(Data(payload.utf8), host: host)) { error in
      guard case ComputerConnectionFailure.denied = error else { return XCTFail("\(error)") }
    }
  }

  private func remote(_ peer: DesktopPeer, viewer: Bool = false) -> ComputerDesktopInput {
    let input = ComputerDesktopInput(
      format: DesktopFormat(width: 1024, height: 768, codec: 1, pixelScroll: true),
      watching: viewer, write: peer.channel.write,
      disconnected: { XCTFail("Unexpected disconnection") })
    addTeardownBlock { @MainActor in input.close() }
    return input
  }

  func testViewOnlyModeCanAcknowledgeFramesWithoutSendingInput() async {
    let peer = DesktopPeer()
    let viewer = remote(peer, viewer: true)
    viewer.text("secret")
    viewer.click(secondary: false)
    viewer.scroll(CGSize(width: 0, height: 10))
    viewer.acknowledge()
    await viewer.flush()
    let bytes = await peer.received
    XCTAssertEqual(bytes, Data([0]))
  }

  func testLosingControlEndsTheShiftDragWithoutOpeningWindowsOnTheHost() async {
    let peer = DesktopPeer()
    let desktop = remote(peer)
    desktop.windowAction(.showDesktop)
    XCTAssertTrue(desktop.present(control: true))
    desktop.tap(.shift)
    desktop.beginDrag(at: CGPoint(x: 0.25, y: 0.5))
    XCTAssertTrue(desktop.dragging)
    XCTAssertEqual(desktop.feedbackModifiers, [.shift: .once])
    desktop.windowAction(.allWindows)
    await desktop.flush()
    desktop.control(false)
    XCTAssertFalse(desktop.dragging)
    XCTAssertTrue(desktop.feedbackModifiers.isEmpty)
    desktop.windowAction(.showDesktop)
    desktop.control(true)
    await desktop.flush()
    let bytes = await peer.received
    let positioned = Data([3, 0, 1, 0, 1, 128])
    let shiftDown = Data([2, 1, 0, 0, 0xff, 0xe1])
    let drag = Data([3, 1, 1, 0, 1, 128, 3, 0, 1, 0, 1, 128])
    let shiftUp = Data([2, 0, 0, 0, 0xff, 0xe1])
    XCTAssertEqual(bytes, positioned + shiftDown + drag + shiftUp)
  }

  func testDraggingBeyondThePictureStopsAtTheLastHostPixel() async {
    let peer = DesktopPeer()
    let desktop = remote(peer)
    desktop.move(to: CGPoint(x: 1.3, y: 2))
    await desktop.flush()
    let bytes = await peer.received
    XCTAssertEqual(bytes, Data([3, 0, 3, 255, 2, 255]))
  }

  func testSwitchingWindowsReleasesOptionBeforeTheNextChineseCommit() async {
    let peer = DesktopPeer()
    let desktop = remote(peer)
    XCTAssertTrue(desktop.present(control: true))
    desktop.lock(.option)
    desktop.key("ArrowLeft")
    await desktop.flush()
    desktop.windowAction(.showDesktop)
    XCTAssertTrue(desktop.feedbackModifiers.isEmpty)
    desktop.windowAction(.allWindows)
    desktop.text("中")
    await desktop.flush()
    let bytes = await peer.received
    // Each host key event carries its direction and a big-endian keysym.
    let expected: [(UInt8, UInt32)] = [
      (1, 0xffe9), (1, 0xff51), (0, 0xff51), (0, 0xffe9),
      (1, 0xfe11), (1, 0xffc8), (0, 0xffc8), (0, 0xfe11),
      (1, 0xffe3), (1, 0xff52), (0, 0xff52), (0, 0xffe3),
      (1, 0x0100_4e2d), (0, 0x0100_4e2d)
    ]
    var packets = Data()
    for (direction, symbol) in expected {
      packets.append(contentsOf: [2, direction])
      withUnsafeBytes(of: symbol.bigEndian) { packets.append(contentsOf: $0) }
    }
    XCTAssertEqual(bytes, packets)
  }

  func testASecondZoomKeepsTheSameTargetUnderTheFingers() throws {
    let rect = CGRect(x: 0, y: 60, width: 320, height: 180)
    let picture = DesktopGeometry(fitted: rect, scale: 2, anchor: CGPoint(x: 0.5, y: 0.5))
    let touch = CGPoint(x: 96, y: 105)
    let target = try XCTUnwrap(picture.point(touch))
    let enlarged = picture.placing(target, at: touch, magnification: 1.5)
    let mapped = enlarged.location(of: target)
    XCTAssertEqual(mapped.x, touch.x, accuracy: 0.001)
    XCTAssertEqual(mapped.y, touch.y, accuracy: 0.001)
    XCTAssertEqual(enlarged.scale, 3)
  }

  func testLetterboxTapsAreIgnoredButADragCanFinishOnTheEdge() {
    let picture = DesktopGeometry(
      fitted: CGRect(x: 20, y: 60, width: 320, height: 180), scale: 1, anchor: .zero)
    let touch = CGPoint(x: 180, y: 10)
    XCTAssertNil(picture.point(touch))
    XCTAssertEqual(picture.point(touch, clamp: true), CGPoint(x: 0.5, y: 0))
  }

  func testDecoderFailureNeverAcknowledgesAnUndisplayedPicture() async throws {
    let peer = DesktopPeer(Data([1, 0, 0, 0, 1, 0]))
    do {
      try await peer.channel.receivePicture(
        first: true, display: { _, _ in throw ComputerVideoDecoder.Failure.invalidFrame },
        acknowledge: { await peer.receive(Data([0])) })
      XCTFail("Corrupt picture was shown")
    } catch ComputerVideoDecoder.Failure.invalidFrame {}
    let bytes = await peer.received
    XCTAssertTrue(bytes.isEmpty)
  }

  // Two 128 by 96 teal frames per codec, encoded without B frames.
  private let avc =
    "AAAAAWdCwAraCDbARAAAAwAEAAADAMA8SJqAAAAAAWjOD8gAAAABZYiEOhGKAAIRccAAQDI4AAg0ycnJycnJ"
    + "yddddddddddddddddddddddddddddddddddddddddeA="
  private let hevc =
    "AAAAAUABDAH//wFgAAADAJAAAAMAAAMAHroCQAAAAAFCAQEBYAAAAwCQAAADAAADAB6gECBhZbpKTC8BaAgA"
    + "AAMACAAAAwDAQAAAAAFEAcBzwIkAAAABKAGsdiLL/9qHdAWfbYQqYzpiNh8IVbA="
  func testFirstAVCPictureIsPresentableBeforeTheHostReceivesItsAcknowledgment() async throws {
    let decoder = ComputerVideoDecoder()
    let unit = try XCTUnwrap(Data(base64Encoded: avc))
    let peer = DesktopPeer(Data([1, 0, 0, 0, UInt8(unit.count)]) + unit)
    try await peer.channel.receivePicture(
      first: true,
      display: { bytes, key in
        let picture = try await decoder.decode(bytes, codec: 1, key: key)
        let sample = try picture.sample()
        XCTAssertTrue(sample.isValid)
        XCTAssertEqual(sample.sampleAttachments[0][.displayImmediately] as? Bool, true)
        XCTAssertEqual(CVPixelBufferGetWidth(picture.image), 128)
        await peer.receive(Data([1]))
      }, acknowledge: { await peer.receive(Data([0])) })
    let events = await peer.received
    XCTAssertEqual(events, Data([1, 0]))
  }

  func testHEVCStreamUsesThePreviousFrameForDesktopUpdates() async throws {
    let decoder = ComputerVideoDecoder()
    let first = try XCTUnwrap(Data(base64Encoded: hevc))
    _ = try await decoder.decode(first, codec: 2, key: true)
    let next = try XCTUnwrap(Data(base64Encoded: "AAAAAQIB0Al4g7CYPSA="))
    let picture = try await decoder.decode(next, codec: 2, key: false)
    XCTAssertEqual(CVPixelBufferGetHeight(picture.image), 96)
    XCTAssertTrue(try picture.sample().isValid)
  }

  func testReconnectingDiscardsTheOldVideoReference() async throws {
    let fresh = ComputerVideoDecoder()
    let update = try XCTUnwrap(Data(base64Encoded: "AAAAAUGaIDKBjA=="))
    do {
      _ = try await fresh.decode(update, codec: 1, key: false)
      XCTFail("Reused stale picture")
    } catch ComputerVideoDecoder.Failure.invalidFrame {}
  }
}
