import AppKit
import Darwin
import Foundation
import Observation
import XCTest

@testable import OkouCore

private actor Wire {
  private var bytes: Data
  private(set) var output: [Data] = []

  init(_ bytes: Data = Data()) { self.bytes = bytes }

  func read(_ length: Int) throws -> Data {
    guard length <= bytes.count else { throw ComputerFailure.disconnected }
    defer { bytes.removeFirst(length) }
    return Data(bytes.prefix(length))
  }

  func write(_ data: Data) { output.append(data) }

  func terminalCommands() throws -> [JSONValue] {
    try output.map { try JSONDecoder().decode(JSONValue.self, from: $0.dropFirst(4)) }
  }

  nonisolated var channel: ComputerChannel {
    ComputerChannel(
      read: { try await self.read($0) }, write: { await self.write($0) },
      readChunk: { try await self.read(1) })
  }
}

@MainActor
final class ComputerViewerTests: XCTestCase {
  private let host = "50000000-0000-0000-0000-000000000001"
  private let session = "40000000-0000-0000-0000-000000000002"
  private let format = DesktopFormat(
    width: 1280, height: 720, codec: 1, pixelScroll: true, localCursor: false)

  private func device(shared: Bool = false, v3: Bool = true)
    -> RemoteDeviceDirectory.DevicesElement
  {
    .init(
      id: "computer", displayName: "Studio", accessAllowed: false, accessExpiresAt: nil,
      connections: [
        .init(
          supportsTerminal: true, supportsRemoteDesktop: true, id: host,
          kind: shared ? .standalone : .desktop, displayName: "Studio", lastSeenAt: nil)
      ], sharedWithMe: shared, supportsTunnelV3: v3, serviceSessions: true)
  }

  func testDirectoryRequiresLivePresenceOnlyForOwnedComputers() async throws {
    let local = try XCTUnwrap(RemoteComputer(device(), localHost: host))
    let owned = try XCTUnwrap(RemoteComputer(device(), localHost: nil))
    let shared = try XCTUnwrap(RemoteComputer(device(shared: true), localHost: nil))
    let old = try XCTUnwrap(RemoteComputer(device(v3: false), localHost: nil))
    XCTAssertFalse(local.reachable(nil))
    XCTAssertFalse(local.supportsDesktop)
    XCTAssertTrue(owned.supportsDesktop)
    XCTAssertFalse(owned.reachable(nil))
    XCTAssertFalse(
      owned.reachable(.init(id: "another", osVersion: "14", status: .online, lastSeenAt: "")))
    XCTAssertTrue(
      owned.reachable(.init(id: host, osVersion: "14", status: .online, lastSeenAt: "")))
    XCTAssertTrue(shared.reachable(nil))
    XCTAssertTrue(shared.supportsDesktop)
    XCTAssertFalse(old.supportsDesktop)
    XCTAssertFalse(old.supportsTerminal)
    let url = try XCTUnwrap(URL(string: "https://example.test"))
    for computer in [local, owned, shared] {
      XCTAssertEqual(
        computer.terminalURL(platform: url)?.absoluteString,
        "https://example.test/computers?scope=remote-control&terminal=\(host)&sidebar=1")
    }
    XCTAssertNil(old.terminalURL(platform: url))
  }

  func testMuxReadsAcrossRecordsAndStopsAtFin() async throws {
    let pipe = Pipe()
    try pipe.fileHandleForWriting.write(
      contentsOf: Data([
        0, 0, 0, 1, 0, 0, 0, 2, 65, 66, 0, 0, 0, 3, 67, 68, 69, 0, 0, 0, 0,
      ]))
    try pipe.fileHandleForWriting.close()
    let channel = try await ComputerChannel.muxStream(pipe.fileHandleForReading)
    let header = try await channel.read(3)
    let body = try await channel.read(2)
    XCTAssertEqual(header, Data("ABC".utf8))
    XCTAssertEqual(body, Data("DE".utf8))
    do {
      _ = try await channel.read(1)
      XCTFail("FIN must end the session")
    } catch ComputerFailure.disconnected {}
  }

  func testCancelledMuxReadShutsDownTheStreamBeforeTheHelperExits() async throws {
    var pair: [Int32] = [-1, -1]
    guard socketpair(AF_UNIX, SOCK_STREAM, 0, &pair) == 0 else {
      return XCTFail("Could not create a test socket pair")
    }
    let local = FileHandle(fileDescriptor: pair[0], closeOnDealloc: true)
    let remote = FileHandle(fileDescriptor: pair[1], closeOnDealloc: true)
    try remote.write(contentsOf: Data([0, 0, 0, 1]))
    let channel = try await ComputerChannel.muxStream(local)
    let pending = Task { try await channel.read(1) }
    pending.cancel()
    do {
      _ = try await pending.value
      XCTFail("A cancelled stream must stop reading")
    } catch is CancellationError {}
    // The remote end observes EOF while the viewer still retains its handle.
    var byte: UInt8 = 0
    let count = recv(remote.fileDescriptor, &byte, 1, Int32(MSG_DONTWAIT))
    XCTAssertEqual(count, 0)
    XCTAssertGreaterThanOrEqual(local.fileDescriptor, 0)
  }

  func testMismatchedWelcomeCannotRequestAStreamGrant() async throws {
    let welcome: JSONValue = .object([
      "type": .string("welcome"), "nodeId": .string(host), "endpointId": .string("wrong"),
      "kind": .string("desktop"), "services": .array([.string("svc:control")]),
      "version": .number(3), "streamGrants": .bool(true), "sessionId": .string(session),
    ])
    let wire = try Wire(ComputerChannel.packet(welcome))
    let offer = ComputerOffer(
      service: .control, ticket: "connect-only",
      target: .init(
        nodeId: host, endpointId: "expected", relayUrls: [], directAddrs: ["127.0.0.1:1"]))
    do {
      _ = try await wire.channel.hello(offer, version: "1")
      XCTFail("Unexpected endpoint")
    } catch ComputerFailure.denied {}
  }

  func testDesktopUsesSingleUseGrantAndAcknowledgesDecodedPicturesInOrder() async throws {
    var data = try ComputerChannel.packet(["type": "opened"])
    data.append(Data("OKS2".utf8))
    data.append(contentsOf: [5, 0, 2, 208, 1, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 42])
    let wire = Wire(data)
    let channel = wire.channel
    try await channel.open(.init(id: session, ticket: "desktop-only"), displaySwitch: true)
    let format = try await channel.negotiate(pixelScroll: true)
    XCTAssertEqual(format.width, 1280)
    XCTAssertEqual(format.height, 720)
    XCTAssertFalse(format.localCursor)
    try await channel.receivePicture(
      first: true, displaySwitch: true,
      cursor: { _ in XCTFail("Unexpected shape") },
      display: { bytes, key in
        XCTAssertTrue(key)
        await wire.write(bytes)
      }, acknowledge: { await wire.write(Data([0])) })
    let result = await wire.output
    let open = try JSONDecoder().decode(JSONValue.self, from: XCTUnwrap(result.first).dropFirst(4))
    XCTAssertEqual(open["operation"].string, "desktop")
    XCTAssertEqual(open["authorization"]["ticket"].string, "desktop-only")
    XCTAssertEqual(
      Array(result.dropFirst()),
      [
        Data([0x2b]), Data([0, 0, 0, 0]), Data([0]), Data([42]), Data([0]),
      ])
  }

  func testInvalidFirstFrameIsNeverPresentedOrAcknowledged() async throws {
    for bytes: [UInt8] in [[2, 0, 0, 0, 1, 42], [1, 1, 0, 0, 1], [4, 0, 0, 0, 16]] {
      do {
        try await Wire(Data(bytes)).channel.receivePicture(
          first: true, displaySwitch: false, cursor: { _ in XCTFail("Unexpected shape") },
          display: { _, _ in XCTFail("Unexpected picture") },
          acknowledge: { XCTFail("Unexpected acknowledgement") })
        XCTFail("Expected a valid key frame")
      } catch ComputerFailure.invalidVideo {}
    }
  }

  private func viewer(_ wire: Wire, control: Bool = true, format: DesktopFormat? = nil)
    -> ComputerInput
  {
    ComputerInput(format: format ?? self.format, control: control, write: wire.channel.write) {
      XCTFail("Unexpected disconnect")
    }
  }

  private func cursorShape(width: Int = 12) throws -> Data {
    let image = try XCTUnwrap(
      NSBitmapImageRep(
        bitmapDataPlanes: nil, pixelsWide: width, pixelsHigh: 16, bitsPerSample: 8,
        samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB,
        bytesPerRow: 0, bitsPerPixel: 0))
    image.setColor(.black, atX: 3, y: 5)
    return Data([3, 5]) + (try XCTUnwrap(image.representation(using: .png, properties: [:])))
  }

  func testLocalCursorAndClicksDoNotWaitForTheNextPicture() async throws {
    _ = NSApplication.shared
    let wire = Wire(Data([5, 0, 2, 208, 1, 1]))
    let format = try await wire.channel.negotiate(pixelScroll: true)
    let input = viewer(wire, format: format)
    input.present()
    let changed = XCTestExpectation(description: "AppKit receives the shape before video resumes")
    var cursor: NSCursor?
    input.trackCursor {
      cursor = $0
      if cursor != nil { changed.fulfill() }
    }

    // Withhold the next frame on a real mux stream until the click has gone out.
    let pipe = Pipe()
    let writer = pipe.fileHandleForWriting
    func length(_ n: Int) -> Data { withUnsafeBytes(of: UInt32(n).bigEndian) { Data($0) } }
    let shape = try cursorShape()
    let packet = Data([3]) + length(shape.count) + shape
    try writer.write(contentsOf: length(1) + length(packet.count) + packet)
    let channel = try await ComputerChannel.muxStream(pipe.fileHandleForReading)
    let picture = Task {
      try await channel.receivePicture(
        first: false, displaySwitch: false, cursor: { await input.receiveCursor($0) },
        display: { data, key in
          XCTAssertFalse(key)
          XCTAssertEqual(data, Data([42]))
        }, acknowledge: { await input.acknowledge() })
    }
    let result = await XCTWaiter.fulfillment(of: [changed], timeout: 3)
    XCTAssertEqual(result, .completed)
    XCTAssertEqual(cursor?.image.size, NSSize(width: 12, height: 16))
    XCTAssertEqual(cursor?.hotSpot, NSPoint(x: 3, y: 5))
    let layout = DesktopViewport().layout(
      in: CGSize(width: 640, height: 480), pixels: CGSize(width: 1280, height: 720), backing: 2)
    let (x, y) = try XCTUnwrap(layout.hostPoint(CGPoint(x: 100, y: 320), dragging: false))
    input.pointer(x: x, y: y, buttons: 1, move: false)
    input.pointer(x: x, y: y, buttons: 0, move: false)
    await input.flush()
    let before = await wire.output
    XCTAssertEqual(
      before,
      [
        Data([0, 0, 0, 0]), Data([1, 1]), Data([3, 1, 0, 200, 0, 200]),
        Data([3, 0, 0, 200, 0, 200]),
      ])
    try writer.write(contentsOf: length(6) + Data([2, 0, 0, 0, 1, 42]))
    try writer.close()
    _ = try await picture.value
    await input.flush()
    let after = await wire.output
    XCTAssertEqual(after, before + [Data([0])])
  }

  func testCursorFollowsFocusAndControlAndRejectsInvalidShapes() async throws {
    _ = NSApplication.shared
    let wire = Wire(Data([5, 0, 2, 208, 1, 1]))
    let format = try await wire.channel.negotiate(pixelScroll: true)
    let input = viewer(wire, control: false, format: format)
    let shape = try cursorShape()
    var cursor: NSCursor?
    let show: (NSCursor?) -> Void = { cursor = $0 }
    input.present()
    input.trackCursor(show)
    input.receiveCursor(shape)
    XCTAssertNil(cursor)
    input.control(true)
    input.trackCursor(show)
    input.trackCursor(show)
    let reset = [
      Data([0]), Data([3, 5, 0]), try cursorShape(width: 129), try cursorShape(width: 3),
    ]
    for invalid in reset {
      input.receiveCursor(shape)
      XCTAssertEqual(cursor?.hotSpot, NSPoint(x: 3, y: 5))
      input.receiveCursor(invalid)
      XCTAssertEqual(cursor, .arrow)
    }
    input.trackCursor(nil)
    input.receiveCursor(shape)
    XCTAssertNil(cursor)
    input.trackCursor(show)
    input.receiveCursor(shape)
    input.control(false)
    input.receiveCursor(shape)
    XCTAssertNil(cursor)
    let embedded = viewer(wire)
    embedded.present()
    embedded.trackCursor(show)
    embedded.receiveCursor(shape)
    XCTAssertNil(cursor)
    await input.flush()
    await embedded.flush()
    let sent = await wire.output
    XCTAssertEqual(
      sent, [Data([0, 0, 0, 0]), Data([1, 1]), Data([1, 0]), Data([1, 1]), Data([1, 0])])
  }

  func testPhysicalKeysRoundTripWithinTheScreenProtocolLimit() {
    for (code, symbol) in ScreenKeyMap.symbols {
      XCTAssertEqual(ScreenKeyMap.codes[Int(symbol)], code)
    }
    // okou-node closes the input stream on larger keysyms, including XF86 keys.
    for symbol in ScreenKeyMap.codes.keys {
      XCTAssertLessThanOrEqual(symbol, 0x0110_ffff)
    }
  }

  private func escape(
    _ type: NSEvent.EventType, at time: TimeInterval, repeating: Bool = false,
    flags: NSEvent.ModifierFlags = []
  ) throws -> NSEvent {
    try XCTUnwrap(
      NSEvent.keyEvent(
        with: type, location: .zero, modifierFlags: flags, timestamp: time, windowNumber: 0,
        context: nil, characters: "\u{1b}", charactersIgnoringModifiers: "\u{1b}",
        isARepeat: repeating, keyCode: 53))
  }

  func testTappingEscapeSendsOnePressPerTapAndLeavesControlActive() async throws {
    let wire = Wire()
    let input = viewer(wire)
    input.present()
    let down = try escape(.keyDown, at: 1)
    XCTAssertFalse(input.shortcut(down, target: .local))
    XCTAssertTrue(input.shortcut(down, target: .remote))
    XCTAssertTrue(input.shortcut(try escape(.keyDown, at: 1.5, repeating: true), target: .remote))
    await input.flush()
    let beforeRelease = await wire.output
    XCTAssertTrue(beforeRelease.isEmpty)
    XCTAssertTrue(input.shortcut(try escape(.keyUp, at: 1.599), target: .remote))
    XCTAssertTrue(input.shortcut(try escape(.keyDown, at: 1.65), target: .remote))
    XCTAssertTrue(input.shortcut(try escape(.keyUp, at: 1.7), target: .remote))
    await input.flush()
    let result = await wire.output
    let tap = [Data([2, 1, 0, 0, 255, 27]), Data([2, 0, 0, 0, 255, 27])]
    XCTAssertEqual(result, tap + tap)
    XCTAssertTrue(input.controlling)
  }

  func testNewShortcutCancelsPendingEscapeWithoutStoppingControl() async throws {
    let wire = Wire()
    let input = viewer(wire)
    input.present()
    XCTAssertTrue(input.shortcut(try escape(.keyDown, at: 1), target: .remote))
    for type in [NSEvent.EventType.keyDown, .keyUp] {
      let commandW = try XCTUnwrap(
        NSEvent.keyEvent(
          with: type, location: .zero, modifierFlags: .command, timestamp: 1.2, windowNumber: 0,
          context: nil, characters: "w", charactersIgnoringModifiers: "w", isARepeat: false,
          keyCode: 13))
      XCTAssertTrue(input.shortcut(commandW, target: .remote))
    }
    input.updateModifiers([], releaseOnly: true)
    XCTAssertFalse(input.shortcut(try escape(.keyUp, at: 2), target: .remote))
    XCTAssertTrue(input.controlling)
    await input.flush()
    let packets = await wire.output
    XCTAssertEqual(
      packets,
      [
        Data([2, 1, 0, 0, 255, 235]), Data([2, 1, 0, 0, 0, 119]),
        Data([2, 0, 0, 0, 0, 119]), Data([2, 0, 0, 0, 255, 235]),
      ])
  }

  func testHoldingEscapeStopsControlBeforeKeyUpWithoutSendingEscape() async throws {
    let wire = Wire()
    let input = viewer(wire)
    input.present()
    let stopped = XCTestExpectation(description: "Desktop switches to view only")
    withObservationTracking {
      _ = input.controlling
    } onChange: {
      stopped.fulfill()
    }
    XCTAssertTrue(input.shortcut(try escape(.keyDown, at: 1), target: .remote))
    let result = await XCTWaiter.fulfillment(of: [stopped], timeout: 3)
    XCTAssertEqual(result, .completed)
    XCTAssertFalse(input.controlling)
    XCTAssertTrue(input.hasVideo)
    XCTAssertFalse(input.shortcut(try escape(.keyUp, at: 2), target: .remote))
    await input.flush()
    let packets = await wire.output
    XCTAssertTrue(packets.isEmpty)
  }

  func testEscapeThresholdAndFocusLossDoNotLeakIntoNextInteraction() async throws {
    let wire = Wire()
    let input = viewer(wire)
    input.present()
    XCTAssertTrue(input.shortcut(try escape(.keyDown, at: 1), target: .remote))
    input.release()
    XCTAssertFalse(input.shortcut(try escape(.keyUp, at: 1.2), target: .remote))
    XCTAssertTrue(input.controlling)
    XCTAssertTrue(input.shortcut(try escape(.keyDown, at: 2), target: .remote))
    XCTAssertTrue(input.shortcut(try escape(.keyUp, at: 2.6), target: .remote))
    XCTAssertFalse(input.controlling)
    input.control(true)
    XCTAssertTrue(input.shortcut(try escape(.keyDown, at: 3, flags: .control), target: .remote))
    XCTAssertTrue(input.shortcut(try escape(.keyUp, at: 4), target: .remote))
    input.updateModifiers([], releaseOnly: true)
    await input.flush()
    let packets = await wire.output
    XCTAssertEqual(
      packets,
      [
        Data([2, 1, 0, 0, 255, 227]), Data([2, 1, 0, 0, 255, 27]),
        Data([2, 0, 0, 0, 255, 27]), Data([2, 0, 0, 0, 255, 227]),
      ])
    XCTAssertTrue(input.controlling)
  }

  func testViewOnlyBlocksInputAndSuspendingReleasesHeldShortcut() async throws {
    let wire = Wire()
    let input = viewer(wire, control: false)
    input.present()
    input.key(65, down: true)
    input.pointer(x: 10, y: 20, buttons: 1, move: false)
    input.scroll(x: 10, y: 20, dx: 1, dy: 5)
    input.acknowledge()
    input.control(true)
    let tab = try XCTUnwrap(
      NSEvent.keyEvent(
        with: .keyDown, location: .zero, modifierFlags: .command, timestamp: 1, windowNumber: 0,
        context: nil, characters: "\t", charactersIgnoringModifiers: "\t", isARepeat: false,
        keyCode: 48))
    XCTAssertTrue(input.shortcut(tab, target: .remote))
    await input.flush()
    input.release()
    await input.flush()
    let result = await wire.output
    XCTAssertEqual(
      result,
      [
        Data([0]),
        Data([2, 1, 0, 0, 255, 235]), Data([2, 1, 0, 0, 255, 9]),
        Data([2, 0, 0, 0, 255, 9, 2, 0, 0, 0, 255, 235]),
      ])
  }

  func testFocusLossReleasesDraggingAndHeldKeysAndDropsUnsentGestures() async {
    let wire = Wire()
    let input = viewer(wire)
    input.present()
    input.key(0xffeb, down: true)
    input.pointer(x: 2, y: 3, buttons: 1, move: false)
    input.pointer(x: 3, y: 4, buttons: 1, move: true)
    input.pointer(x: 4, y: 5, buttons: 1, move: true)
    await input.flush()
    input.key(0x20, down: true)
    input.acknowledge()
    input.control(false)
    input.control(true)
    await input.flush()
    let result = await wire.output
    XCTAssertEqual(
      result,
      [
        Data([2, 1, 0, 0, 255, 235]), Data([3, 1, 0, 2, 0, 3]), Data([3, 1, 0, 4, 0, 5]),
        Data([0]), Data([3, 0, 0, 4, 0, 5, 2, 0, 0, 0, 255, 235]),
      ])
  }

  func testMonitorChangeRequiresMatchingEpochAndFirstPictureBeforeInput() async throws {
    func catalog(_ epoch: UInt8, _ selection: UInt8, _ active: UInt8) throws -> ComputerDisplays {
      try ComputerDisplays(
        Data([
          0, 0, 0, epoch, 0, 0, 0, selection, 0, 0, 0, active, 5, 0, 2, 208,
          0, 0, 0, 1, 5, 0, 2, 208, 1, 0, 0, 0, 2, 5, 0, 2, 208, 0,
        ]))
    }
    let wire = Wire()
    let input = viewer(
      wire,
      format: DesktopFormat(
        width: 1280, height: 720, codec: 1, pixelScroll: true, localCursor: true))
    _ = try input.configure(catalog(1, 0, 1))
    input.present()
    input.trackCursor { _ in }
    input.key(0xffeb, down: true)
    await input.flush()
    input.select(2)
    // Losing keyboard focus must not reorder the release past SELECT.
    input.release()
    input.present()
    XCTAssertFalse(input.controlling)
    input.key(0x20, down: true)
    _ = try input.configure(catalog(1, 0, 1))
    XCTAssertTrue(input.selecting)
    _ = try input.configure(catalog(2, 1, 2))
    XCTAssertFalse(input.controlling)
    input.present()
    XCTAssertTrue(input.controlling)
    input.trackCursor { _ in }
    XCTAssertThrowsError(try input.configure(catalog(2, 1, 1)))
    XCTAssertThrowsError(try input.configure(catalog(3, 1, 3)))
    await input.flush()
    let result = await wire.output
    XCTAssertEqual(
      result,
      [
        Data([6, 0, 0, 0, 1]), Data([1, 1]), Data([2, 1, 0, 0, 255, 235]),
        Data([2, 0, 0, 0, 255, 235]), Data([1, 0]), Data([4, 0, 0, 0, 2]),
        Data([6, 0, 0, 0, 2]), Data([1, 1]),
      ])
  }
}
extension ComputerViewerTests {
  func testRetinaZoomKeepsCursorAnchoredAndClampsDragRelease() throws {
    var viewport = DesktopViewport()
    func layout() -> DesktopViewport.Layout {
      viewport.layout(
        in: CGSize(width: 800, height: 600),
        pixels: CGSize(width: 2560, height: 1440), backing: 2)
    }
    let anchor = CGPoint(x: 300, y: 220)
    let pixel = try XCTUnwrap(layout().hostPoint(anchor, dragging: false))
    XCTAssertNil(layout().hostPoint(CGPoint(x: 200, y: 10), dragging: false))
    viewport.set(.actual, in: layout(), anchor: anchor)
    XCTAssertEqual(layout().frame.size, CGSize(width: 1280, height: 720))
    let scaled = try XCTUnwrap(layout().hostPoint(anchor, dragging: false))
    XCTAssertEqual(scaled.0, pixel.0)
    XCTAssertEqual(scaled.1, pixel.1)
    viewport.move(dx: -5000, dy: 5000, in: layout())
    XCTAssertEqual(layout().frame.maxX, 800)
    XCTAssertEqual(layout().frame.minY, 0)
    let release = try XCTUnwrap(layout().hostPoint(CGPoint(x: 900, y: -1), dragging: true))
    XCTAssertEqual(release.0, 2559)
    XCTAssertEqual(release.1, 1439)
    viewport.set(.fit, in: layout())
    XCTAssertFalse(layout().cropped)
    XCTAssertEqual(layout().frame.midX, 400)
  }

  func testQualityBitsAndNegotiatedDisplayCeiling() async throws {
    for (quality, bits) in [(DesktopQuality.quadHD, UInt8(0x33)), (.ultraHD, 0x3b)] {
      let wire = try Wire(ComputerChannel.packet(["type": "opened"]) + Data("OKS2".utf8))
      try await wire.channel.open(
        .init(id: session, ticket: "screen"), displaySwitch: true,
        quality: quality)
      let sent = await wire.output
      XCTAssertEqual(sent.last, Data([bits]))
    }
    let catalog = Data([
      0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 15, 0, 8, 112, 0, 0, 0, 1, 15, 0, 8, 112, 1,
    ])
    XCTAssertThrowsError(try ComputerDisplays(catalog, quality: .quadHD))
    let display = try ComputerDisplays(catalog, quality: .ultraHD)
    XCTAssertEqual(display.width, 3840)
    XCTAssertEqual(display.height, 2160)
  }

  func testHandoffNegotiationOverridesSavedCoverAndStopsOnReplacement() async throws {
    let suite = UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    defaults.set(2, forKey: "viewer.privacyScreen.\(host)")
    for style in [PrivacyScreen.off, .black] {
      let data = try ComputerChannel.packet(["type": "opened"]) + Data("OKS2".utf8)
      let wire = Wire(data + Data([2, style.rawValue, 7, 0, 0, 0, 1, 2]))
      try await wire.channel.open(
        .init(id: session, ticket: "screen"), displaySwitch: true, controller: .mac)
      let inherited = try await wire.channel.claimDesktop { owner in
        XCTAssertEqual(owner, .phone)
        return true
      }
      let input = ComputerInput(
        format: format, control: false, privacyHost: host, inherited: inherited, defaults: defaults,
        write: wire.channel.write, disconnected: { XCTFail("Unexpected disconnect") })
      defer { input.close() }
      input.present()
      XCTAssertTrue(input.controlling)
      XCTAssertEqual(input.privacyScreen, style)
      XCTAssertNil(input.pendingPrivacy)
      do {
        try await wire.channel.receivePicture(
          first: false, displaySwitch: true, cursor: { _ in }, display: { _, _ in },
          acknowledge: { XCTFail("Unexpected ACK") })
        XCTFail("The old viewer must exit")
      } catch ComputerFailure.replaced(let device) {
        XCTAssertEqual(device, "iPhone")
      }
      let sent = await wire.output
      XCTAssertEqual(Array(sent.dropFirst()), [Data([0xab, 1]), Data([1])])
    }
  }

  func testPrivacyNeedsHostConfirmationAndLocalExitPreservesThePreference() async throws {
    let suite = UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let wire = Wire(Data([6, 0, 0, 0, 2, 2, 0, 1, 0, 0, 0, 1, 42]))
    let input = ComputerInput(
      format: format, control: true, privacyHost: host, defaults: defaults,
      write: wire.channel.write, disconnected: { XCTFail("Unexpected disconnect") })
    input.present()
    input.setPrivacyScreen(.cloud)
    XCTAssertEqual(input.privacyScreen, .off)
    XCTAssertEqual(input.pendingPrivacy, .cloud)
    await input.flush()
    try await wire.channel.receivePicture(
      first: true, displaySwitch: true, privacy: { try await input.receivePrivacy($0) },
      cursor: { _ in XCTFail("Unexpected cursor") },
      display: { bytes, _ in await wire.write(bytes) },
      acknowledge: { await input.acknowledge() })
    XCTAssertEqual(input.privacyScreen, .cloud)
    XCTAssertNil(input.pendingPrivacy)
    try input.receivePrivacy(Data([2, 3]))
    XCTAssertEqual(input.privacyScreen, .cloud)
    try input.receivePrivacy(Data([0, 2]))
    XCTAssertEqual(input.privacyScreen, .off)
    XCTAssertFalse(input.controlling)
    await input.flush()
    input.close()

    let reconnect = ComputerInput(
      format: format, control: false, privacyHost: host, defaults: defaults,
      write: wire.channel.write, disconnected: { XCTFail("Unexpected disconnect") })
    await reconnect.flush()
    XCTAssertEqual(reconnect.pendingPrivacy, .cloud)
    let sent = await wire.output
    XCTAssertEqual(sent, [Data([8, 2]), Data([42]), Data([0]), Data([8, 2])])
    try reconnect.receivePrivacy(Data([2, 0]))
    reconnect.setPrivacyScreen(.off)
    await reconnect.flush()
    try reconnect.receivePrivacy(Data([0, 0]))
    reconnect.close()
    let next = ComputerInput(
      format: format, control: false, privacyHost: host, defaults: defaults,
      write: wire.channel.write, disconnected: { XCTFail("Unexpected disconnect") })
    XCTAssertEqual(next.privacyScreen, .off)
    XCTAssertNil(next.pendingPrivacy)
    next.close()
  }

  func testFailedPrivacyActivationKeepsVideoAndAllowsRetryWithoutSaving() async throws {
    let suite = UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let wire = Wire()
    let input = ComputerInput(
      format: format, control: true, privacyHost: host, defaults: defaults,
      write: wire.channel.write, disconnected: { XCTFail("Unexpected disconnect") })
    defer { input.close() }
    func catalog(_ epoch: UInt8) throws -> ComputerDisplays {
      try ComputerDisplays(
        Data([0, 0, 0, epoch, 0, 0, 0, 0, 0, 0, 0, 1, 5, 0, 2, 208, 0, 0, 0, 1, 5, 0, 2, 208, 1]))
    }
    _ = try input.configure(catalog(1))
    input.present()
    input.setPrivacyScreen(.work)
    _ = try input.configure(catalog(2))
    await input.flush()
    XCTAssertEqual(input.pendingPrivacy, .work)
    XCTAssertEqual(input.privacyScreen, .off)
    let packets = await wire.output
    XCTAssertEqual(packets, [Data([6, 0, 0, 0, 1]), Data([8, 1]), Data([6, 0, 0, 0, 2])])

    try input.receivePrivacy(Data([0, 1]))
    _ = try input.configure(catalog(3))
    input.present()
    XCTAssertTrue(input.hasVideo)
    XCTAssertNil(input.pendingPrivacy)
    XCTAssertNotNil(input.privacyNotice)
    let reconnect = ComputerInput(
      format: format, control: false, privacyHost: host, defaults: defaults,
      write: wire.channel.write, disconnected: { XCTFail("Unexpected disconnect") })
    XCTAssertNil(reconnect.pendingPrivacy)
    reconnect.close()

    input.setPrivacyScreen(.black)
    _ = try input.configure(catalog(4))
    await input.flush()
    try input.receivePrivacy(Data([4, 0]))
    XCTAssertEqual(input.privacyScreen, .black)
    XCTAssertNil(input.privacyNotice)
  }

  func testQualityRestartsTheCoveredDisplayInViewOnlyMode() async throws {
    let wire = Wire()
    let suite = UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let input = ComputerInput(
      format: format, control: true, privacyHost: host, defaults: defaults,
      write: wire.channel.write, disconnected: { XCTFail("Unexpected disconnect") })
    defer { input.close() }
    let first = try ComputerDisplays(
      Data([0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 5, 0, 2, 208, 0, 0, 0, 1, 5, 0, 2, 208, 1]))
    _ = try input.configure(first)
    input.present()
    input.setPrivacyScreen(.black)
    await input.flush()
    try input.receivePrivacy(Data([4, 0]))
    input.changeQuality(.ultraHD)
    _ = try input.configure(first)
    XCTAssertTrue(input.selecting)
    let next = try ComputerDisplays(
      Data([0, 0, 0, 2, 0, 0, 0, 1, 0, 0, 0, 1, 15, 0, 8, 112, 0, 0, 0, 1, 15, 0, 8, 112, 1]),
      quality: .ultraHD)
    _ = try input.configure(next)
    input.present()
    await input.flush()
    XCTAssertEqual(input.format.width, 3840)
    XCTAssertTrue(input.hasVideo)
    XCTAssertFalse(input.controlling)
    XCTAssertEqual(input.privacyScreen, .black)
    let packets = await wire.output
    XCTAssertEqual(packets, [Data([6, 0, 0, 0, 1]), Data([8, 4]), Data([9, 3]), Data([6, 0, 0, 0, 2])])
  }

  func testManualClipboardSendRejectsRemoteItemsBeforeReadingTheirBodies() async throws {
    for kind: UInt8 in [1, 2, 3] {
      let body = Data(repeating: 42, count: 9)
      let wire = Wire(Data([kind, 0, 0, 0, 9]) + body)
      do {
        _ = try await wire.channel.clipboardMessage(allowItems: false)
        XCTFail("A send-only stream must not receive a remote copy")
      } catch ComputerFailure.unsupported {}
      let unread = try await wire.read(body.count)
      XCTAssertEqual(unread, body)
    }
  }

  func testClipboardBindsToDesktopAndInvalidatesStaleCopies() async throws {
    let body = Data("hello".utf8)
    let events =
      Data([9, 0, 0, 0, 0, 1, 0, 0, 0, 5]) + body + Data([8, 0, 0, 0, 0, 2, 1, 0, 0, 1])
    let wire = try Wire(ComputerChannel.packet(["type": "opened"]) + events)
    try await wire.channel.openClipboard(desktop: session)
    let requests = await wire.output
    let request = try JSONDecoder().decode(
      JSONValue.self, from: XCTUnwrap(requests.first).dropFirst(4))
    XCTAssertEqual(request["authorization"]["desktop"].string, session)
    let link = ViewerClipboard(path: "", desktop: session)
    for _ in 0..<2 {
      let event = try await wire.channel.clipboardMessage()
      try link.receive(event.0, event.1)
    }
    XCTAssertTrue(link.ready)
    XCTAssertEqual(link.remote, .text("hello"))
    let changed = try await wire.channel.clipboardMessage()
    try link.receive(changed.0, changed.1)
    XCTAssertNil(link.remote)
    do {
      _ = try await wire.channel.clipboardMessage()
      XCTFail("Reject an oversized PNG before reading its body")
    } catch ComputerFailure.unsupported {}
    XCTAssertThrowsError(try link.receive(2, body))
    let png = Data([137, 80, 78, 71, 13, 10, 26, 10])
    try link.receive(2, png)
    XCTAssertEqual(link.remote, .image(png))
    try link.receive(10, Data())
    XCTAssertFalse(link.ready)
    XCTAssertNil(link.remote)
    try link.receive(7, Data())
    XCTAssertFalse(link.ready)
    try link.receive(9, Data())
    XCTAssertTrue(link.ready)
    XCTAssertNil(link.remote)
    let packet = Data(repeating: 42, count: 140_000)
    try await wire.channel.send(packet)
    let writes = await wire.output
    XCTAssertTrue(writes.allSatisfy { $0.count <= 65536 })
    XCTAssertEqual(writes.dropFirst().reduce(Data(), +), packet)
  }

  func testChatPopoutAttachesOnlyTheRequestedShell() async throws {
    for available in [true, false] {
      let wire = Wire()
      let term = RemoteTerminal(
        channel: wire.channel, recent: [host], sessionId: session, disconnected: {})
      let ids = available ? [host, session] : [host]
      let list = try JSONSerialization.data(withJSONObject: ["type": "list", "ids": ids])
      try term.receive(list)
      try term.receive(list)
      await term.flush()
      let commands = try await wire.terminalCommands()
      XCTAssertEqual(commands.compactMap { $0["type"].string }, available ? ["attach"] : [])
      XCTAssertEqual(commands.compactMap { $0["id"].string }, available ? [session] : [])
      XCTAssertEqual(term.unavailable, !available)
    }
  }

  func testAgentDoesNotFallBackToAnotherSessionOrSendInputDuringReplay() async throws {
    let wire = Wire()
    let term = RemoteTerminal(channel: wire.channel, agentName: "work", disconnected: {})
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    XCTAssertThrowsError(
      try receive(
        #"{"type":"snapshot","name":"other","id":"\#(session)","cols":80,"rows":24,"bytes":0}"#))
    try receive(#"{"type":"snapshot","name":"work","id":"\#(session)","cols":80,"rows":24,"bytes":1}"#)
    term.input(Data("early".utf8))
    try receive(#"{"type":"output","data":"YQ=="}"#)
    term.input(Data("ready".utf8))
    await term.flush()
    term.close()
    let commands = try await wire.terminalCommands()
    XCTAssertEqual(commands.map { $0["data"].string }, ["ready"])
    XCTAssertThrowsError(
      try RemoteTerminal(channel: wire.channel, agentName: "gone", disconnected: {})
        .receive(Data(#"{"type":"unavailable"}"#.utf8))
    ) { error in
      guard case ComputerFailure.agentUnavailable = error else { return XCTFail("Wrong error") }
    }
  }

  func testEmptyDirectoryCreatesOnceAndLastExitDoesNotReopenShell() async throws {
    let wire = Wire()
    let term = RemoteTerminal(channel: wire.channel, disconnected: {})
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    try receive(#"{"type":"list","ids":[]}"#)
    try receive(#"{"type":"list","ids":[]}"#)
    try receive(#"{"type":"snapshot","id":"\#(host)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":true}"#)
    XCTAssertEqual(term.ids, [host])
    try receive(#"{"type":"list","ids":[]}"#)
    try receive(#"{"type":"detached"}"#)
    try receive(#"{"type":"list","ids":[]}"#)
    try receive(#"{"type":"list","ids":[]}"#)
    await term.flush()
    XCTAssertTrue(term.finished)
    XCTAssertNil(term.current)
    let commands = try await wire.terminalCommands()
    XCTAssertEqual(commands.compactMap { $0["type"].string }, ["create", "list"])
  }

  func testEndReturnsToMostRecentLiveShellAndIgnoresDuplicateDetach() async throws {
    let wire = Wire()
    let third = "60000000-0000-0000-0000-000000000003"
    let term = RemoteTerminal(channel: wire.channel, recent: [session, third], disconnected: {})
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    try receive(#"{"type":"list","ids":["\#(host)","\#(session)","\#(third)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(third)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":true}"#)
    XCTAssertEqual(term.current, third)
    term.end(third)
    term.input(Data("blocked".utf8))
    try receive(#"{"type":"ended","id":"\#(third)"}"#)
    try receive(#"{"type":"detached"}"#)
    try receive(#"{"type":"list","ids":["\#(host)","\#(session)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(session)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":true}"#)
    await term.flush()
    XCTAssertEqual(term.recent, [session])
    XCTAssertEqual(term.current, session)
    XCTAssertTrue(term.controlling)
    let commands = try await wire.terminalCommands()
    XCTAssertEqual(commands.compactMap { $0["type"].string }, ["attach", "end", "list", "attach"])
    XCTAssertEqual(commands.compactMap { $0["id"].string }, [third, third, session])
  }

  func testUnavailableAttachmentWaitsForExplicitSelection() async throws {
    let wire = Wire()
    let term = RemoteTerminal(channel: wire.channel, disconnected: {})
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    try receive(#"{"type":"list","ids":["\#(host)"]}"#)
    try receive(#"{"type":"unavailable"}"#)
    try receive(#"{"type":"detached"}"#)
    try receive(#"{"type":"list","ids":[]}"#)
    XCTAssertTrue(term.unavailable)
    XCTAssertFalse(term.finished)
    XCTAssertTrue(term.ready)
    await term.flush()
    let commands = try await wire.terminalCommands()
    XCTAssertEqual(commands.compactMap { $0["type"].string }, ["attach", "list"])
    term.create()
    XCTAssertFalse(term.unavailable)
    XCTAssertTrue(term.busy)
    term.close()
  }

  func testRevocationAndReplayedSnapshotsDoNotStealControl() async throws {
    let wire = Wire()
    let term = RemoteTerminal(channel: wire.channel, disconnected: {})
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    try receive(#"{"type":"list","ids":["\#(host)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(host)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":false}"#)
    try receive(#"{"type":"control","control":true}"#)
    try receive(#"{"type":"control","control":false}"#)
    try receive(#"{"type":"snapshot","id":"\#(host)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":false}"#)
    term.input(Data("blocked".utf8))
    term.end(host)
    await term.flush()
    XCTAssertFalse(term.controlling)
    let commands = try await wire.terminalCommands()
    XCTAssertEqual(commands.compactMap { $0["type"].string }, ["attach", "take"])
  }

  func testWatcherReturnsToAnotherShellWithoutTakingControlUntilSelected() async throws {
    let wire = Wire()
    let term = RemoteTerminal(channel: wire.channel, disconnected: {})
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    try receive(#"{"type":"list","ids":["\#(host)","\#(session)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(host)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":true}"#)
    try receive(#"{"type":"control","control":false}"#)
    try receive(#"{"type":"detached"}"#)
    try receive(#"{"type":"list","ids":["\#(session)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(session)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":false}"#)
    term.input(Data("blocked".utf8))
    await term.flush()
    XCTAssertEqual(term.current, session)
    XCTAssertFalse(term.controlling)
    let automatic = try await wire.terminalCommands()
    XCTAssertEqual(automatic.compactMap { $0["type"].string }, ["attach", "list", "attach"])
    XCTAssertEqual(automatic.last?["id"].string, session)

    term.takeControl()
    term.input(Data("too early".utf8))
    try receive(#"{"type":"control","control":true}"#)
    term.input(Data("resumed".utf8))
    await term.flush()
    let commands = try await wire.terminalCommands().dropFirst(automatic.count)
    XCTAssertEqual(commands.compactMap { $0["type"].string }, ["take", "input"])
    XCTAssertEqual(commands.compactMap { $0["id"].string }, [session, session])
    XCTAssertEqual(commands.last?["data"].string, "resumed")
  }

  func testLaggedViewerResyncsTheSameShellWithoutReclaimingControl() async throws {
    let wire = Wire()
    let term = RemoteTerminal(channel: wire.channel, disconnected: {})
    var screen = Data()
    term.display = { if case .snapshot(_, let data) = $0 { screen = data } }
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    try receive(#"{"type":"list","ids":["\#(host)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(host)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":true}"#)
    // The viewer can miss the revocation while falling behind on output.
    try receive(#"{"type":"detached"}"#)
    try receive(#"{"type":"list","ids":["\#(host)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(host)","cols":80,"rows":24}"#)
    try receive(#"{"type":"output","data":"QQ=="}"#)
    try receive(#"{"type":"control","control":false}"#)
    await term.flush()
    XCTAssertEqual(screen, Data("A".utf8))
    XCTAssertFalse(term.controlling)
    let commands = try await wire.terminalCommands()
    XCTAssertEqual(commands.compactMap { $0["type"].string }, ["attach", "list", "attach"])
    XCTAssertEqual(commands.last?["id"].string, host)
  }

  func testShellSwitchRevokesQueuedInputAndRestoresSnapshotBeforeControl() async throws {
    let wire = try Wire(ComputerChannel.packet(["type": "opened"]))
    try await wire.channel.open(
      .init(id: session, ticket: "shell"), operation: .terminal,
      displaySwitch: false)
    let term = RemoteTerminal(channel: wire.channel, disconnected: {})
    var screen = Data()
    term.display = { event in
      switch event {
      case .snapshot(_, let data): screen = data
      case .output(let data): screen.append(data)
      case .clear: screen = Data()
      default: break
      }
    }
    func receive(_ json: String) throws { try term.receive(Data(json.utf8)) }
    try receive(#"{"type":"list","ids":["\#(host)","\#(session)"]}"#)
    try receive(#"{"type":"snapshot","id":"\#(host)","cols":80,"rows":24}"#)
    try receive(#"{"type":"output","data":"QQ=="}"#)
    XCTAssertTrue(screen.isEmpty)
    try receive(#"{"type":"control","control":true}"#)
    XCTAssertEqual(screen, Data("A".utf8))
    term.input(Data("stale".utf8))
    term.attach(session)
    try receive(#"{"type":"control","control":true}"#)
    XCTAssertFalse(term.controlling)
    try receive(#"{"type":"snapshot","id":"\#(session)","cols":80,"rows":24}"#)
    try receive(#"{"type":"control","control":false}"#)
    term.input(Data("blocked".utf8))
    try receive(#"{"type":"control","control":true}"#)
    term.input(Data("new".utf8))
    await term.flush()
    term.close()
    let commands = try await wire.terminalCommands()
    XCTAssertEqual(commands.first?["operation"].string, "terminal")
    XCTAssertEqual(
      commands.dropFirst().compactMap { $0["type"].string },
      ["attach", "attach", "take", "input"])
    XCTAssertEqual(commands.last?["id"].string, session)
    XCTAssertEqual(commands.last?["data"].string, "new")
    XCTAssertFalse(term.controlling)
  }
}
